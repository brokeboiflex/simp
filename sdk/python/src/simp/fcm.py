from __future__ import annotations

import asyncio
import base64
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass, field
import json
import os
import time
from typing import Any, Protocol, runtime_checkable
import urllib.parse

import httpx

FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
FCM_TOKEN_URI = "https://oauth2.googleapis.com/token"
GCE_METADATA_TOKEN_URL = (
    "http://metadata.google.internal/computeMetadata/v1/instance/"
    "service-accounts/default/token"
)
_MAX_FCM_CONCURRENCY = 32
_MAX_FCM_ERROR_BYTES = 4096
_MAX_FCM_SUCCESS_BYTES = 65536


@dataclass(slots=True)
class FcmErrorInfo:
    code: str | None = None
    message: str | None = None

    def to_wire(self) -> dict[str, Any]:
        out: dict[str, Any] = {}
        if self.code is not None:
            out["code"] = self.code
        if self.message is not None:
            out["message"] = self.message
        return out


@dataclass(slots=True)
class FcmSingleResponse:
    success: bool
    message_id: str | None = None
    error: FcmErrorInfo | None = None

    def to_wire(self) -> dict[str, Any]:
        out: dict[str, Any] = {"success": self.success}
        if self.message_id is not None:
            out["messageId"] = self.message_id
        if self.error is not None:
            out["error"] = self.error.to_wire()
        return out


@dataclass(slots=True)
class FcmSendResponse:
    success_count: int
    failure_count: int
    responses: list[FcmSingleResponse] = field(default_factory=list)
    storage_error: BaseException | None = None

    def to_wire(self) -> dict[str, Any]:
        return {
            "successCount": self.success_count,
            "failureCount": self.failure_count,
            "responses": [r.to_wire() for r in self.responses],
        }


FcmTransportHook = Callable[
    [list[dict[str, Any]], str | None], Awaitable[FcmSendResponse]
]


@dataclass(slots=True)
class FcmConfig:
    project_id: str
    client_email: str | None = None
    private_key: str | None = None
    service_account_path: str | None = None
    transport: FcmTransportHook | None = None
    http_client: httpx.AsyncClient | None = None


@runtime_checkable
class SmsTransport(Protocol):
    supports_mms: bool

    async def send_each(
        self,
        messages: list[dict[str, Any]],
        device_id: str | None = None,
    ) -> FcmSendResponse: ...


def wake_message(fcm_token: str) -> dict[str, Any]:
    """Minimal FCM wake payload for queued durable commands (spec/core/transport.md)."""
    return {
        "token": fcm_token,
        "data": {"simpWake": "1"},
        "android": {"priority": "high"},
    }


def _b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def _sign_rs256_jwt(client_email: str, private_key_pem: str, scope: str) -> str:
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import padding, rsa
    except ImportError as exc:  # pragma: no cover
        raise RuntimeError(
            "Service-account JWT signing requires the 'cryptography' package "
            "(install simp-sdk[fcm])."
        ) from exc

    normalized_pem = private_key_pem.replace("\\n", "\n").encode("utf-8")
    loaded_key = serialization.load_pem_private_key(normalized_pem, password=None)
    if not isinstance(loaded_key, rsa.RSAPrivateKey):
        raise ValueError("Service account private key must be an RSA private key")

    now = int(time.time())
    header = _b64url(
        json.dumps(
            {"alg": "RS256", "typ": "JWT"},
            separators=(",", ":"),
            allow_nan=False,
        ).encode("utf-8")
    )
    claims = _b64url(
        json.dumps(
            {
                "iss": client_email,
                "scope": scope,
                "aud": FCM_TOKEN_URI,
                "iat": now,
                "exp": now + 3600,
            },
            separators=(",", ":"),
            allow_nan=False,
        ).encode("utf-8")
    )
    signing_input = f"{header}.{claims}".encode("ascii")
    signature = loaded_key.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
    return f"{header}.{claims}.{_b64url(signature)}"


