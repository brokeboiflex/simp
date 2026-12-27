from __future__ import annotations

import asyncio
import base64
from collections.abc import AsyncIterator, Mapping, Sequence
import hashlib
import os
from pathlib import Path
import re
import stat as stat_mod
import threading
import time
from typing import Any
import urllib.parse
import uuid

import httpx

from .abstractions import UNSET, _UnsetType
from .control import setup_link
from .domain import is_int
from .gateway import MAX_STREAM_BYTES
from .screen import ScreenClient, connect_screen_socket

_HEADER_SAFE_RE = re.compile(r"\A[\x20-\x7e]+\Z")
_HEX_64_RE = re.compile(r"\A[0-9a-fA-F]{64}\Z")

_ATTACHMENT_TYPES: dict[str, str] = {
    "jpg": "image/jpeg",
    "jpeg": "image/jpeg",
    "png": "image/png",
    "gif": "image/gif",
    "webp": "image/webp",
    "bmp": "image/bmp",
    "heic": "image/heic",
    "mp4": "video/mp4",
    "3gp": "video/3gpp",
    "mp3": "audio/mpeg",
    "m4a": "audio/mp4",
    "amr": "audio/amr",
    "ogg": "audio/ogg",
    "wav": "audio/wav",
    "vcf": "text/x-vcard",
    "txt": "text/plain",
    "pdf": "application/pdf",
}


class SimpClientError(Exception):
    """Raised when a SIMP gateway returns a non-2xx HTTP response."""

    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.message = message


class SimpConfigError(ValueError):
    """Raised on invalid local client configuration (URL or credentials)."""


def _route(*parts: str) -> str:
    return "/".join(urllib.parse.quote(str(p), safe="") for p in parts)


def _ttl_ms_for_wait(wait_ms: int | None) -> int | None:
    if wait_ms is None or wait_ms <= 105_000:
        return None
    return min(300_000, max(120_000, int(wait_ms) + 15_000))


def _derive_stream_id(command_type: str, given_key: str | None) -> str:
    if given_key is not None:
        digest = hashlib.sha256(
            f"simp-stream:{command_type}:{given_key}".encode("utf-8")
        ).digest()
        return base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")[:32]
    return base64.urlsafe_b64encode(os.urandom(16)).rstrip(b"=").decode("ascii")


def _validate_non_clobber_out_path(out_path: str | os.PathLike[str]) -> str:
    target = os.path.abspath(os.fspath(out_path))
    parent = os.path.dirname(target)
    if not os.path.isdir(parent):
        raise FileNotFoundError(
            f"cannot write {target}: parent directory does not exist"
        )
    if os.path.lexists(target):
        raise FileExistsError(f"cannot write {target}: file already exists")
    return target


def _open_exclusive_non_symlink(target: str) -> int:
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL
    if hasattr(os, "O_NOFOLLOW"):
        flags |= os.O_NOFOLLOW
    return os.open(target, flags, 0o644)


def _write_all(fd: int, data: bytes | bytearray | memoryview) -> None:
    view = memoryview(data)
    total = len(view)
    offset = 0
    while offset < total:
        written = os.write(fd, view[offset:])
        if written <= 0:
            raise OSError("os.write returned 0 bytes")
        offset += written


def _read_local_attachment(path: str | os.PathLike[str]) -> dict[str, str]:
    p = Path(path)
    ext = p.suffix.lstrip(".").lower()
    content_type = _ATTACHMENT_TYPES.get(ext)
    if not content_type:
        raise ValueError(
            f"cannot attach {p}: unknown file type; pass it in attachments with its contentType"
        )
    raw = p.read_bytes()
    return {
        "contentType": content_type,
        "name": p.name,
        "data": base64.b64encode(raw).decode("ascii"),
    }


def _format_polled_command(record: Mapping[str, Any]) -> dict[str, Any]:
    st = record.get("status")
    if st == "pending":
        return {"commandId": record["id"], "status": "pending"}
    out: dict[str, Any] = {
        "commandId": record["id"],
        "type": record.get("type"),
        "status": st,
    }
    if st == "succeeded":
        if "result" in record:
            out["result"] = record["result"]
    elif "error" in record and record["error"] is not None:
        out["error"] = record["error"]
    if "finishedAt" in record and record["finishedAt"] is not None:
        out["finishedAt"] = record["finishedAt"]
    return out


def _format_command_failure(cmd_type: str, record: Mapping[str, Any]) -> RuntimeError:
    err = record.get("error")
    suffix = f": {err}" if isinstance(err, str) and err else ""
    return RuntimeError(
        f"{cmd_type} command {record.get('id')} {record.get('status')}{suffix}"
    )


def _is_permanent_poll_error(exc: BaseException) -> bool:
    status = getattr(exc, "status", None)
    if isinstance(status, int) and not isinstance(status, bool):
        return 400 <= status < 500 and status not in (408, 429)
    if isinstance(exc, SimpConfigError):
        return True
    return False


class AsyncSimpClient:
    """Typed async client for the SIMP HTTP, stream, and screen WebSocket APIs."""

    def __init__(
        self,
        url: str,
        *,
        server_secret: str | None = None,
        api_key: str | None = None,
        timeout_ms: int = 30_000,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        base = url if url.endswith("/") else f"{url}/"
        parsed = urllib.parse.urlparse(base)
        if parsed.scheme not in ("http", "https") or not parsed.netloc:
            raise SimpConfigError(f'gateway URL "{url}" is not a valid HTTP(S) URL')
        if server_secret is not None and not _HEADER_SAFE_RE.fullmatch(server_secret):
            raise SimpConfigError(
                "server_secret contains characters that are not valid in an HTTP header"
            )
        if api_key is not None and not _HEADER_SAFE_RE.fullmatch(api_key):
            raise SimpConfigError(
                "api_key contains characters that are not valid in an HTTP header"
            )

        self.url = base
        self._server_secret = server_secret
        self._api_key = api_key
        self._timeout_s = timeout_ms / 1000.0
        self._own_client = http_client is None
        self._client = http_client or httpx.AsyncClient(
            follow_redirects=False,
            timeout=self._timeout_s,
        )

    async def aclose(self) -> None:
        if self._own_client:
            await self._client.aclose()

    async def __aenter__(self) -> AsyncSimpClient:
        return self

    async def __aexit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        await self.aclose()

    def _auth_headers(
        self, extra: Mapping[str, str] | None = None
    ) -> dict[str, str]:
        headers: dict[str, str] = {}
        if self._server_secret:
            headers["x-server-secret"] = self._server_secret
        elif self._api_key:
            headers["x-api-key"] = self._api_key
        if extra:
            headers.update(extra)
        return headers

    def _resolve_url(
        self, path: str, query: Mapping[str, Any] | None = None
    ) -> str:
        rel = path.lstrip("/")
        target = urllib.parse.urljoin(self.url, rel)
        if query:
            filtered = {
                k: str(v) for k, v in query.items() if v is not None
            }
            if filtered:
                sep = "&" if "?" in target else "?"
                target = f"{target}{sep}{urllib.parse.urlencode(filtered)}"
        return target

    def ws_url(self, path: str) -> str:
        http_target = self._resolve_url(path)
        parsed = urllib.parse.urlsplit(http_target)
        ws_scheme = "wss" if parsed.scheme == "https" else "ws"
        host = parsed.hostname or "127.0.0.1"
        if host == "0.0.0.0":
            host = "127.0.0.1"
        elif host in ("::", "[::]"):
            host = "::1"
        if ":" in host and not host.startswith("["):
            netloc = f"[{host}]"
        else:
            netloc = host
        if parsed.port is not None:
            netloc = f"{netloc}:{parsed.port}"
        return urllib.parse.urlunsplit(
            (ws_scheme, netloc, parsed.path, parsed.query, "")
        )

    def _raise_for_response(
        self,
        response: httpx.Response,
        text: str,
        *,
        has_credentials: bool | None = None,
    ) -> None:
        if 300 <= response.status_code < 400:
            loc = response.headers.get("location", "another URL")
            raise SimpClientError(
                response.status_code,
                f"redirected to {loc}; set the gateway URL to the final API base URL",
            )
        parsed: Any = None
        if text:
            try:
                parsed = response.json()
            except Exception:
                parsed = None
        if isinstance(parsed, Mapping) and isinstance(parsed.get("error"), str):
            msg = parsed["error"]
        else:
            msg = " ".join(text.split())[:200] or response.reason_phrase or "HTTP error"
        creds_present = (
            has_credentials
            if has_credentials is not None
            else bool(self._server_secret or self._api_key)
        )
        if response.status_code in (401, 403) and not creds_present:
            msg += " (credentials are not set)"
        raise SimpClientError(response.status_code, msg)

    async def request(
        self,
        method: str,
        path: str,
        *,
        query: Mapping[str, Any] | None = None,
        body: Any = None,
        headers: Mapping[str, str] | None = None,
        use_auth: bool = True,
    ) -> Any:
        target = self._resolve_url(path, query)
        req_headers = (
            self._auth_headers(headers)
            if use_auth
            else (dict(headers) if headers else {})
        )
        res = await self._client.request(
            method.upper(),
            target,
            headers=req_headers,
            json=body if body is not None else None,
            follow_redirects=False,
            timeout=self._timeout_s,
        )
        text = res.text
        if not (200 <= res.status_code < 300):
            has_creds = any(
                k.lower()
                in (
                    "x-server-secret",
                    "x-api-key",
                    "x-enrollment-token",
                    "authorization",
                )
                for k in req_headers
            )
            self._raise_for_response(res, text, has_credentials=has_creds)
        try:
            parsed = res.json()
        except Exception as exc:
            raise RuntimeError(
                f"HTTP {res.status_code} from {target} is not valid JSON"
            ) from exc
        if not isinstance(parsed, Mapping) or "data" not in parsed:
            raise RuntimeError(
                f"HTTP {res.status_code} from {target} is not a SIMP API response; check the gateway URL"
            )
        return parsed["data"]

    # ── Core Admin & Device Endpoints ──────────────────────────────────
    async def get_health(self) -> dict[str, Any]:
        return await self.request("GET", "health")

    async def enroll(
        self,
        scopes: Sequence[str],
        *,
        phone_url: str | None = None,
    ) -> dict[str, Any]:
        data = await self.request(
            "POST", "enrollments", body={"scopes": list(scopes)}
        )
        base_for_phone = phone_url or self.url
        if not base_for_phone.endswith("/"):
            base_for_phone += "/"
        link = setup_link(url=base_for_phone, token=data["token"])
        return {**data, "setupLink": link}

    async def register_device(
        self,
        fcm_token: str,
        *,
        enabled: bool = True,
        enrollment_token: str | None = None,
        phone_url: str | None = None,
        **device_info: Any,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"fcmToken": fcm_token, "enabled": enabled}
        for k, v in device_info.items():
            if v is not None:
                body[k] = v
        if enrollment_token is not None:
            if (
                not isinstance(enrollment_token, str)
                or not enrollment_token.strip()
                or not _HEADER_SAFE_RE.fullmatch(enrollment_token)
            ):
                raise SimpConfigError(
                    "enrollment_token must be a non-empty valid HTTP header value"
                )
            data = await self.request(
                "POST",
                "devices",
                body=body,
                headers={"x-enrollment-token": enrollment_token},
                use_auth=False,
            )
        else:
            data = await self.request("POST", "devices", body=body)
        base_for_phone = phone_url or self.url
        if not base_for_phone.endswith("/"):
            base_for_phone += "/"
        link = setup_link(
            url=base_for_phone, device=data["id"], key=data["apiKey"]
        )
        return {**data, "setupLink": link}

    async def list_devices(self) -> list[dict[str, Any]]:
        return await self.request("GET", "devices")

    async def get_device(self, device_id: str) -> dict[str, Any]:
        return await self.request("GET", _route("devices", device_id))

    async def update_device(
        self, device_id: str, **fields: Any
    ) -> dict[str, Any]:
        return await self.request(
            "PATCH", _route("devices", device_id), body=fields
        )

    async def get_capabilities(self, device_id: str) -> dict[str, Any]:
        return await self.request(
            "GET", _route("devices", device_id, "capabilities")
        )

    async def set_scopes(
        self, device_id: str, scopes: Sequence[str]
    ) -> dict[str, Any]:
        return await self.request(
            "PATCH",
            _route("devices", device_id, "capabilities"),
            body={"scopes": list(scopes)},
        )

    async def get_stats(self) -> dict[str, Any]:
        return await self.request("GET", "stats")

    # ── Commands & Events ──────────────────────────────────────────────
    async def submit_command(
        self,
        device_id: str,
        cmd_type: str,
        params: Mapping[str, Any] | None = None,
        *,
        idempotency_key: str | None = None,
        ttl_ms: int | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {
            "type": cmd_type,
            "params": dict(params) if params is not None else {},
            "idempotencyKey": idempotency_key or str(uuid.uuid4()),
        }
        if ttl_ms is not None:
            body["ttlMs"] = ttl_ms
        return await self.request(
            "POST", _route("devices", device_id, "commands"), body=body
        )

    async def get_command(
        self, device_id: str, command_id: str
    ) -> dict[str, Any]:
        return await self.request(
            "GET", _route("devices", device_id, "commands", command_id)
        )

    async def wait_command(
        self,
        device_id: str,
        command_id: str,
        *,
        wait_ms: int = 15_000,
    ) -> dict[str, Any]:
        deadline = time.monotonic() + (wait_ms / 1000.0)
        delays = (0.05, 0.1, 0.15, 0.25, 0.5, 1.0)
        attempt = 0
        record: dict[str, Any] | None = None
        while True:
            record = await self.get_command(device_id, command_id)
            if record.get("status") != "pending":
                return record
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return record
            sleep_s = min(delays[min(attempt, len(delays) - 1)], remaining)
            attempt += 1
            if sleep_s > 0:
                await asyncio.sleep(sleep_s)

    async def pending_commands(self, device_id: str) -> list[dict[str, Any]]:
        return await self.request("GET", _route("devices", device_id, "commands"))

    async def complete_command(
        self,
        device_id: str,
        command_id: str,
        status: str,
        *,
        result: Any = UNSET,
        error: str | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"commandId": command_id, "status": status}
        if not isinstance(result, _UnsetType):
            body["result"] = result
        if error is not None:
            body["error"] = error
        return await self.request(
            "POST", _route("devices", device_id, "results"), body=body
        )

    async def publish_event(
        self,
        device_id: str,
        event_id: str,
        event_type: str,
        data: Mapping[str, Any],
    ) -> dict[str, Any]:
        return await self.request(
            "POST",
            _route("devices", device_id, "events"),
            body={"id": event_id, "type": event_type, "data": dict(data)},
        )

    async def list_events(
        self,
        device_id: str,
        *,
        after: int = 0,
        event_type: str | None = None,
    ) -> list[dict[str, Any]]:
        return await self.request(
            "GET",
            _route("devices", device_id, "events"),
            query={"after": after, "type": event_type},
        )

    async def _dispatch_command(
        self,
        device_id: str,
        cmd_type: str,
        params: Mapping[str, Any],
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
        ttl_ms: int | None = None,
    ) -> dict[str, Any]:
        resolved_ttl = (
            ttl_ms if ttl_ms is not None else _ttl_ms_for_wait(wait_ms)
        )
        queued = await self.submit_command(
            device_id,
            cmd_type,
            params,
            idempotency_key=idempotency_key,
            ttl_ms=resolved_ttl,
        )
        if wait_ms is None:
            return {"commandId": queued["id"], "status": queued["status"]}
        if queued.get("status") != "pending":
            return _format_polled_command(queued)
        polled = await self.wait_command(
            device_id, queued["id"], wait_ms=wait_ms
        )
        return _format_polled_command(polled)

    # ── SMS / MMS & Webhooks ───────────────────────────────────────────
    async def send_sms(
        self,
        device_id: str,
        recipients: Sequence[str],
        message: str | None = None,
        *,
        sim_number: int | None = None,
        subject: str | None = None,
        attachments: Sequence[Mapping[str, Any]] | None = None,
        attach_paths: Sequence[str | os.PathLike[str]] | None = None,
        metadata: Mapping[str, Any] | None = None,
    ) -> dict[str, Any]:
        all_atts: list[Mapping[str, Any]] = list(attachments or [])
        if attach_paths:
            for p in attach_paths:
                all_atts.append(_read_local_attachment(p))
        body: dict[str, Any] = {"recipients": list(recipients)}
        if message is not None:
            body["message"] = message
        if sim_number is not None:
            body["simNumber"] = sim_number
        if subject is not None:
            body["subject"] = subject
        if all_atts or attachments is not None:
            body["attachments"] = all_atts
        if metadata is not None:
            body["metadata"] = dict(metadata)
        return await self.request(
            "POST", _route("devices", device_id, "send-sms"), body=body
        )

    async def send_bulk_sms(
        self,
        device_id: str,
        message_template: str,
        messages: Sequence[Mapping[str, Any]],
    ) -> dict[str, Any]:
        return await self.request(
            "POST",
            _route("devices", device_id, "send-bulk-sms"),
            body={
                "messageTemplate": message_template,
                "messages": [dict(m) for m in messages],
            },
        )

    async def sms_unseal(
        self,
        device_id: str,
        *,
        enabled: bool | None = None,
        max_count: int | None = None,
        interval_ms: int | None = None,
        reboot: bool | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params = {
            k: v
            for k, v in (
                ("enabled", enabled),
                ("maxCount", max_count),
                ("intervalMs", interval_ms),
                ("reboot", reboot),
            )
            if v is not None
        }
        return await self._dispatch_command(
            device_id,
            "sms.unseal",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def receive_sms(
        self,
        device_id: str,
        sender: str,
        message: str = "",
        *,
        sms_id: str | None = None,
        subject: str | None = None,
        attachments: Sequence[Mapping[str, Any]] | None = None,
        received_at_in_millis: int | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"sender": sender, "message": message}
        if sms_id is not None:
            body["smsId"] = sms_id
        if subject is not None:
            body["subject"] = subject
        if attachments is not None:
            body["attachments"] = [dict(a) for a in attachments]
        if received_at_in_millis is not None:
            body["receivedAtInMillis"] = received_at_in_millis
        return await self.request(
            "POST", _route("devices", device_id, "receive-sms"), body=body
        )

    async def update_sms_status(
        self,
        device_id: str,
        sms_id: str,
        status: str,
        *,
        sms_batch_id: str | None = None,
        sent_at_in_millis: int | None = None,
        delivered_at_in_millis: int | None = None,
        failed_at_in_millis: int | None = None,
        error_code: str | None = None,
        error_message: str | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"smsId": sms_id, "status": status}
        if sms_batch_id is not None:
            body["smsBatchId"] = sms_batch_id
        if sent_at_in_millis is not None:
            body["sentAtInMillis"] = sent_at_in_millis
        if delivered_at_in_millis is not None:
            body["deliveredAtInMillis"] = delivered_at_in_millis
        if failed_at_in_millis is not None:
            body["failedAtInMillis"] = failed_at_in_millis
        if error_code is not None:
            body["errorCode"] = error_code
        if error_message is not None:
            body["errorMessage"] = error_message
        return await self.request(
            "PATCH", _route("devices", device_id, "sms-status"), body=body
        )

    async def get_messages(
        self,
        device_id: str,
        *,
        type: str | None = None,
        page: int | None = None,
        limit: int | None = None,
    ) -> dict[str, Any]:
        return await self.request(
            "GET",
            _route("devices", device_id, "messages"),
            query={"type": type, "page": page, "limit": limit},
        )

    async def get_received_sms(
        self,
        device_id: str,
        *,
        page: int | None = None,
        limit: int | None = None,
    ) -> dict[str, Any]:
        return await self.request(
            "GET",
            _route("devices", device_id, "get-received-sms"),
            query={"page": page, "limit": limit},
        )

    async def get_sms(self, device_id: str, sms_id: str) -> dict[str, Any]:
        return await self.request(
            "GET", _route("devices", device_id, "sms", sms_id)
        )

    async def get_sms_batch(
        self, device_id: str, batch_id: str
    ) -> dict[str, Any]:
        return await self.request(
            "GET", _route("devices", device_id, "sms-batch", batch_id)
        )

    async def get_media(
        self,
        device_id: str,
        media_id: str,
        *,
        out_path: str | os.PathLike[str] | None = None,
    ) -> dict[str, Any]:
        target = (
            _validate_non_clobber_out_path(out_path)
            if out_path is not None
            else None
        )
        media = await self.request(
            "GET", _route("devices", device_id, "media", media_id)
        )
        if target is None:
            return media
        if not isinstance(media.get("data"), str):
            raise ValueError("Media response is missing base64 data string")
        raw = base64.b64decode(media["data"], validate=True)
        fd: int | None = _open_exclusive_non_symlink(target)
        wrote_ok = False
        try:
            _write_all(fd, raw)
            os.close(fd)
            fd = None
            wrote_ok = True
        finally:
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if not wrote_ok:
                try:
                    os.unlink(target)
                except OSError:
                    pass
        metadata = {k: v for k, v in media.items() if k != "data"}
        return {**metadata, "path": target}

    async def create_webhook(
        self,
        delivery_url: str,
        signing_secret: str,
        events: Sequence[str],
        *,
        is_active: bool = True,
    ) -> dict[str, Any]:
        return await self.request(
            "POST",
            "webhooks",
            body={
                "deliveryUrl": delivery_url,
                "signingSecret": signing_secret,
                "events": list(events),
                "isActive": is_active,
            },
        )

    async def list_webhooks(self) -> list[dict[str, Any]]:
        return await self.request("GET", "webhooks")

    async def get_webhook(self, webhook_id: str) -> dict[str, Any]:
        return await self.request("GET", _route("webhooks", webhook_id))

    async def update_webhook(
        self, webhook_id: str, **fields: Any
    ) -> dict[str, Any]:
        return await self.request(
            "PATCH", _route("webhooks", webhook_id), body=fields
        )

    async def list_webhook_notifications(
        self,
        *,
        page: int | None = None,
        limit: int | None = None,
        webhook_subscription_id: str | None = None,
        event: str | None = None,
    ) -> dict[str, Any]:
        return await self.request(
            "GET",
            "webhooks/notifications",
            query={
                "page": page,
                "limit": limit,
                "webhookSubscriptionId": webhook_subscription_id,
                "event": event,
            },
        )

    # ── Voice (6 commands) ─────────────────────────────────────────────
    async def voice_preflight(
        self,
        device_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "voice.preflight",
            {},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def voice_configure(
        self,
        device_id: str,
        *,
        host: str,
        username: str,
        password: str,
        inbound_number: str,
        port: int | None = None,
        sim_number: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {
            "host": host,
            "username": username,
            "password": password,
            "inboundNumber": inbound_number,
        }
        if port is not None:
            params["port"] = port
        if sim_number is not None:
            params["simNumber"] = sim_number
        return await self._dispatch_command(
            device_id,
            "voice.configure",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def voice_dial(
        self,
        device_id: str,
        number: str,
        mode: str = "raw",
        *,
        sip_target: str | None = None,
        sim_number: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"number": number, "mode": mode}
        if sip_target is not None:
            params["sipTarget"] = sip_target
        if sim_number is not None:
            params["simNumber"] = sim_number
        return await self._dispatch_command(
            device_id,
            "voice.dial",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def voice_answer(
        self,
        device_id: str,
        call_id: str,
        *,
        mode: str = "raw",
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "voice.answer",
            {"callId": call_id, "mode": mode},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def voice_hangup(
        self,
        device_id: str,
        call_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "voice.hangup",
            {"callId": call_id},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def voice_dtmf(
        self,
        device_id: str,
        call_id: str,
        digit: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "voice.dtmf",
            {"callId": call_id, "digit": digit},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    # ── Notifications (4 commands) ─────────────────────────────────────
    async def notifications_list(
        self,
        device_id: str,
        *,
        package_name: str | None = None,
        include_ongoing: bool | None = None,
        limit: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {}
        if package_name is not None:
            params["packageName"] = package_name
        if include_ongoing is not None:
            params["includeOngoing"] = include_ongoing
        if limit is not None:
            params["limit"] = limit
        return await self._dispatch_command(
            device_id,
            "notifications.list",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def notifications_dismiss(
        self,
        device_id: str,
        key: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "notifications.dismiss",
            {"key": key},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def notifications_action(
        self,
        device_id: str,
        key: str,
        action_index: int,
        *,
        reply_text: str | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"key": key, "actionIndex": action_index}
        if reply_text is not None:
            params["replyText"] = reply_text
        return await self._dispatch_command(
            device_id,
            "notifications.action",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def notifications_configure(
        self,
        device_id: str,
        *,
        allow_packages: Sequence[str] | None = None,
        deny_packages: Sequence[str] | None = None,
        include_ongoing: bool | None = None,
        max_text_length: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {}
        if allow_packages is not None:
            params["allowPackages"] = list(allow_packages)
        if deny_packages is not None:
            params["denyPackages"] = list(deny_packages)
        if include_ongoing is not None:
            params["includeOngoing"] = include_ongoing
        if max_text_length is not None:
            params["maxTextLength"] = max_text_length
        return await self._dispatch_command(
            device_id,
            "notifications.configure",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    # ── Signals (3 commands) ───────────────────────────────────────────
    async def signals_status(
        self,
        device_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "signals.status",
            {},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def signals_call_log(
        self,
        device_id: str,
        *,
        since: int | None = None,
        until: int | None = None,
        after_id: int | None = None,
        type: str | None = None,
        number: str | None = None,
        limit: int | None = None,
        order: str | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {}
        for k, v in (
            ("since", since),
            ("until", until),
            ("afterId", after_id),
            ("type", type),
            ("number", number),
            ("limit", limit),
            ("order", order),
        ):
            if v is not None:
                params[k] = v
        return await self._dispatch_command(
            device_id,
            "signals.call_log",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def signals_sms_log(
        self,
        device_id: str,
        *,
        since: int | None = None,
        until: int | None = None,
        after_id: int | None = None,
        box: str | None = None,
        address: str | None = None,
        limit: int | None = None,
        order: str | None = None,
        max_body_length: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {}
        for k, v in (
            ("since", since),
            ("until", until),
            ("afterId", after_id),
            ("box", box),
            ("address", address),
            ("limit", limit),
            ("order", order),
            ("maxBodyLength", max_body_length),
        ):
            if v is not None:
                params[k] = v
        return await self._dispatch_command(
            device_id,
            "signals.sms_log",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    # ── UI Automation (10 commands) ────────────────────────────────────
    async def ui_tree(
        self,
        device_id: str,
        *,
        format: str | None = None,
        single_window: bool | None = None,
        include_invisible: bool | None = None,
        include_occluded: bool | None = None,
        max_depth: int | None = None,
        max_nodes: int | None = None,
        package_name: str | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {}
        for k, v in (
            ("format", format),
            ("singleWindow", single_window),
            ("includeInvisible", include_invisible),
            ("includeOccluded", include_occluded),
            ("maxDepth", max_depth),
            ("maxNodes", max_nodes),
            ("packageName", package_name),
        ):
            if v is not None:
                params[k] = v
        return await self._dispatch_command(
            device_id,
            "ui.tree",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_find(
        self,
        device_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
        **selector_and_opts: Any,
    ) -> dict[str, Any]:
        params = {k: v for k, v in selector_and_opts.items() if v is not None}
        return await self._dispatch_command(
            device_id,
            "ui.find",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_tap(
        self,
        device_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
        **tap_params: Any,
    ) -> dict[str, Any]:
        params = {k: v for k, v in tap_params.items() if v is not None}
        return await self._dispatch_command(
            device_id,
            "ui.tap",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_type(
        self,
        device_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
        **type_params: Any,
    ) -> dict[str, Any]:
        params = {k: v for k, v in type_params.items() if v is not None}
        return await self._dispatch_command(
            device_id,
            "ui.type",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_scroll(
        self,
        device_id: str,
        direction: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
        **scroll_params: Any,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"direction": direction}
        for k, v in scroll_params.items():
            if v is not None:
                params[k] = v
        return await self._dispatch_command(
            device_id,
            "ui.scroll",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_gesture(
        self,
        device_id: str,
        strokes: Sequence[Mapping[str, Any]],
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "ui.gesture",
            {"strokes": [dict(s) for s in strokes]},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_global(
        self,
        device_id: str,
        action: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "ui.global",
            {"action": action},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_wait(
        self,
        device_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
        **wait_params: Any,
    ) -> dict[str, Any]:
        params = {k: v for k, v in wait_params.items() if v is not None}
        return await self._dispatch_command(
            device_id,
            "ui.wait",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_service(
        self,
        device_id: str,
        enabled: bool,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "ui.service",
            {"enabled": enabled},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def ui_screenshot(
        self,
        device_id: str,
        *,
        format: str | None = None,
        max_dimension: int | None = None,
        quality: int | None = None,
        max_bytes: int | None = None,
        wait_ms: int | None = None,
        out_path: str | os.PathLike[str] | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        target = (
            _validate_non_clobber_out_path(out_path)
            if out_path is not None
            else None
        )
        params: dict[str, Any] = {}
        for k, v in (
            ("format", format),
            ("maxDimension", max_dimension),
            ("quality", quality),
            ("maxBytes", max_bytes),
        ):
            if v is not None:
                params[k] = v

        queued = await self.submit_command(
            device_id,
            "ui.screenshot",
            params,
            idempotency_key=idempotency_key,
            ttl_ms=_ttl_ms_for_wait(wait_ms),
        )
        if target is None and wait_ms is None:
            return {"commandId": queued["id"], "status": queued["status"]}

        budget = wait_ms if wait_ms is not None else 15_000
        record = (
            queued
            if queued.get("status") != "pending"
            else await self.wait_command(
                device_id, queued["id"], wait_ms=budget
            )
        )
        if target is None:
            return _format_polled_command(record)

        if record.get("status") == "pending":
            raise TimeoutError(
                f"screenshot command {queued['id']} is still pending after {budget} ms"
            )
        if record.get("status") != "succeeded":
            raise _format_command_failure("ui.screenshot", record)

        res = record.get("result")
        if (
            not isinstance(res, Mapping)
            or not isinstance(res.get("data"), str)
            or not res["data"]
        ):
            raise RuntimeError(
                f"screenshot command {queued['id']} returned no image data"
            )
        raw_img = base64.b64decode(res["data"], validate=True)
        fd: int | None = _open_exclusive_non_symlink(target)
        wrote_ok = False
        try:
            _write_all(fd, raw_img)
            os.close(fd)
            fd = None
            wrote_ok = True
        finally:
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if not wrote_ok:
                try:
                    os.unlink(target)
                except OSError:
                    pass
        meta = {k: v for k, v in res.items() if k != "data"}
        out: dict[str, Any] = {
            "commandId": record["id"],
            "type": record.get("type", "ui.screenshot"),
            "status": "succeeded",
            "result": {**meta, "path": target},
        }
        if "finishedAt" in record and record["finishedAt"] is not None:
            out["finishedAt"] = record["finishedAt"]
        return out

    # ── Screen (2 commands + live connect + Annex-B screen_record) ─────
    async def screen_start(
        self,
        device_id: str,
        *,
        session_id: str | None = None,
        codec: str | None = None,
        max_size: int | None = None,
        max_fps: int | None = None,
        bit_rate: int | None = None,
        control: bool | None = None,
        wake: bool | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        sid = session_id or str(uuid.uuid4())
        params: dict[str, Any] = {"sessionId": sid}
        for k, v in (
            ("codec", codec),
            ("maxSize", max_size),
            ("maxFps", max_fps),
            ("bitRate", bit_rate),
            ("control", control),
            ("wake", wake),
        ):
            if v is not None:
                params[k] = v
        out = await self._dispatch_command(
            device_id,
            "screen.start",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key or f"screen.start:{sid}",
        )
        return {**out, "sessionId": sid}

    async def screen_stop(
        self,
        device_id: str,
        session_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        out = await self._dispatch_command(
            device_id,
            "screen.stop",
            {"sessionId": session_id},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )
        return {**out, "sessionId": session_id}

    async def screen_connect(
        self,
        device_id: str,
        session_id: str,
        *,
        control: bool = True,
        **callbacks: Any,
    ) -> ScreenClient:
        url = self.ws_url(_route("devices", device_id, "screen", session_id))
        return await connect_screen_socket(
            url,
            headers=self._auth_headers(),
            control=control,
            **callbacks,
        )

    async def screen_record(
        self,
        device_id: str,
        out_path: str | os.PathLike[str],
        *,
        duration_ms: int = 5000,
        codec: str | None = None,
        max_size: int | None = None,
        max_fps: int | None = None,
        bit_rate: int | None = None,
        wake: bool | None = None,
    ) -> dict[str, Any]:
        if not is_int(duration_ms) or not (500 <= duration_ms <= 60_000):
            raise ValueError("duration_ms must be an integer from 500 to 60000")
        target = _validate_non_clobber_out_path(out_path)
        session_id = str(uuid.uuid4())
        screen_client: ScreenClient | None = None
        fd: int | None = None
        file_created = False
        stop_needed = False
        completed = False

        try:
            screen_client = await self.screen_connect(
                device_id, session_id, control=False
            )
            start_params: dict[str, Any] = {
                "sessionId": session_id,
                "control": False,
            }
            for k, v in (
                ("codec", codec),
                ("maxSize", max_size),
                ("maxFps", max_fps),
                ("bitRate", bit_rate),
                ("wake", wake),
            ):
                if v is not None:
                    start_params[k] = v

            queued = await self.submit_command(
                device_id,
                "screen.start",
                start_params,
                idempotency_key=f"screen.record.start:{session_id}",
            )
            stop_needed = True
            if queued.get("status") not in ("pending", "succeeded"):
                raise _format_command_failure("screen.start", queued)

            # Race video metadata startup against screen.start failure/expiry
            async def _watch_start() -> None:
                delays = (0.04, 0.06, 0.1, 0.15, 0.25, 0.5)
                attempt = 0
                while True:
                    await asyncio.sleep(delays[min(attempt, len(delays) - 1)])
                    attempt += 1
                    rec = await self.get_command(device_id, queued["id"])
                    st = rec.get("status")
                    if st == "pending":
                        continue
                    if st == "succeeded":
                        # Keep sleeping so wait_for_meta wins
                        await asyncio.sleep(60.0)
                        return
                    raise _format_command_failure("screen.start", rec)

            meta_task = asyncio.create_task(
                screen_client.wait_video_metadata(timeout_s=15.0)
            )
            watch_task = asyncio.create_task(_watch_start())
            try:
                done_set, pending_set = await asyncio.wait(
                    {meta_task, watch_task},
                    return_when=asyncio.FIRST_COMPLETED,
                )
                for t in pending_set:
                    if not t.done():
                        t.cancel()
                    try:
                        await t
                    except (asyncio.CancelledError, Exception):
                        pass
                if watch_task in done_set:
                    await watch_task
                meta = await meta_task
            finally:
                for t in (meta_task, watch_task):
                    if not t.done():
                        t.cancel()
                for t in (meta_task, watch_task):
                    try:
                        await t
                    except (asyncio.CancelledError, Exception):
                        pass

            fd = _open_exclusive_non_symlink(target)
            file_created = True

            frames = 0
            keyframes = 0
            bytes_written = 0
            ended_early = False
            deadline = time.monotonic() + (duration_ms / 1000.0)

            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                try:
                    pkt = await asyncio.wait_for(
                        screen_client.next_packet(), timeout=remaining
                    )
                except asyncio.TimeoutError:
                    break
                if pkt is None:
                    ended_early = True
                    break
                if pkt.data:
                    _write_all(fd, pkt.data)
                    bytes_written += len(pkt.data)
                if pkt.type == "data":
                    frames += 1
                    if pkt.keyframe:
                        keyframes += 1

            os.close(fd)
            fd = None

            if frames == 0 or bytes_written == 0:
                raise RuntimeError(
                    f"screen recording on session {session_id} ended without any video frames"
                )

            completed = True
            return {
                "sessionId": session_id,
                "codec": meta.codec,
                "width": meta.width,
                "height": meta.height,
                "frames": frames,
                "keyframes": keyframes,
                "bytesWritten": bytes_written,
                "endedEarly": ended_early,
                "outPath": target,
            }
        finally:
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if file_created and not completed:
                try:
                    os.unlink(target)
                except OSError:
                    pass
            if screen_client is not None:
                await screen_client.close(1000, "Recording complete")
            if stop_needed:
                try:
                    await self.submit_command(
                        device_id,
                        "screen.stop",
                        {"sessionId": session_id},
                        idempotency_key=f"screen.record.stop:{session_id}",
                    )
                except Exception:
                    pass

    # ── Data: Contacts, Clipboard, Files, Apps (15 commands) ───────────
    async def contacts_list(
        self,
        device_id: str,
        *,
        query: str | None = None,
        phone: str | None = None,
        limit: int | None = None,
        offset: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params = {
            k: v
            for k, v in (
                ("query", query),
                ("phone", phone),
                ("limit", limit),
                ("offset", offset),
            )
            if v is not None
        }
        return await self._dispatch_command(
            device_id,
            "data.contacts.list",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def contacts_upsert(
        self,
        device_id: str,
        display_name: str,
        *,
        lookup_key: str | None = None,
        phones: Sequence[Mapping[str, Any]] | None = None,
        emails: Sequence[Mapping[str, Any]] | None = None,
        organization: Mapping[str, Any] | None = None,
        note: str | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"displayName": display_name}
        if lookup_key is not None:
            params["lookupKey"] = lookup_key
        if phones is not None:
            params["phones"] = [dict(p) for p in phones]
        if emails is not None:
            params["emails"] = [dict(e) for e in emails]
        if organization is not None:
            params["organization"] = dict(organization)
        if note is not None:
            params["note"] = note
        return await self._dispatch_command(
            device_id,
            "data.contacts.upsert",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def contacts_delete(
        self,
        device_id: str,
        lookup_key: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "data.contacts.delete",
            {"lookupKey": lookup_key},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def clipboard_get(
        self,
        device_id: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "data.clipboard.get",
            {},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def clipboard_set(
        self,
        device_id: str,
        text: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "data.clipboard.set",
            {"text": text},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def files_list(
        self,
        device_id: str,
        path: str,
        *,
        limit: int | None = None,
        offset: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"path": path}
        if limit is not None:
            params["limit"] = limit
        if offset is not None:
            params["offset"] = offset
        return await self._dispatch_command(
            device_id,
            "data.files.list",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def files_stat(
        self,
        device_id: str,
        path: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "data.files.stat",
            {"path": path},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def files_mkdir(
        self,
        device_id: str,
        path: str,
        *,
        parents: bool | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"path": path}
        if parents is not None:
            params["parents"] = parents
        return await self._dispatch_command(
            device_id,
            "data.files.mkdir",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def files_delete(
        self,
        device_id: str,
        path: str,
        *,
        recursive: bool | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"path": path}
        if recursive is not None:
            params["recursive"] = recursive
        return await self._dispatch_command(
            device_id,
            "data.files.delete",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def files_pull(
        self,
        device_id: str,
        remote_path: str,
        out_path: str | os.PathLike[str],
        *,
        wait_ms: int = 60_000,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        target = _validate_non_clobber_out_path(out_path)
        stream_id = _derive_stream_id("data.files.pull", idempotency_key)
        idem = idempotency_key or f"data.files.pull:{stream_id}"
        budget_s = wait_ms / 1000.0
        deadline = time.monotonic() + budget_s

        fd: int | None = None
        file_created = False
        completed = False
        stop_polling = False
        latest_record: dict[str, Any] | None = None

        queued = await self.submit_command(
            device_id,
            "data.files.pull",
            {"path": remote_path, "streamId": stream_id},
            idempotency_key=idem,
            ttl_ms=_ttl_ms_for_wait(wait_ms),
        )
        latest_record = queued
        if queued.get("status") == "succeeded":
            raise RuntimeError(
                f'data.files.pull command {queued["id"]} already succeeded for idempotency_key "{idem}"'
            )
        if queued.get("status") != "pending":
            raise _format_command_failure("data.files.pull", queued)

        async def _watch_cmd() -> dict[str, Any]:
            nonlocal latest_record
            delays = (0.025, 0.05, 0.1, 0.15, 0.25, 0.5)
            attempt = 0
            while not stop_polling:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError(
                        f"data.files.pull command {queued['id']} timed out after {wait_ms} ms"
                    )
                await asyncio.sleep(
                    min(delays[min(attempt, len(delays) - 1)], remaining)
                )
                attempt += 1
                if stop_polling:
                    break
                try:
                    rec = await self.get_command(device_id, queued["id"])
                except Exception as poll_exc:
                    if _is_permanent_poll_error(poll_exc):
                        raise
                    if deadline - time.monotonic() <= 0:
                        raise TimeoutError(
                            f"data.files.pull command {queued['id']} timed out after {wait_ms} ms"
                        ) from poll_exc
                    continue
                latest_record = rec
                if rec.get("status") == "pending":
                    continue
                if rec.get("status") != "succeeded":
                    raise _format_command_failure("data.files.pull", rec)
                return rec
            assert latest_record is not None
            return latest_record

        async def _consume_download(
            res: httpx.Response, stream_url: str
        ) -> tuple[int, str]:
            nonlocal fd, file_created
            if not (200 <= res.status_code < 300):
                body_bytes = await res.aread()
                self._raise_for_response(
                    res, body_bytes.decode("utf-8", errors="replace")
                )
            ct = res.headers.get("content-type", "")
            if not ct.lower().startswith("application/octet-stream"):
                raise RuntimeError(
                    f"HTTP {res.status_code} from {stream_url} is not a binary stream response"
                )
            fd = _open_exclusive_non_symlink(target)
            file_created = True
            hasher = hashlib.sha256()
            written = 0
            async for chunk in res.aiter_bytes():
                if chunk:
                    _write_all(fd, chunk)
                    hasher.update(chunk)
                    written += len(chunk)
            os.close(fd)
            fd = None
            return written, hasher.hexdigest()

        async def _download_stream() -> tuple[int, str]:
            stream_url = self._resolve_url(
                _route("devices", device_id, "streams", stream_id)
            )
            headers = self._auth_headers({"Connection": "close"})
            stream_timeout = httpx.Timeout(budget_s, connect=min(10.0, budget_s))
            if not self._own_client:
                async with self._client.stream(
                    "GET",
                    stream_url,
                    headers=headers,
                    follow_redirects=False,
                    timeout=stream_timeout,
                ) as res:
                    return await _consume_download(res, stream_url)
            async with httpx.AsyncClient(
                follow_redirects=False,
                timeout=stream_timeout,
            ) as stream_http:
                async with stream_http.stream(
                    "GET", stream_url, headers=headers
                ) as res:
                    return await _consume_download(res, stream_url)

        watch_task = asyncio.create_task(_watch_cmd())
        dl_task = asyncio.create_task(_download_stream())

        try:
            done_set, _ = await asyncio.wait(
                {watch_task, dl_task},
                return_when=asyncio.FIRST_COMPLETED,
            )
            if watch_task in done_set and watch_task.exception() is not None:
                dl_task.cancel()
                await asyncio.gather(dl_task, return_exceptions=True)
                raise watch_task.exception()  # type: ignore[misc]

            try:
                bytes_written, sha256_hex = await dl_task
            except Exception as dl_err:
                if (
                    watch_task.done()
                    and not watch_task.cancelled()
                    and watch_task.exception() is not None
                ):
                    w_exc = watch_task.exception()
                    if isinstance(w_exc, Exception) and not isinstance(
                        w_exc, TimeoutError
                    ):
                        raise w_exc from None
                rec: dict[str, Any] | None = None
                try:
                    rec = await self.get_command(device_id, queued["id"])
                except Exception:
                    rec = None
                if rec is not None and rec.get("status") not in (
                    "pending",
                    "succeeded",
                ):
                    raise _format_command_failure("data.files.pull", rec) from None
                raise dl_err
            final_rec = await watch_task
            while final_rec.get("status") == "pending":
                rem_s = deadline - time.monotonic()
                if rem_s <= 0:
                    break
                try:
                    final_rec = await self.get_command(device_id, queued["id"])
                except Exception as poll_exc:
                    if _is_permanent_poll_error(poll_exc):
                        raise
                    if deadline - time.monotonic() <= 0:
                        break
                    await asyncio.sleep(
                        min(0.1, max(0.01, deadline - time.monotonic()))
                    )
                    continue
                if final_rec.get("status") == "pending":
                    rem_after = deadline - time.monotonic()
                    if rem_after <= 0:
                        break
                    await asyncio.sleep(min(0.1, rem_after))
            if final_rec.get("status") == "pending":
                raise TimeoutError(
                    f"data.files.pull command {queued['id']} is still pending after {wait_ms} ms"
                )
            if final_rec.get("status") != "succeeded":
                raise _format_command_failure("data.files.pull", final_rec)

            res_obj = final_rec.get("result")
            reported_size = (
                res_obj.get("size") if isinstance(res_obj, Mapping) else None
            )
            if not is_int(reported_size) or reported_size < 0:
                raise RuntimeError(
                    "files pull integrity check failed: phone command result is missing valid integer size"
                )
            if reported_size != bytes_written:
                raise RuntimeError(
                    f"files pull byte count mismatch: phone reported {reported_size} bytes, received {bytes_written} bytes"
                )
            reported_sha = (
                res_obj.get("sha256") if isinstance(res_obj, Mapping) else None
            )
            if not isinstance(reported_sha, str) or not _HEX_64_RE.fullmatch(
                reported_sha
            ):
                raise RuntimeError(
                    "files pull integrity check failed: phone command result is missing valid 64-hex sha256"
                )
            if reported_sha.lower() != sha256_hex:
                raise RuntimeError(
                    f"files pull SHA-256 mismatch: phone reported {reported_sha}, received {sha256_hex}"
                )

            completed = True
            out: dict[str, Any] = {
                "commandId": final_rec["id"],
                "type": "data.files.pull",
                "status": "succeeded",
                "streamId": stream_id,
                "path": remote_path,
                "outPath": target,
                "bytes": bytes_written,
                "sha256": sha256_hex,
            }
            if "finishedAt" in final_rec and final_rec["finishedAt"] is not None:
                out["finishedAt"] = final_rec["finishedAt"]
            return out
        finally:
            stop_polling = True
            for t in (watch_task, dl_task):
                if not t.done():
                    t.cancel()
            await asyncio.gather(watch_task, dl_task, return_exceptions=True)
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if file_created and not completed:
                try:
                    os.unlink(target)
                except OSError:
                    pass

    async def _stream_file_to_device(
        self,
        *,
        device_id: str,
        local_path: str | os.PathLike[str],
        require_non_empty: bool,
        label: str,
        command_type: str,
        build_params: Any,
        wait_ms: int = 60_000,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        src = os.path.abspath(os.fspath(local_path))
        st = os.stat(src)
        if not stat_mod.S_ISREG(st.st_mode):
            raise ValueError(f"cannot read {src}: not a regular file")
        if require_non_empty and st.st_size == 0:
            raise ValueError(f"cannot {label} {src}: file is empty")
        if st.st_size > MAX_STREAM_BYTES:
            raise ValueError(
                f"cannot {label} {src}: file size {st.st_size} exceeds 512 MiB stream limit"
            )

        stream_id = _derive_stream_id(command_type, idempotency_key)
        idem = idempotency_key or f"{command_type}:{stream_id}"
        budget_s = wait_ms / 1000.0
        deadline = time.monotonic() + budget_s
        stop_polling = False
        abort_upload = False
        latest_record: dict[str, Any] | None = None

        queued = await self.submit_command(
            device_id,
            command_type,
            build_params(stream_id),
            idempotency_key=idem,
            ttl_ms=_ttl_ms_for_wait(wait_ms),
        )
        latest_record = queued
        if queued.get("status") == "succeeded":
            out_done: dict[str, Any] = {
                "commandId": queued["id"],
                "type": command_type,
                "status": "succeeded",
                "streamId": stream_id,
                "bytes": st.st_size,
                "result": queued.get("result"),
            }
            if "finishedAt" in queued and queued["finishedAt"] is not None:
                out_done["finishedAt"] = queued["finishedAt"]
            return out_done
        if queued.get("status") != "pending":
            raise _format_command_failure(command_type, queued)

        async def _watch_cmd() -> dict[str, Any]:
            nonlocal latest_record, abort_upload
            delays = (0.025, 0.05, 0.1, 0.15, 0.25, 0.5)
            attempt = 0
            while not stop_polling:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    abort_upload = True
                    raise TimeoutError(
                        f"{command_type} command {queued['id']} timed out after {wait_ms} ms"
                    )
                await asyncio.sleep(
                    min(delays[min(attempt, len(delays) - 1)], remaining)
                )
                attempt += 1
                if stop_polling:
                    break
                try:
                    rec = await self.get_command(device_id, queued["id"])
                except Exception as poll_exc:
                    if _is_permanent_poll_error(poll_exc):
                        abort_upload = True
                        raise
                    if deadline - time.monotonic() <= 0:
                        abort_upload = True
                        raise TimeoutError(
                            f"{command_type} command {queued['id']} timed out after {wait_ms} ms"
                        ) from poll_exc
                    continue
                latest_record = rec
                if rec.get("status") == "pending":
                    continue
                if rec.get("status") != "succeeded":
                    abort_upload = True
                    raise _format_command_failure(command_type, rec)
                return rec
            assert latest_record is not None
            return latest_record

        async def _file_chunks() -> AsyncIterator[bytes]:
            with open(src, "rb") as fh:
                while True:
                    if abort_upload:
                        raise RuntimeError("Upload stream aborted")
                    chunk = fh.read(65_536)
                    if not chunk:
                        break
                    yield chunk

        async def _put_stream() -> dict[str, Any]:
            stream_url = self._resolve_url(
                _route("devices", device_id, "streams", stream_id)
            )
            headers = self._auth_headers(
                {
                    "Content-Type": "application/octet-stream",
                    "Content-Length": str(st.st_size),
                    "Connection": "close",
                }
            )
            stream_timeout = httpx.Timeout(budget_s, connect=min(10.0, budget_s))
            if not self._own_client:
                async with self._client.stream(
                    "PUT",
                    stream_url,
                    headers=headers,
                    content=_file_chunks(),
                    follow_redirects=False,
                    timeout=stream_timeout,
                ) as res:
                    body_bytes = await res.aread()
                    text = body_bytes.decode("utf-8", errors="replace")
                    if not (200 <= res.status_code < 300):
                        self._raise_for_response(res, text)
                    parsed = res.json()
                    return parsed["data"]
            async with httpx.AsyncClient(
                follow_redirects=False,
                timeout=stream_timeout,
            ) as stream_http:
                res = await stream_http.put(
                    stream_url,
                    headers=headers,
                    content=_file_chunks(),
                )
                text = res.text
                if not (200 <= res.status_code < 300):
                    self._raise_for_response(res, text)
                parsed = res.json()
                return parsed["data"]

        watch_task = asyncio.create_task(_watch_cmd())
        put_task = asyncio.create_task(_put_stream())

        try:
            done_set, _ = await asyncio.wait(
                {watch_task, put_task},
                return_when=asyncio.FIRST_COMPLETED,
            )
            if watch_task in done_set and watch_task.exception() is not None:
                abort_upload = True
                put_task.cancel()
                await asyncio.gather(put_task, return_exceptions=True)
                raise watch_task.exception()  # type: ignore[misc]

            try:
                put_outcome = await put_task
            except Exception as put_err:
                # Check if phone rejected the command first; never mask put_err if get_command fails.
                rec: dict[str, Any] | None = None
                try:
                    rec = await self.get_command(device_id, queued["id"])
                except Exception:
                    rec = None
                if rec is not None and rec.get("status") not in (
                    "pending",
                    "succeeded",
                ):
                    raise _format_command_failure(command_type, rec) from None
                raise put_err

            final_rec = await watch_task
            while final_rec.get("status") == "pending":
                rem_s = deadline - time.monotonic()
                if rem_s <= 0:
                    break
                try:
                    final_rec = await self.get_command(device_id, queued["id"])
                except Exception as poll_exc:
                    if _is_permanent_poll_error(poll_exc):
                        raise
                    if deadline - time.monotonic() <= 0:
                        break
                    await asyncio.sleep(
                        min(0.1, max(0.01, deadline - time.monotonic()))
                    )
                    continue
                if final_rec.get("status") == "pending":
                    rem_after = deadline - time.monotonic()
                    if rem_after <= 0:
                        break
                    await asyncio.sleep(min(0.1, rem_after))
            if final_rec.get("status") == "pending":
                raise TimeoutError(
                    f"{command_type} command {queued['id']} is still pending after {wait_ms} ms"
                )
            if final_rec.get("status") != "succeeded":
                raise _format_command_failure(command_type, final_rec)

            out: dict[str, Any] = {
                "commandId": final_rec["id"],
                "type": command_type,
                "status": "succeeded",
                "streamId": stream_id,
                "bytes": int(put_outcome["bytes"]),
                "result": final_rec.get("result"),
            }
            if "finishedAt" in final_rec and final_rec["finishedAt"] is not None:
                out["finishedAt"] = final_rec["finishedAt"]
            return out
        finally:
            stop_polling = True
            abort_upload = True
            for t in (watch_task, put_task):
                if not t.done():
                    t.cancel()
            await asyncio.gather(watch_task, put_task, return_exceptions=True)

    async def files_push(
        self,
        device_id: str,
        local_path: str | os.PathLike[str],
        remote_path: str,
        *,
        mode: str | None = None,
        parents: bool | None = None,
        wait_ms: int = 60_000,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _params(stream_id: str) -> dict[str, Any]:
            p: dict[str, Any] = {"path": remote_path, "streamId": stream_id}
            if mode is not None:
                p["mode"] = mode
            if parents is not None:
                p["parents"] = parents
            return p

        return await self._stream_file_to_device(
            device_id=device_id,
            local_path=local_path,
            require_non_empty=False,
            label="push",
            command_type="data.files.push",
            build_params=_params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def apps_list(
        self,
        device_id: str,
        *,
        include_system: bool | None = None,
        query: str | None = None,
        limit: int | None = None,
        offset: int | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params = {
            k: v
            for k, v in (
                ("includeSystem", include_system),
                ("query", query),
                ("limit", limit),
                ("offset", offset),
            )
            if v is not None
        }
        return await self._dispatch_command(
            device_id,
            "data.apps.list",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def apps_launch(
        self,
        device_id: str,
        package_name: str,
        *,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return await self._dispatch_command(
            device_id,
            "data.apps.launch",
            {"packageName": package_name},
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def apps_install(
        self,
        device_id: str,
        apk_path: str | os.PathLike[str],
        *,
        allow_downgrade: bool | None = None,
        grant_runtime_permissions: bool | None = None,
        wait_ms: int = 60_000,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _params(stream_id: str) -> dict[str, Any]:
            p: dict[str, Any] = {"streamId": stream_id}
            if allow_downgrade is not None:
                p["allowDowngrade"] = allow_downgrade
            if grant_runtime_permissions is not None:
                p["grantRuntimePermissions"] = grant_runtime_permissions
            return p

        return await self._stream_file_to_device(
            device_id=device_id,
            local_path=apk_path,
            require_non_empty=True,
            label="install",
            command_type="data.apps.install",
            build_params=_params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    async def apps_uninstall(
        self,
        device_id: str,
        package_name: str,
        *,
        keep_data: bool | None = None,
        wait_ms: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"packageName": package_name}
        if keep_data is not None:
            params["keepData"] = keep_data
        return await self._dispatch_command(
            device_id,
            "data.apps.uninstall",
            params,
            wait_ms=wait_ms,
            idempotency_key=idempotency_key,
        )

    pull_file = files_pull
    push_file = files_push
    install_apk = apps_install


class SimpClient:
    """Synchronous convenience wrapper delegating every `AsyncSimpClient` method onto a private event-loop thread."""

    def __init__(
        self,
        url: str,
        *,
        server_secret: str | None = None,
        api_key: str | None = None,
        timeout_ms: int = 30_000,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self._loop = asyncio.new_event_loop()
        self._thread = threading.Thread(
            target=self._loop.run_forever,
            name="SimpClientLoop",
            daemon=True,
        )
        self._thread.start()
        try:
            self._async_client: AsyncSimpClient = self._run(
                self._create_async_client(
                    url,
                    server_secret=server_secret,
                    api_key=api_key,
                    timeout_ms=timeout_ms,
                    http_client=http_client,
                )
            )
        except Exception:
            self._loop.call_soon_threadsafe(self._loop.stop)
            self._thread.join(timeout=2.0)
            self._loop.close()
            raise
        self._closed = False

    @staticmethod
    async def _create_async_client(
        url: str,
        *,
        server_secret: str | None,
        api_key: str | None,
        timeout_ms: int,
        http_client: httpx.AsyncClient | None = None,
    ) -> AsyncSimpClient:
        return AsyncSimpClient(
            url,
            server_secret=server_secret,
            api_key=api_key,
            timeout_ms=timeout_ms,
            http_client=http_client,
        )

    def _run(self, coro: Any) -> Any:
        fut = asyncio.run_coroutine_threadsafe(coro, self._loop)
        try:
            return fut.result()
        except BaseException:
            fut.cancel()
            raise

    @property
    def url(self) -> str:
        return self._async_client.url

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            self._run(self._async_client.aclose())
        finally:
            self._loop.call_soon_threadsafe(self._loop.stop)
            self._thread.join(timeout=2.0)
            self._loop.close()

    def __enter__(self) -> SimpClient:
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    def __getattr__(self, name: str) -> Any:
        target = getattr(self._async_client, name)
        if asyncio.iscoroutinefunction(target):
            def _sync_method(*args: Any, **kwargs: Any) -> Any:
                return self._run(target(*args, **kwargs))

            return _sync_method
        return target


__all__ = [
    "AsyncSimpClient",
    "SimpClient",
    "SimpClientError",
    "SimpConfigError",
]