class FcmClient:
    """FCM HTTP v1 API client supporting service-account JWTs, ADC, and test hooks."""

    supports_mms: bool = False

    def __init__(self, config: FcmConfig | Mapping[str, Any]) -> None:
        if isinstance(config, Mapping):
            cfg = FcmConfig(
                project_id=str(config.get("projectId") or config.get("project_id") or ""),
                client_email=config.get("clientEmail") or config.get("client_email"),
                private_key=config.get("privateKey") or config.get("private_key"),
                service_account_path=(
                    config.get("serviceAccountPath")
                    or config.get("service_account_path")
                ),
                transport=config.get("transport"),
                http_client=config.get("http_client"),
            )
        else:
            cfg = config

        if bool(cfg.client_email) != bool(cfg.private_key):
            raise ValueError(
                "Set both Firebase client_email and private_key, or omit both to use "
                "Application Default Credentials"
            )
        self._config = cfg
        encoded_project = urllib.parse.quote(cfg.project_id, safe="")
        self._endpoint = (
            f"https://fcm.googleapis.com/v1/projects/{encoded_project}/messages:send"
        )
        self._token_lock = asyncio.Lock()
        self._cached_token: str | None = None
        self._token_expires_at: float = 0.0
        self._sem: asyncio.Semaphore | None = None
        self._sem_loop: asyncio.AbstractEventLoop | None = None

    def _get_semaphore(self) -> asyncio.Semaphore:
        loop = asyncio.get_running_loop()
        if self._sem is None or self._sem_loop is not loop:
            self._sem = asyncio.Semaphore(_MAX_FCM_CONCURRENCY)
            self._sem_loop = loop
        return self._sem

    async def _acquire_access_token(self, client: httpx.AsyncClient) -> str:
        now = time.time()
        if self._cached_token and now + 60 < self._token_expires_at:
            return self._cached_token

        async with self._token_lock:
            now = time.time()
            if self._cached_token and now + 60 < self._token_expires_at:
                return self._cached_token

            email = self._config.client_email
            priv = self._config.private_key
            adc_data: dict[str, Any] | None = None

            if not (email and priv):
                sa_path = self._config.service_account_path or os.environ.get(
                    "GOOGLE_APPLICATION_CREDENTIALS"
                )
                if sa_path:
                    with open(sa_path, "r", encoding="utf-8") as fh:
                        loaded_adc = json.load(fh)
                    if isinstance(loaded_adc, dict):
                        adc_data = loaded_adc
                        if adc_data.get("type") == "service_account":
                            email = str(adc_data["client_email"])
                            priv = str(adc_data["private_key"])

            if email and priv:
                assertion = _sign_rs256_jwt(email, priv, FCM_SCOPE)
                resp = await client.post(
                    FCM_TOKEN_URI,
                    data={
                        "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                        "assertion": assertion,
                    },
                    timeout=10.0,
                )
                resp.raise_for_status()
                token_json = resp.json()
                self._cached_token = str(token_json["access_token"])
                self._token_expires_at = time.time() + float(
                    token_json.get("expires_in", 3600)
                )
                return self._cached_token

            if adc_data and adc_data.get("type") == "authorized_user":
                resp = await client.post(
                    FCM_TOKEN_URI,
                    data={
                        "grant_type": "refresh_token",
                        "client_id": adc_data["client_id"],
                        "client_secret": adc_data["client_secret"],
                        "refresh_token": adc_data["refresh_token"],
                    },
                    timeout=10.0,
                )
                resp.raise_for_status()
                token_json = resp.json()
                self._cached_token = str(token_json["access_token"])
                self._token_expires_at = time.time() + float(
                    token_json.get("expires_in", 3600)
                )
                return self._cached_token

            # Fallback to GCE / Cloud Run metadata server
            resp = await client.get(
                GCE_METADATA_TOKEN_URL,
                headers={"Metadata-Flavor": "Google"},
                timeout=5.0,
            )
            resp.raise_for_status()
            token_json = resp.json()
            self._cached_token = str(token_json["access_token"])
            self._token_expires_at = time.time() + float(
                token_json.get("expires_in", 3600)
            )
            return self._cached_token

    async def _send_one(
        self,
        client: httpx.AsyncClient,
        sem: asyncio.Semaphore,
        message: dict[str, Any],
        headers: dict[str, str],
    ) -> FcmSingleResponse:
        async with sem:
            try:
                async with client.stream(
                    "POST",
                    self._endpoint,
                    headers=headers,
                    content=json.dumps(
                        {"message": message},
                        separators=(",", ":"),
                        ensure_ascii=False,
                        allow_nan=False,
                    ).encode("utf-8"),
                    timeout=15.0,
                ) as res:
                    status_code = res.status_code
                    is_ok = 200 <= status_code < 300
                    cap = _MAX_FCM_SUCCESS_BYTES if is_ok else _MAX_FCM_ERROR_BYTES
                    buf = bytearray()
                    async for chunk in res.aiter_bytes():
                        if not chunk:
                            continue
                        rem = cap - len(buf)
                        if rem <= 0:
                            break
                        buf.extend(chunk[:rem])
                        if len(buf) >= cap:
                            break
                    encoding = res.encoding or "utf-8"
            except Exception as exc:
                return FcmSingleResponse(
                    success=False,
                    error=FcmErrorInfo(code="NETWORK_ERROR", message=str(exc)),
                )

        raw_bytes = bytes(buf)
        if not is_ok:
            text = raw_bytes.decode(encoding, errors="replace")
            code: str | None = str(status_code)
            msg: str | None = text
            try:
                parsed = json.loads(text)
                if isinstance(parsed, Mapping) and isinstance(
                    parsed.get("error"), Mapping
                ):
                    err_obj = parsed["error"]
                    code = str(err_obj.get("status") or status_code)
                    msg = str(err_obj.get("message") or text)
            except Exception:
                pass
            return FcmSingleResponse(
                success=False,
                error=FcmErrorInfo(code=code, message=msg),
            )

        try:
            body = json.loads(raw_bytes.decode(encoding, errors="replace"))
        except Exception:
            body = None
        name = body.get("name") if isinstance(body, Mapping) else None
        return FcmSingleResponse(
            success=True,
            message_id=str(name) if name is not None else None,
        )

    async def send_each(
        self,
        messages: list[dict[str, Any]],
        device_id: str | None = None,
    ) -> FcmSendResponse:
        if not messages:
            return FcmSendResponse(success_count=0, failure_count=0, responses=[])
        if self._config.transport is not None:
            return await self._config.transport(messages, device_id)

        own_client = self._config.http_client is None
        client = self._config.http_client or httpx.AsyncClient()
        sem = self._get_semaphore()
        try:
            access_token = await self._acquire_access_token(client)
            headers = {
                "Authorization": f"Bearer {access_token}",
                "Content-Type": "application/json",
            }
            responses = list(
                await asyncio.gather(
                    *(
                        self._send_one(client, sem, msg, headers)
                        for msg in messages
                    )
                )
            )
            success_count = sum(1 for r in responses if r.success)
            return FcmSendResponse(
                success_count=success_count,
                failure_count=len(responses) - success_count,
                responses=responses,
            )
        finally:
            if own_client:
                await client.aclose()
