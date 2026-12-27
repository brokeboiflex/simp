from __future__ import annotations

import asyncio
from collections import OrderedDict, deque
from collections.abc import (
    AsyncIterator,
    Awaitable,
    Callable,
    Coroutine,
    Mapping,
    Sequence,
)
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from datetime import datetime, timezone
import inspect
import math
import re
import time
from typing import Any
import urllib.parse

from .abstractions import UNSET, ListSmsOptions, StateStore, Stores
from .auth import (
    get_header,
    hash_api_key,
    require_device_access,
    require_server,
    resolve_device_by_api_key,
    verify_server_secret,
)
from .control import (
    ControlPlane,
    DATA_STREAM_ID_RE,
    ENROLLMENT_TOKEN_RE,
    SCREEN_SESSION_ID_RE,
    create_command_transport,
    require_allowed_keys,
    require_object,
    setup_link,
    wake_message,
)
from .domain import (
    PG_INT4_MAX,
    Device,
    canonical_id,
    compact_json_dumps,
    ensure_utc,
    is_int,
    is_uuid,
    public_data,
    strict_json_loads,
)
from .errors import HttpError, bad_request, not_found, to_response, unauthorized
from .fcm import FcmClient, FcmConfig
from .mms import MAX_MMS_BYTES
from .sender import OnSmsEventHook, Sender, SenderConfig, create_sender
from .sms import has_active_sms_dispatch, is_sms_dispatch_in_flight
from .webhooks import enqueue_device_event_webhook

MAX_SMALL_JSON_BODY_BYTES = 64 * 1024
MAX_MEDIUM_JSON_BODY_BYTES = 256 * 1024
MAX_REQUEST_BODY_BYTES = math.ceil(MAX_MMS_BYTES / 3) * 4 + 131072

MAX_STREAM_BYTES = 536_870_912
STREAM_RENDEZVOUS_TIMEOUT_MS = 30_000
MAX_STREAMS_PER_DEVICE = 4

MAX_WS_PAYLOAD_BYTES = 262_144
MAX_CONTROL_BUFFERED_BYTES = 4 * 1024 * 1024
MAX_SCREEN_WS_PAYLOAD_BYTES = 2_097_152
MAX_SCREEN_BUFFERED_BYTES = 4_194_304
SCREEN_RENDEZVOUS_TIMEOUT_MS = 30_000
MAX_SCREEN_SESSIONS_PER_DEVICE = 2

SCREEN_FRAME_TAG_VIDEO = 0x01
SCREEN_FRAME_TAG_CONTROL = 0x02

_MAX_SCREEN_POLICIES_PER_DEVICE = 64
_MAX_SEEN_SCREEN_COMMANDS = 4096
_DEFAULT_SCREEN_POLICY_TTL_MS = 300_000
_MAX_BURNED_STREAMS_PER_DEVICE = 512
_MAX_DATA_AUTH_EPOCHS = 4096
_MAX_LAST_ACTIVE_DISPATCH_ENTRIES = 4096
_POST_ACTIVE_DISPATCH_GRACE_MS = 2_000
_STREAM_BURN_TTL_MS = 300_000
_HEARTBEAT_MS = 75_000
_AUDIO_BACKPRESSURE_BYTES = 64_000

_DIGITS_RE = re.compile(r"\A[0-9]+\Z")
_OCTET_STREAM_RE = re.compile(
    r"\Aapplication/octet-stream(?:[ \t]*;[^\r\n]*)?\Z", re.IGNORECASE
)
_PREFIX_SENDER_RE = re.compile(r"\A/api/v1/sender(?=/|\Z)")
_PREFIX_GATEWAY_RE = re.compile(r"\A/gateway(?=/|\Z)")

OnDeviceEventHook = Callable[[str, dict[str, Any]], Awaitable[None] | None]
OnRegisteredHook = Callable[
    [dict[str, Any], dict[str, Any] | None], Awaitable[None] | None
]


async def _recv_coro(
    receive: Callable[[], Awaitable[dict[str, Any]]],
) -> dict[str, Any]:
    return await receive()


class _AsgiStreamAbort(RuntimeError):
    """Raised after HTTP 200 stream headers are sent to abort transport without clean EOF."""


class _StreamEOFType:
    __slots__ = ()


_STREAM_EOF = _StreamEOFType()


@dataclass(slots=True)
class _StreamErrorSignal:
    reason: str


@dataclass(slots=True)
class GatewayConfig:
    stores: Stores
    state: StateStore
    server_secret: str
    fcm: FcmConfig | Mapping[str, Any]
    on_event: OnSmsEventHook | None = None
    on_device_event: OnDeviceEventHook | None = None
    on_registered: OnRegisteredHook | None = None
    screen_rendezvous_timeout_ms: int = SCREEN_RENDEZVOUS_TIMEOUT_MS
    max_screen_sessions_per_device: int = MAX_SCREEN_SESSIONS_PER_DEVICE
    stream_rendezvous_timeout_ms: int = STREAM_RENDEZVOUS_TIMEOUT_MS
    max_streams_per_device: int = MAX_STREAMS_PER_DEVICE
    max_stream_bytes: int = MAX_STREAM_BYTES


def _now_ms() -> int:
    return int(time.time() * 1000)


def _stale_cursor_call_mode(fn: Callable[..., Any]) -> str | None:
    try:
        sig = inspect.signature(fn)
    except (TypeError, ValueError):
        return None
    params = list(sig.parameters.values())
    pos_count = sum(
        1
        for p in params
        if p.kind
        in (
            inspect.Parameter.POSITIONAL_ONLY,
            inspect.Parameter.POSITIONAL_OR_KEYWORD,
        )
    )
    if pos_count >= 5 or any(
        p.kind == inspect.Parameter.VAR_POSITIONAL for p in params
    ):
        return "positional"
    by_name = sig.parameters
    if (
        pos_count >= 3
        and "after_created_at" in by_name
        and "after_id" in by_name
    ):
        return "keyword"
    return None


def _format_stream_byte_limit(num_bytes: int) -> str:
    if num_bytes % (1024 * 1024) == 0:
        return f"{num_bytes} bytes ({num_bytes // (1024 * 1024)} MiB)"
    if num_bytes % 1024 == 0:
        return f"{num_bytes} bytes ({num_bytes // 1024} KiB)"
    return f"{num_bytes} bytes"


def _route_parts(scope: Mapping[str, Any] | str) -> tuple[str, list[str]]:
    raw_bytes: bytes | None = None
    if isinstance(scope, Mapping):
        rp = scope.get("raw_path")
        if isinstance(rp, (bytes, bytearray)) and len(rp) > 0:
            raw_bytes = bytes(rp)
    if raw_bytes is not None:
        raw_no_query = raw_bytes.split(b"?", 1)[0]
        try:
            source_path = raw_no_query.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise bad_request("Invalid URL path") from exc
        needs_unquote = True
    else:
        source_path = (
            str(scope.get("path", "/"))
            if isinstance(scope, Mapping)
            else str(scope)
        )
        source_path = source_path.split("?", 1)[0]
        needs_unquote = False

    if "\x00" in source_path:
        raise bad_request("Invalid URL path")

    stripped = _PREFIX_SENDER_RE.sub("", source_path, count=1)
    stripped = _PREFIX_GATEWAY_RE.sub("", stripped, count=1)
    if not stripped:
        stripped = "/"

    raw_segments: list[str] = []
    for seg in stripped.split("/"):
        if not seg:
            continue
        if needs_unquote:
            try:
                decoded = urllib.parse.unquote(
                    seg, encoding="utf-8", errors="strict"
                )
            except UnicodeDecodeError as exc:
                raise bad_request("Invalid URL path") from exc
        else:
            decoded = seg
        if "\x00" in decoded:
            raise bad_request("Invalid URL path")
        raw_segments.append(decoded)

    normalized_path = (
        "/"
        + "/".join(raw_segments)
        + ("/" if stripped.endswith("/") and raw_segments else "")
        if raw_segments
        else "/"
    )

    parts: list[str] = []
    for i, seg in enumerate(raw_segments):
        if i == 2 and len(raw_segments) >= 3 and raw_segments[0].lower() == "devices":
            low = seg.lower()
            if low in ("audio", "screen", "streams"):
                parts.append(low)
                continue
        if i == 3 and len(raw_segments) >= 4 and raw_segments[0].lower() == "devices":
            res = raw_segments[2].lower()
            if res in ("audio", "screen", "streams"):
                parts.append(seg)
                continue
        parts.append(canonical_id(seg))
    return normalized_path, parts


def _parse_query_params(query_string: bytes) -> dict[str, str]:
    if not query_string:
        return {}
    qs = query_string.decode("latin-1")
    parsed = urllib.parse.parse_qs(qs, keep_blank_values=True)
    return {k: vals[0] for k, vals in parsed.items() if vals}


def _parse_optional_query_int(
    query: Mapping[str, str], name: str
) -> int | None:
    if name not in query:
        return None
    raw = query[name]
    if not _DIGITS_RE.fullmatch(raw) or len(raw) > 18:
        raise bad_request(f"Invalid {name}")
    val = int(raw)
    if val < 1 or val > PG_INT4_MAX:
        raise bad_request(f"Invalid {name}")
    return val


class _AsgiSocketPeer:
    """ASGI WebSocket peer wrapper tracking exact buffered outbound bytes with priority control lane."""

    def __init__(
        self,
        asgi_send: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        self._asgi_send = asgi_send
        self._priority_queue: deque[tuple[str, Any]] = deque()
        self._queue: deque[tuple[str, Any]] = deque()
        self._has_items = asyncio.Event()
        self._buffered: int = 0
        self._closed: bool = False
        self.closed_event = asyncio.Event()

    def buffered_amount(self) -> int:
        return self._buffered

    def send(self, data: str | bytes | bytearray | memoryview) -> None:
        if self._closed:
            return
        if isinstance(data, str):
            byte_len = len(data.encode("utf-8"))
            self._buffered += byte_len
            self._queue.append(("text", (data, byte_len)))
        else:
            b = bytes(data)
            byte_len = len(b)
            self._buffered += byte_len
            self._queue.append(("bytes", (b, byte_len)))
        self._has_items.set()

    def send_priority(self, data: str) -> None:
        if self._closed:
            return
        byte_len = len(data.encode("utf-8"))
        self._buffered += byte_len
        self._priority_queue.append(("text", (data, byte_len)))
        self._has_items.set()

    def close(self, code: int = 1000, reason: str = "") -> None:
        if self._closed:
            return
        self._closed = True
        self._queue.append(("close", (code, reason)))
        self._has_items.set()
        self.closed_event.set()

    def mark_disconnected(self) -> None:
        if not self._closed:
            self._closed = True
            self._priority_queue.appendleft(("stop", None))
            self._has_items.set()
            self.closed_event.set()

    async def writer_loop(self) -> None:
        while True:
            while not self._priority_queue and not self._queue:
                self._has_items.clear()
                if self._priority_queue or self._queue:
                    break
                await self._has_items.wait()

            if self._priority_queue:
                kind, payload = self._priority_queue.popleft()
            else:
                kind, payload = self._queue.popleft()

            if not self._priority_queue and not self._queue:
                self._has_items.clear()

            if kind == "stop":
                break
            if kind == "close":
                code, reason = payload
                try:
                    msg: dict[str, Any] = {"type": "websocket.close", "code": int(code)}
                    if reason:
                        msg["reason"] = reason[:120]
                    await self._asgi_send(msg)
                except Exception:
                    pass
                break
            if kind == "text":
                text, byte_len = payload
                try:
                    await self._asgi_send({"type": "websocket.send", "text": text})
                except Exception:
                    self._closed = True
                    self.closed_event.set()
                    break
                finally:
                    self._buffered = max(0, self._buffered - byte_len)
            elif kind == "bytes":
                raw, byte_len = payload
                try:
                    await self._asgi_send({"type": "websocket.send", "bytes": raw})
                except Exception:
                    self._closed = True
                    self.closed_event.set()
                    break
                finally:
                    self._buffered = max(0, self._buffered - byte_len)


@dataclass(slots=True)
class _WsSession:
    device_id: str
    key: str
    role: str  # "device" | "consumer"
    channel: str  # "control" | "audio" | "screen"
    call_id: str | None = None
    session_id: str | None = None
    auth_epoch: int = 0
    ready: bool = False
    closed: bool = False
    last_seen: int = field(default_factory=_now_ms)
    peer: _AsgiSocketPeer | None = None


@dataclass(slots=True)
class _ScreenPair:
    device_id: str
    session_id: str
    control_allowed: bool
    device: _WsSession | None = None
    consumer: _WsSession | None = None
    rendezvous_handle: asyncio.TimerHandle | None = None
    pending_for_consumer: list[bytes] = field(default_factory=list)
    pending_for_device: list[bytes] = field(default_factory=list)
    pending_bytes: int = 0


@dataclass(slots=True)
class _ScreenPolicy:
    control: bool
    from_command: bool
    expires_at: int


@dataclass(slots=True)
class _StreamSlot:
    device_id: str
    stream_id: str
    paired: bool = False
    settled: bool = False
    writer_role: str | None = None
    reader_role: str | None = None
    expected_bytes: int | None = None
    paired_event: asyncio.Event = field(default_factory=asyncio.Event)
    chunk_queue: asyncio.Queue[bytes | _StreamEOFType | _StreamErrorSignal] = field(
        default_factory=lambda: asyncio.Queue(maxsize=1)
    )
    get_done_future: asyncio.Future[None] | None = None
    abort_status: int | None = None
    abort_reason: str | None = None
    reader_disconnected: bool = False
    rendezvous_handle: asyncio.TimerHandle | None = None


@dataclass(slots=True)
class _WakeState:
    active_waiters: asyncio.Future[None]
    trailing_waiters: asyncio.Future[None] | None = None
    runner: asyncio.Task[None] | None = None


class Gateway:
    """Framework-neutral ASGI 3.0 SIMP gateway application."""

    def __init__(self, config: GatewayConfig) -> None:
        if not config.server_secret:
            raise ValueError("server_secret is required")
        self._config = config
        self.control = ControlPlane(
            config.stores.devices,
            config.state,
            webhooks=config.stores.webhooks,
        )
        self.control.webhooks = config.stores.webhooks
        self._fcm = FcmClient(config.fcm)

        self._screen_rendezvous_s = config.screen_rendezvous_timeout_ms / 1000.0
        self._screen_rendezvous_ms = config.screen_rendezvous_timeout_ms
        self._max_screen_sessions = config.max_screen_sessions_per_device
        self._stream_rendezvous_s = config.stream_rendezvous_timeout_ms / 1000.0
        self._max_streams = config.max_streams_per_device
        self._max_stream_bytes = config.max_stream_bytes
        self._stream_limit_msg = (
            f"Stream payload exceeds {_format_stream_byte_limit(self._max_stream_bytes)} limit"
        )

        self._sockets: dict[str, _WsSession] = {}
        self._active_calls: dict[str, tuple[str, str]] = {}  # device_id -> (call_id, mode)
        self._audio: dict[str, dict[str, _WsSession]] = {}
        self._screens: dict[str, _ScreenPair] = {}
        self._screen_policies: dict[str, OrderedDict[str, _ScreenPolicy]] = {}
        self._seen_screen_commands: OrderedDict[str, None] = OrderedDict()

        self._streams: dict[str, _StreamSlot] = {}
        self._burned_streams: dict[str, OrderedDict[str, int]] = {}
        self._data_auth_epoch: OrderedDict[str, int] = OrderedDict()
        self._ws_auth_epoch: OrderedDict[str, int] = OrderedDict()
        self._recent_created_events: OrderedDict[tuple[str, str], None] = (
            OrderedDict()
        )
        self._last_active_dispatch_at: OrderedDict[str, int] = OrderedDict()
        self._wake_states: dict[str, _WakeState] = {}
        self._reconcile_locks: dict[str, list[Any]] = {}
        self._bg_tasks: set[asyncio.Task[Any]] = set()
        self._last_burn_now = 0
        self._stopped = False
        self._sweep_task: asyncio.Task[None] | None = None

        # Wire control callbacks (including synchronous post-commit screen policy installation)
        self.control.on_event = self._on_control_event
        self.control.on_committed = self._on_command_committed
        self.control.on_completed = self._on_control_completed
        self.control.on_queued = self._on_control_queued
        self.control.on_grants_changed = self._on_grants_changed

        # Build Sender with command transport and wrap device & SMS query methods
        self.sender: Sender = create_sender(
            SenderConfig(
                stores=config.stores,
                server_secret=config.server_secret,
                fcm=config.fcm,
                sms_transport=create_command_transport(
                    self.control, sms_store=config.stores.sms
                ),
                on_event=config.on_event,
            )
        )
        self._orig_update_device = self.sender.update_device
        self._orig_revoke_device = self.sender.revoke_device
        self._orig_get_messages = self.sender.get_messages
        self._orig_get_sms = self.sender.get_sms
        self._orig_get_sms_batch = self.sender.get_sms_batch
        self.sender.update_device = self._update_device_wrapped  # type: ignore[method-assign]
        self.sender.revoke_device = self._revoke_device_wrapped  # type: ignore[method-assign]
        self.sender.get_messages = self._get_messages_wrapped  # type: ignore[method-assign]
        self.sender.get_sms = self._get_sms_wrapped  # type: ignore[method-assign]
        self.sender.get_sms_batch = self._get_sms_batch_wrapped  # type: ignore[method-assign]
        self._ensure_sweep_task()

    async def __call__(
        self,
        scope: Mapping[str, Any],
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        self._ensure_sweep_task()
        scope_type = scope.get("type")
        if scope_type == "lifespan":
            while True:
                msg = await receive()
                if msg["type"] == "lifespan.startup":
                    await send({"type": "lifespan.startup.complete"})
                elif msg["type"] == "lifespan.shutdown":
                    sweep = self._sweep_task
                    bg_pending = list(self._bg_tasks)
                    self.stop()
                    tasks_to_wait = [
                        t
                        for t in ([sweep, *bg_pending] if sweep is not None else bg_pending)
                        if t is not None
                    ]
                    if tasks_to_wait:
                        await asyncio.gather(*tasks_to_wait, return_exceptions=True)
                    await send({"type": "lifespan.shutdown.complete"})
                    return
        elif scope_type == "http":
            await self._handle_http(scope, receive, send)
        elif scope_type == "websocket":
            await self._handle_websocket(scope, receive, send)

    def _ensure_sweep_task(self) -> None:
        if self._stopped or (
            self._sweep_task is not None and not self._sweep_task.done()
        ):
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return

        async def _sweeper() -> None:
            first_tick = True
            last_socket_sweep = 0
            while not self._stopped:
                await asyncio.sleep(1.5 if first_tick else 2.5)
                first_tick = False
                if self._stopped:
                    break
                try:
                    await self._reconcile_all_expired_sms()
                except asyncio.CancelledError:
                    break
                except Exception:
                    pass
                now = _now_ms()
                self._sweep_screen_policies(now)
                self._sweep_burned_streams(now)
                if now - last_socket_sweep >= 5000:
                    last_socket_sweep = now
                    for sess in list(self._sockets.values()):
                        if now - sess.last_seen > _HEARTBEAT_MS:
                            self._safe_close(
                                sess.peer, 1001, "Heartbeat expired"
                            )

        self._sweep_task = loop.create_task(_sweeper())

    def _spawn_background_reconcile(self, device_id: str) -> None:
        if self._stopped or not is_uuid(device_id):
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return

        async def _runner() -> None:
            try:
                await self._reconcile_expired_sms(device_id)
            except (asyncio.CancelledError, Exception):
                pass

        task = loop.create_task(_runner())
        self._bg_tasks.add(task)
        task.add_done_callback(self._bg_tasks.discard)

    @asynccontextmanager
    async def _hold_reconcile_lock(self, dev_id: str) -> AsyncIterator[None]:
        entry = self._reconcile_locks.get(dev_id)
        if entry is None:
            entry = [asyncio.Lock(), 0]
            self._reconcile_locks[dev_id] = entry
        entry[1] += 1
        lock: asyncio.Lock = entry[0]
        try:
            async with lock:
                yield
        finally:
            entry[1] -= 1
            if entry[1] <= 0 and self._reconcile_locks.get(dev_id) is entry:
                self._reconcile_locks.pop(dev_id, None)

    async def _reconcile_expired_sms(self, device_id: str) -> bool:
        if self._stopped or not is_uuid(device_id):
            return False
        dev_id = canonical_id(device_id)
        async with self._hold_reconcile_lock(dev_id):
            any_updated = False
            reconciled_ids: list[str] = []

            expired_cmds = await self.control.find_unreconciled_expired_sms(
                dev_id
            )
            if expired_cmds:
                try:
                    for cmd in expired_cmds:
                        cmd_id = cmd.get("id")
                        params = cmd.get("params") or {}
                        sms_id = params.get("smsId")
                        try:
                            expires_at = int(cmd.get("expiresAt", _now_ms()))
                        except (TypeError, ValueError):
                            expires_at = _now_ms()

                        if not isinstance(sms_id, str) or not is_uuid(sms_id):
                            if isinstance(cmd_id, str) and is_uuid(cmd_id):
                                reconciled_ids.append(cmd_id)
                            continue

                        existing_sms = await self._config.stores.sms.get_by_id(
                            canonical_id(sms_id)
                        )
                        if existing_sms is None:
                            if isinstance(cmd_id, str) and is_uuid(cmd_id):
                                reconciled_ids.append(cmd_id)
                            continue

                        if (
                            existing_sms.status or ""
                        ).strip().lower() == "pending":
                            if cmd.get("status") == "failed":
                                err_code = "COMMAND_FAILED"
                                raw_cmd_err = cmd.get("error")
                                err_msg = (
                                    (
                                        raw_cmd_err
                                        if isinstance(raw_cmd_err, str)
                                        else ""
                                    ).strip()
                                    or "Device failed to execute SMS command"
                                )
                                try:
                                    expires_at = int(
                                        cmd.get("finishedAt", expires_at)
                                    )
                                except (TypeError, ValueError):
                                    pass
                            elif cmd.get("status") == "indeterminate":
                                err_code = "COMMAND_INDETERMINATE"
                                raw_cmd_err = cmd.get("error")
                                err_msg = (
                                    (
                                        raw_cmd_err
                                        if isinstance(raw_cmd_err, str)
                                        else ""
                                    ).strip()
                                    or "SMS command outcome was indeterminate and no status was reported before expiry"
                                )
                            else:
                                err_code = "COMMAND_EXPIRED"
                                err_msg = (
                                    "SMS command expired before device dispatch"
                                )
                            status_payload: dict[str, Any] = {
                                "deviceId": dev_id,
                                "smsId": canonical_id(sms_id),
                                "status": "failed",
                                "failedAtInMillis": expires_at,
                                "errorCode": err_code,
                                "errorMessage": err_msg,
                            }
                            if (
                                existing_sms.sms_batch_id is not None
                                and is_uuid(existing_sms.sms_batch_id)
                            ):
                                status_payload["smsBatchId"] = canonical_id(
                                    existing_sms.sms_batch_id
                                )
                            try:
                                await self.sender.update_sms_status(
                                    status_payload, only_from_pending=True
                                )
                                any_updated = True
                            except HttpError as exc:
                                if exc.status not in (400, 403, 404):
                                    raise
                        if isinstance(cmd_id, str) and is_uuid(cmd_id):
                            reconciled_ids.append(cmd_id)
                finally:
                    if reconciled_ids:
                        await self.control.mark_expired_sms_reconciled(
                            dev_id, reconciled_ids
                        )

            # Reconcile orphaned `pending` `SENT` Sms rows (interrupted before command commit)
            sms_store = self._config.stores.sms
            list_stale_fn: Callable[..., Awaitable[list[Any]]] | None = getattr(
                sms_store, "list_stale_pending_sent", None
            )
            has_store_dispatch_fn: Callable[[str], Any] | None = getattr(
                sms_store, "has_active_dispatch", None
            )

            async def _check_store_active() -> bool:
                if not callable(has_store_dispatch_fn):
                    return False
                try:
                    res = has_store_dispatch_fn(dev_id)
                    return bool(
                        await res if inspect.isawaitable(res) else res
                    )
                except asyncio.CancelledError:
                    raise
                except Exception:
                    return True

            def _record_last_active(ts_now: int) -> None:
                self._last_active_dispatch_at.pop(dev_id, None)
                self._last_active_dispatch_at[dev_id] = ts_now
                while (
                    len(self._last_active_dispatch_at)
                    > _MAX_LAST_ACTIVE_DISPATCH_ENTRIES
                ):
                    self._last_active_dispatch_at.popitem(last=False)

            async def _is_dispatch_active() -> bool:
                local_active = has_active_sms_dispatch(dev_id, sms_store)
                store_active = await _check_store_active()
                now_curr = int(self.control.now())
                if local_active or store_active:
                    _record_last_active(now_curr)
                    return True
                return (
                    now_curr
                    - self._last_active_dispatch_at.get(dev_id, -(10**15))
                    < _POST_ACTIVE_DISPATCH_GRACE_MS
                )

            dispatch_active = await _is_dispatch_active()
            grace_ms = 120_000 if dispatch_active else 2_000
            older_than = datetime.fromtimestamp(
                (self.control.now() - grace_ms) / 1000.0, tz=timezone.utc
            )

            async def _reconcile_candidate_rows(
                raw_rows: Sequence[Any],
                seen_non_orphans: set[str] | None = None,
            ) -> tuple[bool, bool]:
                nonlocal any_updated
                candidates = [
                    m
                    for m in raw_rows
                    if not is_sms_dispatch_in_flight(m.id, sms_store)
                ]
                if not candidates:
                    return False, False

                orphan_set = set(
                    await self.control.filter_orphan_sms_ids(
                        dev_id, [m.id for m in candidates]
                    )
                )
                orphans: list[Any] = []
                for m in candidates:
                    mid = canonical_id(m.id)
                    if mid in orphan_set and not is_sms_dispatch_in_flight(
                        m.id, sms_store
                    ):
                        orphans.append(m)
                    elif seen_non_orphans is not None:
                        seen_non_orphans.add(mid)

                if not orphans:
                    return True, False

                failed_any = False
                for orphan in orphans:
                    if is_sms_dispatch_in_flight(orphan.id, sms_store):
                        if seen_non_orphans is not None:
                            seen_non_orphans.add(canonical_id(orphan.id))
                        continue
                    orphan_active = await _is_dispatch_active()
                    now_ms = int(self.control.now())
                    orphan_dt = ensure_utc(
                        orphan.requested_at
                        if getattr(orphan, "requested_at", None) is not None
                        else orphan.created_at
                    )
                    ts_ms = int(orphan_dt.timestamp() * 1000)
                    if (now_ms - ts_ms) < (
                        120_000 if orphan_active else 2_000
                    ):
                        if seen_non_orphans is not None:
                            seen_non_orphans.add(canonical_id(orphan.id))
                        continue

                    orphan_payload: dict[str, Any] = {
                        "deviceId": dev_id,
                        "smsId": canonical_id(orphan.id),
                        "status": "failed",
                        "failedAtInMillis": now_ms,
                        "errorCode": "DISPATCH_INTERRUPTED",
                        "errorMessage": "SMS dispatch was interrupted before command queueing completed",
                    }
                    if orphan.sms_batch_id and is_uuid(orphan.sms_batch_id):
                        orphan_payload["smsBatchId"] = canonical_id(
                            orphan.sms_batch_id
                        )
                    try:
                        await self.sender.update_sms_status(
                            orphan_payload, only_from_pending=True
                        )
                        any_updated = True
                        failed_any = True
                    except HttpError as exc:
                        if exc.status not in (400, 403, 404):
                            raise
                return True, failed_any

            if list_stale_fn is not None:
                cursor_mode = _stale_cursor_call_mode(list_stale_fn)
                if cursor_mode is not None:
                    page_limit = 250
                    cursor_created_at: datetime | None = None
                    cursor_id: str | None = None
                    prev_cursor_key: tuple[datetime, str] | None = None
                    for _ in range(40):
                        if self._stopped:
                            break
                        if cursor_mode == "positional":
                            fetched = await list_stale_fn(
                                dev_id,
                                older_than,
                                page_limit,
                                cursor_created_at,
                                cursor_id,
                            )
                        else:
                            fetched = await list_stale_fn(
                                dev_id,
                                older_than,
                                page_limit,
                                after_created_at=cursor_created_at,
                                after_id=cursor_id,
                            )
                        if not fetched:
                            break
                        last = fetched[-1]
                        next_cursor_id = str(canonical_id(last.id))
                        next_cursor_key = (
                            ensure_utc(last.created_at),
                            next_cursor_id,
                        )
                        if (
                            prev_cursor_key is not None
                            and next_cursor_key <= prev_cursor_key
                        ):
                            break
                        prev_cursor_key = next_cursor_key
                        cursor_created_at = last.created_at
                        cursor_id = next_cursor_id
                        await _reconcile_candidate_rows(fetched)
                        if len(fetched) < page_limit:
                            break
                else:
                    seen_non_orphan_ids: set[str] = set()
                    for _ in range(5):
                        if self._stopped:
                            break
                        query_limit = min(500, 200 + len(seen_non_orphan_ids))
                        fetched = await list_stale_fn(
                            dev_id, older_than, query_limit
                        )
                        exhausted = len(fetched) < query_limit
                        raw_candidates = [
                            m
                            for m in fetched
                            if canonical_id(m.id) not in seen_non_orphan_ids
                        ][:200]
                        had_candidates, had_orphans = (
                            await _reconcile_candidate_rows(
                                raw_candidates, seen_non_orphan_ids
                            )
                        )
                        if not had_candidates:
                            break
                        if not had_orphans:
                            if (
                                not exhausted
                                and len(seen_non_orphan_ids) < 500
                            ):
                                continue
                            break
                        if exhausted:
                            break
            else:
                for page_idx in range(40):
                    if self._stopped:
                        break
                    page_res = await sms_store.list_by_device(
                        dev_id,
                        ListSmsOptions(
                            type="sent", page=page_idx + 1, limit=200
                        ),
                    )
                    exhausted = len(page_res.data) < 200 or (
                        page_res.meta.total_pages > 0
                        and page_idx + 1 >= page_res.meta.total_pages
                    )
                    raw_candidates = [
                        m
                        for m in page_res.data
                        if (m.status or "").strip().lower() == "pending"
                        and ensure_utc(
                            m.requested_at
                            if m.requested_at is not None
                            else m.created_at
                        )
                        <= older_than
                    ]
                    if raw_candidates:
                        await _reconcile_candidate_rows(raw_candidates)
                    if exhausted:
                        break

            return any_updated or bool(reconciled_ids)

    reconcile_expired_sms = _reconcile_expired_sms

    async def _on_control_completed(
        self, device_id: str, record: dict[str, Any]
    ) -> None:
        if self._stopped or not is_uuid(device_id):
            return
        if (
            record.get("type") not in ("sms.send", "mms.send")
            or record.get("status") != "failed"
        ):
            return
        dev_id = canonical_id(device_id)
        cmd_id = record.get("id")
        params = record.get("params") or {}
        sms_id = params.get("smsId") if isinstance(params, Mapping) else None
        raw_finished = record.get("finishedAt")
        try:
            failed_at_ms = (
                int(raw_finished) if raw_finished is not None else _now_ms()
            )
        except (TypeError, ValueError):
            failed_at_ms = _now_ms()
        raw_err = record.get("error")
        err_msg = (
            (raw_err if isinstance(raw_err, str) else "").strip()
            or "Device failed to execute SMS command"
        )

        async with self._hold_reconcile_lock(dev_id):
            should_mark = False
            try:
                if isinstance(sms_id, str) and is_uuid(sms_id):
                    existing_sms = await self._config.stores.sms.get_by_id(
                        canonical_id(sms_id)
                    )
                    if (
                        existing_sms is not None
                        and (existing_sms.status or "").strip().lower()
                        == "pending"
                    ):
                        status_payload: dict[str, Any] = {
                            "deviceId": dev_id,
                            "smsId": canonical_id(sms_id),
                            "status": "failed",
                            "failedAtInMillis": failed_at_ms,
                            "errorCode": "COMMAND_FAILED",
                            "errorMessage": err_msg,
                        }
                        if (
                            existing_sms.sms_batch_id is not None
                            and is_uuid(existing_sms.sms_batch_id)
                        ):
                            status_payload["smsBatchId"] = canonical_id(
                                existing_sms.sms_batch_id
                            )
                        try:
                            await self.sender.update_sms_status(
                                status_payload, only_from_pending=True
                            )
                        except HttpError as exc:
                            if exc.status not in (400, 403, 404):
                                raise
                should_mark = True
            finally:
                if (
                    should_mark
                    and isinstance(cmd_id, str)
                    and is_uuid(cmd_id)
                ):
                    await self.control.mark_expired_sms_reconciled(
                        dev_id, [cmd_id]
                    )

    async def _reconcile_all_expired_sms(self) -> None:
        if self._stopped:
            return
        devices = await self._config.stores.devices.list()
        for dev in devices:
            if self._stopped:
                break
            try:
                await self._reconcile_expired_sms(dev.id)
            except asyncio.CancelledError:
                raise
            except Exception:
                pass

    @staticmethod
    def _safe_close(
        peer: _AsgiSocketPeer | None, code: int = 1000, reason: str = ""
    ) -> None:
        if peer is not None:
            try:
                peer.close(code, reason)
            except Exception:
                pass

    # ── Burned stream & dataAuthEpoch tracking ─────────────────────────
    def _monotonic_burn_now(self, now: int | None = None) -> int:
        ts = _now_ms() if now is None else now
        if ts > self._last_burn_now:
            self._last_burn_now = ts
        return self._last_burn_now

    def _sweep_device_burned_streams(self, raw_device_id: str, now: int | None = None) -> None:
        dev_id = canonical_id(raw_device_id)
        dev_burned = self._burned_streams.get(dev_id)
        if not dev_burned:
            return
        cutoff = self._monotonic_burn_now(now)
        expired_keys: list[str] = []
        for sid, exp in dev_burned.items():
            if exp > cutoff:
                break
            expired_keys.append(sid)
        for sid in expired_keys:
            dev_burned.pop(sid, None)
        if not dev_burned:
            self._burned_streams.pop(dev_id, None)

    def _sweep_burned_streams(self, now: int | None = None) -> None:
        cutoff = self._monotonic_burn_now(now)
        for dev_id in list(self._burned_streams.keys()):
            self._sweep_device_burned_streams(dev_id, cutoff)

    def _is_stream_burned(
        self, raw_device_id: str, stream_id: str, now: int | None = None
    ) -> bool:
        dev_id = canonical_id(raw_device_id)
        self._sweep_device_burned_streams(dev_id, now)
        dev_burned = self._burned_streams.get(dev_id)
        return stream_id in dev_burned if dev_burned is not None else False

    def _burn_stream(
        self, raw_device_id: str, stream_id: str, now: int | None = None
    ) -> None:
        dev_id = canonical_id(raw_device_id)
        ts = self._monotonic_burn_now(now)
        self._sweep_device_burned_streams(dev_id, ts)
        dev_burned = self._burned_streams.get(dev_id)
        if dev_burned is None:
            dev_burned = OrderedDict()
            self._burned_streams[dev_id] = dev_burned
        dev_burned.pop(stream_id, None)
        dev_burned[stream_id] = ts + _STREAM_BURN_TTL_MS
        while len(dev_burned) > _MAX_BURNED_STREAMS_PER_DEVICE:
            dev_burned.popitem(last=False)

    def _bump_data_auth_epoch(self, raw_device_id: str) -> None:
        dev_id = canonical_id(raw_device_id)
        nxt = self._data_auth_epoch.get(dev_id, 0) + 1
        self._data_auth_epoch.pop(dev_id, None)
        self._data_auth_epoch[dev_id] = nxt
        while len(self._data_auth_epoch) > _MAX_DATA_AUTH_EPOCHS:
            self._data_auth_epoch.popitem(last=False)

    def _bump_ws_auth_epoch(self, raw_device_id: str) -> None:
        dev_id = canonical_id(raw_device_id)
        nxt = self._ws_auth_epoch.get(dev_id, 0) + 1
        self._ws_auth_epoch.pop(dev_id, None)
        self._ws_auth_epoch[dev_id] = nxt
        while len(self._ws_auth_epoch) > _MAX_DATA_AUTH_EPOCHS:
            self._ws_auth_epoch.popitem(last=False)

    def _count_device_streams(self, device_id: str) -> int:
        return sum(
            1
            for s in self._streams.values()
            if s.device_id == device_id and not s.settled
        )

    def _abort_slot(self, pair_key: str, slot: _StreamSlot, reason: str, status: int) -> None:
        if slot.settled:
            return
        slot.settled = True
        slot.abort_status = status
        slot.abort_reason = reason
        if slot.rendezvous_handle is not None:
            slot.rendezvous_handle.cancel()
            slot.rendezvous_handle = None
        self._streams.pop(pair_key, None)
        slot.paired_event.set()
        try:
            # Drain queue if full so error signal is never blocked
            while not slot.chunk_queue.empty():
                slot.chunk_queue.get_nowait()
            slot.chunk_queue.put_nowait(_StreamErrorSignal(reason))
        except Exception:
            pass
        if slot.get_done_future is not None and not slot.get_done_future.done():
            slot.get_done_future.set_exception(HttpError(status, reason))

    def _abort_device_streams(
        self, device_id: str, reason: str, status: int = 403
    ) -> None:
        dev_id = canonical_id(device_id)
        for pair_key, slot in list(self._streams.items()):
            if slot.device_id == dev_id:
                self._abort_slot(pair_key, slot, reason, status)

    # ── Screen policies & teardown ─────────────────────────────────────
    def _sweep_screen_policies(self, now: int | None = None) -> None:
        ts = _now_ms() if now is None else now
        for dev_id in list(self._screen_policies.keys()):
            policies = self._screen_policies.get(dev_id)
            if not policies:
                continue
            for sess_id in [sid for sid, pol in policies.items() if pol.expires_at <= ts]:
                policies.pop(sess_id, None)
            if not policies:
                self._screen_policies.pop(dev_id, None)

    def _delete_screen_policy(self, raw_device_id: str, session_id: str) -> None:
        dev_id = canonical_id(raw_device_id)
        policies = self._screen_policies.get(dev_id)
        if not policies:
            return
        policies.pop(session_id, None)
        if not policies:
            self._screen_policies.pop(dev_id, None)

    def _get_screen_control_allowed(
        self, raw_device_id: str, session_id: str
    ) -> bool:
        dev_id = canonical_id(raw_device_id)
        policies = self._screen_policies.get(dev_id)
        if not policies:
            return True
        pol = policies.get(session_id)
        if pol is None:
            return True
        if pol.expires_at <= _now_ms():
            policies.pop(session_id, None)
            if not policies:
                self._screen_policies.pop(dev_id, None)
            return True
        return pol.control

    def _set_screen_policy(
        self,
        raw_device_id: str,
        session_id: str,
        allow_control: bool,
        expires_at: int | None = None,
        from_command: bool = False,
    ) -> None:
        dev_id = canonical_id(raw_device_id)
        pair_id = f"{dev_id}:{session_id}"
        now = _now_ms()
        self._sweep_screen_policies(now)

        if not from_command and allow_control:
            return
        if from_command and allow_control:
            self._delete_screen_policy(dev_id, session_id)
            pair = self._screens.get(pair_id)
            if pair is not None:
                pair.control_allowed = True
            return

        policies = self._screen_policies.get(dev_id)
        if policies is None:
            policies = OrderedDict()
            self._screen_policies[dev_id] = policies
        existing = policies.pop(session_id, None)
        policies[session_id] = _ScreenPolicy(
            control=False,
            from_command=from_command or bool(existing and existing.from_command),
            expires_at=max(
                existing.expires_at if existing else 0,
                expires_at if expires_at is not None else now + _DEFAULT_SCREEN_POLICY_TTL_MS,
                now + self._screen_rendezvous_ms + 30_000,
            ),
        )
        while len(policies) > _MAX_SCREEN_POLICIES_PER_DEVICE:
            victim = next(
                (sid for sid, entry in policies.items() if not entry.from_command),
                None,
            )
            if victim is not None:
                policies.pop(victim, None)
            else:
                policies.popitem(last=False)

        pair = self._screens.get(pair_id)
        if pair is not None:
            pair.control_allowed = False
            if pair.pending_for_device:
                self._close_screen(
                    dev_id,
                    session_id,
                    1008,
                    "Screen control is disabled for this session",
                    offender_role="consumer",
                )

    def _on_command_committed(
        self, record: dict[str, Any], was_replay: bool
    ) -> None:
        self._ensure_sweep_task()
        cmd_type = record.get("type")
        if cmd_type not in ("screen.start", "screen.stop"):
            return
        if was_replay:
            return
        rec_id = str(record["id"])
        if rec_id in self._seen_screen_commands:
            return
        if len(self._seen_screen_commands) >= _MAX_SEEN_SCREEN_COMMANDS:
            self._seen_screen_commands.popitem(last=False)
        self._seen_screen_commands[rec_id] = None

        if (
            record.get("status") == "pending"
            and int(record.get("expiresAt", 0)) > _now_ms()
        ):
            params = record.get("params") or {}
            if cmd_type == "screen.start":
                self._set_screen_policy(
                    str(record["deviceId"]),
                    str(params["sessionId"]),
                    params.get("control") is not False,
                    int(record["expiresAt"]),
                    from_command=True,
                )
            elif cmd_type == "screen.stop":
                self._delete_screen_policy(
                    str(record["deviceId"]), str(params["sessionId"])
                )
                self._close_screen(
                    str(record["deviceId"]),
                    str(params["sessionId"]),
                    1000,
                    "Screen session ended",
                )

    def _close_audio(self, device_id: str, call_id: str) -> None:
        pair_id = f"{canonical_id(device_id)}:{call_id}"
        pair = self._audio.pop(pair_id, None)
        if pair:
            self._safe_close(pair.get("device").peer if pair.get("device") else None, 1000, "Call ended")  # type: ignore[union-attr]
            self._safe_close(pair.get("consumer").peer if pair.get("consumer") else None, 1000, "Call ended")  # type: ignore[union-attr]

    def _count_device_screens(self, device_id: str) -> int:
        return sum(1 for p in self._screens.values() if p.device_id == device_id)

    def _close_screen(
        self,
        device_id: str,
        session_id: str,
        code: int = 1000,
        reason: str = "Screen session ended",
        offender_role: str | None = None,
    ) -> None:
        pair_id = f"{canonical_id(device_id)}:{session_id}"
        pair = self._screens.pop(pair_id, None)
        if pair is None:
            return
        if pair.rendezvous_handle is not None:
            pair.rendezvous_handle.cancel()
            pair.rendezvous_handle = None
        pair.pending_for_consumer.clear()
        pair.pending_for_device.clear()
        pair.pending_bytes = 0
        dev_peer = pair.device.peer if pair.device else None
        con_peer = pair.consumer.peer if pair.consumer else None
        if offender_role == "consumer":
            self._safe_close(con_peer, code, reason)
            self._safe_close(dev_peer, 1000, "Screen peer disconnected")
        elif offender_role == "device":
            self._safe_close(dev_peer, code, reason)
            self._safe_close(con_peer, 1000, "Screen peer disconnected")
        else:
            self._safe_close(dev_peer, code, reason)
            self._safe_close(con_peer, code, reason)

    # ── ControlPlane hooks ─────────────────────────────────────────────
    def _is_live(self, sess: _WsSession | None) -> bool:
        return bool(
            sess is not None
            and not sess.closed
            and sess.peer is not None
            and not sess.peer.closed_event.is_set()
            and (_now_ms() - sess.last_seen) <= _HEARTBEAT_MS
        )

    def _is_current_control_session(self, sess: _WsSession | None) -> bool:
        return bool(
            sess is not None
            and not self._stopped
            and not sess.closed
            and self._sockets.get(sess.device_id) is sess
            and self._ws_auth_epoch.get(sess.device_id, 0) == sess.auth_epoch
        )

    def _is_ready_control(self, sess: _WsSession | None) -> bool:
        return bool(
            sess is not None
            and sess.ready
            and self._is_live(sess)
            and self._is_current_control_session(sess)
        )

    def _deliver_batch(
        self, device_id: str, deliveries: list[dict[str, Any]]
    ) -> bool:
        dev_id = canonical_id(device_id)
        sess = self._sockets.get(dev_id)
        if not self._is_ready_control(sess) or sess is None or sess.peer is None:
            return False
        try:
            frames = [compact_json_dumps(delivery) for delivery in deliveries]
            byte_len = sum(len(frame.encode("utf-8")) for frame in frames)
            if sess.peer.buffered_amount() + byte_len > MAX_CONTROL_BUFFERED_BYTES:
                return False
            for frame in frames:
                sess.peer.send(frame)
            return True
        except Exception:
            return False

    async def _deliver_pending(self, device_id: str) -> bool:
        dev_id = canonical_id(device_id)
        sess = self._sockets.get(dev_id)
        if not self._is_ready_control(sess) or sess is None or sess.peer is None:
            return False
        try:
            deliveries = await self.control.pending(dev_id)
            if not self._is_ready_control(sess) or sess.peer is None:
                return False
            frames = [compact_json_dumps(delivery) for delivery in deliveries]
            byte_len = sum(len(frame.encode("utf-8")) for frame in frames)
            if sess.peer.buffered_amount() + byte_len > MAX_CONTROL_BUFFERED_BYTES:
                return False
            for frame in frames:
                sess.peer.send(frame)
            return True
        except Exception:
            return False

    async def _do_single_wake(self, dev_id: str) -> None:
        if self._stopped or self._is_ready_control(self._sockets.get(dev_id)):
            return
        device = await self._config.stores.devices.get_by_id(dev_id)
        if self._stopped or self._is_ready_control(self._sockets.get(dev_id)):
            return
        if device is not None and device.fcm_token:
            await self._fcm.send_each([wake_message(device.fcm_token)])

    async def _drive_wake_state(self, dev_id: str, state: _WakeState) -> None:
        try:
            while True:
                current_fut = state.active_waiters
                try:
                    await self._do_single_wake(dev_id)
                except asyncio.CancelledError:
                    if not current_fut.done():
                        current_fut.set_result(None)
                    if (
                        state.trailing_waiters is not None
                        and not state.trailing_waiters.done()
                    ):
                        state.trailing_waiters.set_result(None)
                    raise
                except Exception as exc:
                    if not current_fut.done():
                        current_fut.set_exception(exc)
                else:
                    if not current_fut.done():
                        current_fut.set_result(None)

                if state.trailing_waiters is None or self._stopped:
                    if (
                        state.trailing_waiters is not None
                        and not state.trailing_waiters.done()
                    ):
                        state.trailing_waiters.set_result(None)
                    break

                state.active_waiters = state.trailing_waiters
                state.trailing_waiters = None
        finally:
            if self._wake_states.get(dev_id) is state:
                self._wake_states.pop(dev_id, None)

    async def _wake_device(self, device_id: str) -> None:
        dev_id = canonical_id(device_id)
        if self._stopped or self._is_ready_control(self._sockets.get(dev_id)):
            return
        loop = asyncio.get_running_loop()
        state = self._wake_states.get(dev_id)
        if state is None:
            first_fut: asyncio.Future[None] = loop.create_future()
            first_fut.add_done_callback(
                lambda f: None if f.cancelled() else f.exception()
            )
            state = _WakeState(active_waiters=first_fut)
            self._wake_states[dev_id] = state
            state.runner = loop.create_task(
                self._drive_wake_state(dev_id, state)
            )
            await asyncio.shield(first_fut)
            return

        if state.trailing_waiters is None:
            trail_fut: asyncio.Future[None] = loop.create_future()
            trail_fut.add_done_callback(
                lambda f: None if f.cancelled() else f.exception()
            )
            state.trailing_waiters = trail_fut
        await asyncio.shield(state.trailing_waiters)

    async def _on_control_queued(
        self,
        device_id: str,
        deliveries: list[dict[str, Any]] | None = None,
    ) -> None:
        if deliveries is not None:
            if not deliveries:
                return
            if self._deliver_batch(device_id, deliveries):
                return
        else:
            if await self._deliver_pending(device_id):
                return
        await self._wake_device(device_id)

    async def _on_control_event(self, device_id: str, event: dict[str, Any]) -> None:
        dev_id_norm = canonical_id(device_id)
        raw_ev_id = event.get("id")
        if isinstance(raw_ev_id, str) and is_uuid(raw_ev_id):
            ev_key = (dev_id_norm, canonical_id(raw_ev_id))
            self._recent_created_events.pop(ev_key, None)
            self._recent_created_events[ev_key] = None
            while len(self._recent_created_events) > 256:
                self._recent_created_events.popitem(last=False)
        ev_type = event.get("type")
        data = event.get("data") or {}
        if ev_type == "voice.call":
            st = data.get("state")
            cid = str(data.get("callId", ""))
            if st in ("ended", "failed"):
                dev_id = canonical_id(device_id)
                cur = self._active_calls.get(dev_id)
                if cur and cur[0] == cid:
                    self._active_calls.pop(dev_id, None)
                self._close_audio(dev_id, cid)
        elif ev_type == "screen.session":
            st = data.get("state")
            sid = str(data.get("sessionId", ""))
            if st == "active" and isinstance(data.get("control"), bool):
                self._set_screen_policy(device_id, sid, bool(data["control"]))
            elif st in ("ended", "failed"):
                self._delete_screen_policy(device_id, sid)
                self._close_screen(
                    device_id,
                    sid,
                    1000,
                    "Screen session failed"
                    if st == "failed"
                    else "Screen session ended",
                )
        ev_id_norm = (
            canonical_id(raw_ev_id)
            if isinstance(raw_ev_id, str) and is_uuid(raw_ev_id)
            else None
        )
        already_enqueued = (
            ev_id_norm is not None
            and self.control.is_event_webhook_enqueued_in_tx(
                dev_id_norm, ev_id_norm
            )
        )
        if self._config.stores.webhooks is not None and not already_enqueued:
            try:
                await enqueue_device_event_webhook(
                    self._config.stores.webhooks,
                    device_id,
                    event,
                    deduplicate=True,
                )
                if ev_id_norm is not None:
                    await self.control.mark_event_webhooks_enqueued(
                        dev_id_norm, ev_id_norm
                    )
            except Exception:
                pass
        if self._config.on_device_event is not None:
            res = self._config.on_device_event(device_id, event)
            if inspect.isawaitable(res):
                await res

    def _on_grants_changed(self, device_id: str, grants: list[str]) -> None:
        dev_id = canonical_id(device_id)
        self._bump_ws_auth_epoch(dev_id)
        sess = self._sockets.pop(dev_id, None)
        if sess is not None:
            sess.closed = True
            if sess.peer is not None:
                try:
                    sess.peer.send_priority(
                        compact_json_dumps(
                            {
                                "kind": "ready",
                                "grants": grants,
                                "capabilities": [],
                                "health": {},
                                "lastSeenAt": _now_ms(),
                            }
                        )
                    )
                except Exception:
                    pass
                self._safe_close(sess.peer, 1000, "Authorization changed; reconnect")

        for audio_key in [k for k in self._audio if k.startswith(f"{dev_id}:")]:
            pair = self._audio.pop(audio_key, None)
            if pair:
                for role_sess in pair.values():
                    self._safe_close(role_sess.peer)
        self._active_calls.pop(dev_id, None)

        if "screen" not in grants:
            self._screen_policies.pop(dev_id, None)
            for pair in [p for p in self._screens.values() if p.device_id == dev_id]:
                self._close_screen(
                    dev_id, pair.session_id, 1008, "Screen authorization revoked"
                )
        if "data" not in grants:
            self._bump_data_auth_epoch(dev_id)
            self._abort_device_streams(dev_id, "Data authorization revoked", 403)

    async def _update_device_wrapped(
        self, device_id: str, input: Any
    ) -> Device:
        device = await self._orig_update_device(device_id, input)
        if not device.enabled:
            self._on_grants_changed(device_id, [])
        return device

    async def _revoke_device_wrapped(
        self, device_id: str, patch: Any = None
    ) -> Device:
        device = await self._orig_revoke_device(device_id, patch)
        self._burned_streams.pop(canonical_id(device_id), None)
        self._on_grants_changed(device_id, [])
        return device

    async def _get_messages_wrapped(
        self,
        device_id: str,
        opts: Any = None,
    ) -> Any:
        msg_type = (
            opts.type
            if hasattr(opts, "type")
            else (opts.get("type") if isinstance(opts, Mapping) else None)
        )
        if is_uuid(device_id) and msg_type != "received":
            await self._reconcile_expired_sms(device_id)
        return await self._orig_get_messages(device_id, opts)

    async def _get_sms_wrapped(
        self,
        device_id: str,
        sms_id: str,
    ) -> Any:
        row = await self._orig_get_sms(device_id, sms_id)
        if (row.status or "").strip().lower() == "pending":
            if await self._reconcile_expired_sms(device_id):
                row = await self._orig_get_sms(device_id, sms_id)
        return row

    async def _get_sms_batch_wrapped(
        self,
        device_id: str,
        batch_id: str,
    ) -> Any:
        res = await self._orig_get_sms_batch(device_id, batch_id)
        batch_status = (res.batch.status or "").strip().lower()
        if batch_status in ("pending", "processing") or any(
            (m.status or "").strip().lower() == "pending" for m in res.messages
        ):
            if await self._reconcile_expired_sms(device_id):
                res = await self._orig_get_sms_batch(device_id, batch_id)
        return res

    async def _device_auth(self, headers: Any, device_id: str) -> str:
        key = get_header(headers, "x-api-key")
        resolved = await resolve_device_by_api_key(
            self._config.stores.devices, key
        )
        if resolved != canonical_id(device_id):
            raise HttpError(403, "Owning device key required")
        await self.control.require_enabled(device_id)
        assert key is not None
        return key

    # ── HTTP response & body helpers ───────────────────────────────────
    @staticmethod
    async def _send_json(
        send: Callable[[dict[str, Any]], Awaitable[None]],
        body: Any,
        status: int = 200,
        extra_headers: Mapping[str, str] | None = None,
    ) -> None:
        payload = compact_json_dumps(body).encode("utf-8")
        headers: list[tuple[bytes, bytes]] = [
            (b"content-type", b"application/json; charset=utf-8"),
            (b"content-length", str(len(payload)).encode("ascii")),
        ]
        if extra_headers:
            for k, v in extra_headers.items():
                headers.append((k.lower().encode("latin-1"), v.encode("latin-1")))
        await send({"type": "http.response.start", "status": status, "headers": headers})
        await send({"type": "http.response.body", "body": payload, "more_body": False})

    async def _send_data(
        self,
        send: Callable[[dict[str, Any]], Awaitable[None]],
        data: Any,
        status: int = 200,
        *,
        strip_private: bool = True,
        extra_headers: Mapping[str, str] | None = None,
    ) -> None:
        wire = public_data(data) if strip_private else data
        await self._send_json(send, {"data": wire}, status=status, extra_headers=extra_headers)

    async def _send_error(
        self,
        send: Callable[[dict[str, Any]], Awaitable[None]],
        err: BaseException,
        extra_headers: Mapping[str, str] | None = None,
    ) -> None:
        status, body = to_response(err)
        await self._send_json(send, body, status=status, extra_headers=extra_headers)

    async def _read_json_body(
        self,
        headers: Any,
        receive: Callable[[], Awaitable[dict[str, Any]]],
        limit: int = MAX_REQUEST_BODY_BYTES,
    ) -> Any:
        raw_cl = get_header(headers, "content-length")
        expected_len: int | None = None
        if raw_cl is not None:
            trimmed = raw_cl.strip(" \t")
            if trimmed:
                if not _DIGITS_RE.fullmatch(trimmed):
                    raise bad_request("Invalid Content-Length")
                if len(trimmed) > 18:
                    raise HttpError(413, "Request body too large")
                parsed_len = int(trimmed)
                if parsed_len > limit:
                    raise HttpError(413, "Request body too large")
                expected_len = parsed_len

        chunks: list[bytes] = []
        total = 0
        while True:
            msg = await receive()
            msg_type = msg.get("type")
            if msg_type == "http.disconnect":
                raise bad_request("Request truncated")
            if msg_type == "http.request":
                chunk = msg.get("body", b"")
                if chunk:
                    total += len(chunk)
                    if total > limit:
                        raise HttpError(413, "Request body too large")
                    if expected_len is not None and total > expected_len:
                        raise bad_request("Request body exceeded Content-Length")
                    chunks.append(chunk)
                if not msg.get("more_body", False):
                    break

        if expected_len is not None and total != expected_len:
            raise bad_request("Request truncated")
        raw_bytes = b"".join(chunks)
        if not raw_bytes:
            raise bad_request("Invalid JSON")
        try:
            return strict_json_loads(raw_bytes)
        except (ValueError, UnicodeDecodeError) as exc:
            raise bad_request("Invalid JSON") from exc

    # ── Binary HTTP stream pipe (`GET|PUT /devices/{id}/streams/{streamId}`) ──
    async def _handle_stream(
        self,
        scope: Mapping[str, Any],
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
        device_id: str,
        stream_id: str | None,
    ) -> None:
        if self._stopped:
            raise HttpError(503, "Server stopping")
        if not is_uuid(device_id):
            raise HttpError(400, "Invalid device id")
        method = str(scope.get("method", "GET")).upper()
        if method not in ("GET", "PUT"):
            await self._send_json(
                send,
                {"success": False, "error": "Method not allowed"},
                status=405,
                extra_headers={"Allow": "GET, PUT", "Connection": "close"},
            )
            return
        if not stream_id or not DATA_STREAM_ID_RE.fullmatch(stream_id):
            raise HttpError(400, "Invalid stream id")

        dev_id = canonical_id(device_id)
        headers = scope.get("headers") or []

        auth_epoch = self._data_auth_epoch.get(dev_id, 0)
        identity = await require_device_access(
            self._config.stores.devices,
            headers,
            dev_id,
            self._config.server_secret,
        )
        role = "consumer" if identity.kind == "server" else "device"
        caps, _ = await asyncio.gather(
            self.control.capabilities(dev_id),
            self.control.require_enabled(dev_id),
        )
        if self._data_auth_epoch.get(dev_id, 0) != auth_epoch:
            auth_epoch = self._data_auth_epoch.get(dev_id, 0)
            caps, _ = await asyncio.gather(
                self.control.capabilities(dev_id),
                self.control.require_enabled(dev_id),
            )
        if self._stopped:
            raise HttpError(503, "Server stopping")
        if (
            "data" not in caps["grants"]
            or self._data_auth_epoch.get(dev_id, 0) != auth_epoch
        ):
            raise HttpError(403, "Device has no data grant")

        expected_bytes: int | None = None
        if method == "PUT":
            raw_ct = get_header(headers, "content-type")
            if (
                raw_ct is not None
                and raw_ct.strip(" \t")
                and not _OCTET_STREAM_RE.fullmatch(raw_ct.strip(" \t"))
            ):
                raise HttpError(
                    400, "Expected Content-Type: application/octet-stream"
                )
            raw_cl = get_header(headers, "content-length")
            if raw_cl is not None:
                trimmed = raw_cl.strip(" \t")
                if not _DIGITS_RE.fullmatch(trimmed):
                    raise HttpError(400, "Invalid Content-Length")
                if len(trimmed) > 18:
                    raise HttpError(413, self._stream_limit_msg)
                parsed_len = int(trimmed)
                if parsed_len > self._max_stream_bytes:
                    raise HttpError(413, self._stream_limit_msg)
                expected_bytes = parsed_len

        now = _now_ms()
        pair_key = f"{dev_id}:{stream_id}"
        if self._is_stream_burned(dev_id, stream_id, now):
            raise HttpError(409, "Stream id already used")

        existing = self._streams.get(pair_key)
        loop = asyncio.get_running_loop()
        preread_messages: list[dict[str, Any]] = []
        in_flight_recv: asyncio.Task[dict[str, Any]] | None = None

        if existing is not None:
            if existing.paired or existing.settled:
                raise HttpError(409, "Stream already paired")
            if (method == "PUT" and existing.writer_role is not None) or (
                method == "GET" and existing.reader_role is not None
            ):
                raise HttpError(409, "Stream method already attached")
            waiting_role = existing.writer_role or existing.reader_role
            if waiting_role == role:
                raise HttpError(
                    409, "Stream peers must be one device and one consumer"
                )

            slot = existing
            if slot.rendezvous_handle is not None:
                slot.rendezvous_handle.cancel()
                slot.rendezvous_handle = None
            if method == "PUT":
                slot.writer_role = role
                slot.expected_bytes = expected_bytes
            else:
                slot.reader_role = role
            get_done = loop.create_future()
            get_done.add_done_callback(
                lambda f: None if f.cancelled() else f.exception()
            )
            slot.get_done_future = get_done
            slot.paired = True
            self._burn_stream(dev_id, stream_id, now)
            slot.paired_event.set()
        else:
            if self._count_device_streams(dev_id) >= self._max_streams:
                raise HttpError(429, "Too many concurrent streams for device")
            slot = _StreamSlot(device_id=dev_id, stream_id=stream_id)
            if method == "PUT":
                slot.writer_role = role
                slot.expected_bytes = expected_bytes
            else:
                slot.reader_role = role

            def _on_rendezvous_timeout() -> None:
                if not slot.paired and not slot.settled:
                    self._abort_slot(
                        pair_key, slot, "Stream peer rendezvous timed out", 408
                    )

            slot.rendezvous_handle = loop.call_later(
                self._stream_rendezvous_s, _on_rendezvous_timeout
            )
            self._streams[pair_key] = slot

            if method == "GET":
                # Consume initial empty GET request body while watching for disconnect during rendezvous.
                disconnect_task = loop.create_task(
                    self._watch_get_disconnect(receive)
                )
                wait_task: asyncio.Task[bool] | None = loop.create_task(
                    slot.paired_event.wait()
                )
                handed_off_to_reader = False
                try:
                    done_set, _ = await asyncio.wait(
                        {disconnect_task, wait_task},
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                    if not wait_task.done():
                        wait_task.cancel()
                    await asyncio.gather(wait_task, return_exceptions=True)
                    wait_task = None

                    if disconnect_task in done_set and not slot.paired:
                        self._abort_slot(
                            pair_key, slot, "Stream request aborted", 408
                        )
                        raise HttpError(408, "Stream request aborted")
                    if not slot.paired:
                        raise HttpError(
                            slot.abort_status or 408,
                            slot.abort_reason
                            or "Stream peer rendezvous timed out",
                        )
                    handed_off_to_reader = True
                finally:
                    if wait_task is not None:
                        if not wait_task.done():
                            wait_task.cancel()
                        await asyncio.gather(wait_task, return_exceptions=True)
                    if not handed_off_to_reader:
                        if not disconnect_task.done():
                            disconnect_task.cancel()
                        await asyncio.gather(
                            disconnect_task, return_exceptions=True
                        )
                        if not slot.settled:
                            if slot.paired:
                                slot.reader_disconnected = True
                                self._abort_slot(
                                    pair_key,
                                    slot,
                                    "Stream reader disconnected",
                                    502,
                                )
                            else:
                                self._abort_slot(
                                    pair_key,
                                    slot,
                                    "Stream request aborted",
                                    408,
                                )

                await self._run_stream_reader(
                    pair_key, slot, receive, send, disconnect_task
                )
                return
            else:
                # Watch PUT receive() during rendezvous so client disconnect frees slot immediately,
                # while keeping any in-flight receive() task alive across pairing so zero chunks are lost.
                preread_bytes = 0
                saw_request_eof = False
                max_preread_bytes = 65_536
                wait_task_put: asyncio.Task[bool] | None = None
                handed_off_to_writer = False
                try:
                    while not slot.paired_event.is_set():
                        if preread_bytes > max_preread_bytes and not saw_request_eof:
                            await slot.paired_event.wait()
                            break
                        if in_flight_recv is None:
                            in_flight_recv = loop.create_task(_recv_coro(receive))
                        wait_task_put = loop.create_task(slot.paired_event.wait())
                        done_set, _ = await asyncio.wait(
                            {in_flight_recv, wait_task_put},
                            return_when=asyncio.FIRST_COMPLETED,
                        )
                        if not wait_task_put.done():
                            wait_task_put.cancel()
                        await asyncio.gather(
                            wait_task_put, return_exceptions=True
                        )
                        wait_task_put = None

                        if in_flight_recv not in done_set:
                            break

                        try:
                            msg = await in_flight_recv
                        except Exception as recv_err:
                            in_flight_recv = None
                            if not slot.paired:
                                self._abort_slot(
                                    pair_key, slot, "Stream request aborted", 408
                                )
                                raise HttpError(
                                    408, "Stream request aborted"
                                ) from recv_err
                            self._abort_slot(
                                pair_key, slot, "Stream writer disconnected", 502
                            )
                            raise HttpError(
                                502, "Stream writer disconnected"
                            ) from recv_err
                        in_flight_recv = None
                        mtype = msg.get("type")
                        if mtype == "http.disconnect":
                            if not slot.paired:
                                self._abort_slot(
                                    pair_key, slot, "Stream request aborted", 408
                                )
                                raise HttpError(408, "Stream request aborted")
                            preread_messages.append(msg)
                            break
                        if mtype == "http.request":
                            chunk = msg.get("body", b"")
                            preread_bytes += len(chunk)
                            if preread_bytes > self._max_stream_bytes:
                                if not slot.paired:
                                    self._abort_slot(
                                        pair_key, slot, self._stream_limit_msg, 413
                                    )
                                    raise HttpError(413, self._stream_limit_msg)
                                preread_messages.append(msg)
                                break
                            preread_messages.append(msg)
                            if not msg.get("more_body", False):
                                saw_request_eof = True

                    if not slot.paired:
                        raise HttpError(
                            slot.abort_status or 408,
                            slot.abort_reason
                            or "Stream peer rendezvous timed out",
                        )
                    handed_off_to_writer = True
                finally:
                    if wait_task_put is not None:
                        if not wait_task_put.done():
                            wait_task_put.cancel()
                        await asyncio.gather(
                            wait_task_put, return_exceptions=True
                        )
                    if not handed_off_to_writer:
                        if in_flight_recv is not None:
                            if not in_flight_recv.done():
                                in_flight_recv.cancel()
                            await asyncio.gather(
                                in_flight_recv, return_exceptions=True
                            )
                            in_flight_recv = None
                        if not slot.settled:
                            if slot.paired:
                                self._abort_slot(
                                    pair_key,
                                    slot,
                                    "Stream writer disconnected",
                                    502,
                                )
                            else:
                                self._abort_slot(
                                    pair_key,
                                    slot,
                                    "Stream request aborted",
                                    408,
                                )

        if method == "PUT":
            await self._run_stream_writer(
                pair_key,
                slot,
                receive,
                send,
                preread_messages,
                in_flight_recv,
            )
        else:
            disconnect_task = loop.create_task(self._watch_get_disconnect(receive))
            await self._run_stream_reader(
                pair_key, slot, receive, send, disconnect_task
            )

    @staticmethod
    async def _watch_get_disconnect(
        receive: Callable[[], Awaitable[dict[str, Any]]],
    ) -> None:
        try:
            while True:
                msg = await receive()
                if msg.get("type") == "http.disconnect":
                    return
        except Exception:
            return

    async def _run_stream_writer(
        self,
        pair_key: str,
        slot: _StreamSlot,
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
        preread_messages: list[dict[str, Any]] | None = None,
        in_flight_recv: asyncio.Task[dict[str, Any]] | None = None,
    ) -> None:
        bytes_transferred = 0
        expected = slot.expected_bytes
        get_done = slot.get_done_future
        assert get_done is not None
        pending_msgs: deque[dict[str, Any]] = deque(preread_messages or ())
        recv_task: asyncio.Task[dict[str, Any]] | None = None
        put_task: asyncio.Task[None] | None = None
        eof_task: asyncio.Task[None] | None = None

        def _fail_writer(status: int, reason: str) -> HttpError:
            self._abort_slot(pair_key, slot, reason, status)
            return HttpError(status, reason)

        try:
            while True:
                if slot.settled:
                    raise HttpError(
                        slot.abort_status or 502,
                        slot.abort_reason or "Stream reader disconnected",
                    )
                if slot.reader_disconnected:
                    raise _fail_writer(502, "Stream reader disconnected")

                if pending_msgs:
                    msg = pending_msgs.popleft()
                else:
                    if in_flight_recv is not None:
                        recv_task = in_flight_recv
                        in_flight_recv = None
                    else:
                        recv_task = asyncio.create_task(_recv_coro(receive))
                    done_set, _ = await asyncio.wait(
                        {recv_task, get_done},
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                    if recv_task not in done_set:
                        if not recv_task.done():
                            recv_task.cancel()
                        await asyncio.gather(recv_task, return_exceptions=True)
                        recv_task = None
                        # get_done settled early while writer still had body or EOF pending
                        if not get_done.cancelled():
                            exc = get_done.exception()
                            if isinstance(exc, HttpError):
                                raise exc
                        raise _fail_writer(502, "Stream reader disconnected")
                    try:
                        msg = await recv_task
                    except HttpError:
                        recv_task = None
                        raise
                    except Exception as recv_err:
                        recv_task = None
                        raise _fail_writer(
                            502, "Stream writer disconnected"
                        ) from recv_err
                    recv_task = None

                msg_type = msg.get("type")
                if msg_type == "http.disconnect":
                    raise _fail_writer(502, "Stream writer disconnected")
                if msg_type != "http.request":
                    continue

                chunk: bytes = msg.get("body", b"")
                if chunk:
                    next_bytes = bytes_transferred + len(chunk)
                    if next_bytes > self._max_stream_bytes:
                        raise _fail_writer(413, self._stream_limit_msg)
                    if expected is not None and next_bytes > expected:
                        raise _fail_writer(
                            400, "Stream exceeded declared Content-Length"
                        )
                    put_task = asyncio.create_task(slot.chunk_queue.put(chunk))
                    done_put, _ = await asyncio.wait(
                        {put_task, get_done},
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                    if put_task not in done_put:
                        if not put_task.done():
                            put_task.cancel()
                        await asyncio.gather(put_task, return_exceptions=True)
                        put_task = None
                        if not get_done.cancelled():
                            exc = get_done.exception()
                            if isinstance(exc, HttpError):
                                raise exc
                        raise _fail_writer(502, "Stream reader disconnected")
                    put_task = None
                    bytes_transferred = next_bytes

                if not msg.get("more_body", False):
                    if expected is not None and bytes_transferred != expected:
                        raise _fail_writer(
                            400,
                            f"Stream truncated ({bytes_transferred} of {expected} bytes)",
                        )
                    eof_task = asyncio.create_task(slot.chunk_queue.put(_STREAM_EOF))
                    done_eof, _ = await asyncio.wait(
                        {eof_task, get_done},
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                    if eof_task not in done_eof:
                        if not eof_task.done():
                            eof_task.cancel()
                        await asyncio.gather(eof_task, return_exceptions=True)
                    eof_task = None
                    break

            # Wait for GET peer to consume all chunks through clean EOF
            await get_done
            slot.settled = True
            self._streams.pop(pair_key, None)
            await self._send_data(
                send,
                {"streamId": slot.stream_id, "bytes": bytes_transferred},
                status=200,
                strip_private=False,
                extra_headers={"Connection": "close"},
            )
        except HttpError as err:
            try:
                await self._send_error(
                    send, err, extra_headers={"Connection": "close"}
                )
            except Exception:
                pass
        finally:
            for t in (in_flight_recv, recv_task, put_task, eof_task):
                if t is not None and not t.done():
                    t.cancel()
            for t in (in_flight_recv, recv_task, put_task, eof_task):
                if t is not None:
                    try:
                        await t
                    except (asyncio.CancelledError, Exception):
                        pass
            self._streams.pop(pair_key, None)
            if not slot.settled:
                self._abort_slot(
                    pair_key,
                    slot,
                    slot.abort_reason or "Stream writer disconnected",
                    slot.abort_status or 502,
                )

    async def _run_stream_reader(
        self,
        pair_key: str,
        slot: _StreamSlot,
        _receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
        disconnect_task: asyncio.Task[None],
    ) -> None:
        get_done = slot.get_done_future
        assert get_done is not None
        expected = slot.expected_bytes
        bytes_sent = 0
        headers_sent = False
        loop = asyncio.get_running_loop()

        def _mark_reader_satisfied() -> None:
            if slot.settled and slot.abort_status is not None:
                return
            slot.settled = True
            self._streams.pop(pair_key, None)
            if not get_done.done():
                get_done.set_result(None)

        def _reader_disconnected_now() -> bool:
            if not disconnect_task.done():
                return False
            cycle = getattr(send, "__self__", None)
            if (
                cycle is not None
                and getattr(cycle, "response_complete", False) is True
                and getattr(cycle, "disconnected", None) is False
            ):
                return False
            return True

        async def _drain_post_expected_writer_eof(
            prefetched: tuple[bytes | _StreamEOFType | _StreamErrorSignal, ...] = (),
        ) -> None:
            deadline = loop.time() + self._stream_rendezvous_s
            pending_items: deque[bytes | _StreamEOFType | _StreamErrorSignal] = deque(
                prefetched
            )
            while True:
                if pending_items:
                    nxt = pending_items.popleft()
                else:
                    rem = deadline - loop.time()
                    if rem <= 0:
                        self._abort_slot(
                            pair_key, slot, "Stream writer disconnected", 502
                        )
                        return
                    try:
                        nxt = await asyncio.wait_for(
                            slot.chunk_queue.get(), timeout=rem
                        )
                    except asyncio.TimeoutError:
                        self._abort_slot(
                            pair_key, slot, "Stream writer disconnected", 502
                        )
                        return

                if isinstance(nxt, _StreamEOFType):
                    _mark_reader_satisfied()
                    return
                if isinstance(nxt, _StreamErrorSignal):
                    self._abort_slot(
                        pair_key, slot, nxt.reason, slot.abort_status or 502
                    )
                    return
                if len(nxt) > 0:
                    self._abort_slot(
                        pair_key,
                        slot,
                        "Stream exceeded declared Content-Length",
                        400,
                    )
                    return

        resp_headers: list[tuple[bytes, bytes]] = [
            (b"content-type", b"application/octet-stream"),
            (b"cache-control", b"no-store"),
            (b"x-content-type-options", b"nosniff"),
            (b"connection", b"close"),
        ]
        if expected is not None:
            resp_headers.append((b"content-length", str(expected).encode("ascii")))

        q_task: asyncio.Task[bytes | _StreamEOFType | _StreamErrorSignal] | None = None
        try:
            try:
                await send(
                    {
                        "type": "http.response.start",
                        "status": 200,
                        "headers": resp_headers,
                    }
                )
                headers_sent = True
                # Flush 200 headers immediately so streaming HTTP clients exit response-header wait.
                await send(
                    {"type": "http.response.body", "body": b"", "more_body": True}
                )
            except Exception:
                if headers_sent and expected is not None and bytes_sent == expected:
                    await _drain_post_expected_writer_eof()
                    return
                slot.reader_disconnected = True
                self._abort_slot(
                    pair_key, slot, "Stream reader disconnected", 502
                )
                return

            while True:
                q_task = asyncio.create_task(slot.chunk_queue.get())
                done_set, _ = await asyncio.wait(
                    {q_task, disconnect_task},
                    return_when=asyncio.FIRST_COMPLETED,
                )
                if q_task not in done_set:
                    prefetched: tuple[
                        bytes | _StreamEOFType | _StreamErrorSignal, ...
                    ] = ()
                    if q_task.done():
                        if not q_task.cancelled() and q_task.exception() is None:
                            prefetched = (q_task.result(),)
                    else:
                        q_task.cancel()
                        await asyncio.gather(q_task, return_exceptions=True)
                    q_task = None

                    # Fixed-length HTTP clients may close socket right after reading expected byte N.
                    if expected is not None and bytes_sent == expected:
                        await _drain_post_expected_writer_eof(prefetched)
                        return

                    slot.reader_disconnected = True
                    self._abort_slot(
                        pair_key, slot, "Stream reader disconnected", 502
                    )
                    return

                item = await q_task
                q_task = None
                if isinstance(item, _StreamErrorSignal):
                    self._abort_slot(
                        pair_key, slot, item.reason, slot.abort_status or 502
                    )
                    if _reader_disconnected_now():
                        return
                    raise _AsgiStreamAbort(item.reason)

                if _reader_disconnected_now():
                    if expected is not None and bytes_sent == expected:
                        if isinstance(item, _StreamEOFType):
                            _mark_reader_satisfied()
                            return
                        if len(item) > 0:
                            self._abort_slot(
                                pair_key,
                                slot,
                                "Stream exceeded declared Content-Length",
                                400,
                            )
                            return
                        await _drain_post_expected_writer_eof()
                        return
                    slot.reader_disconnected = True
                    self._abort_slot(
                        pair_key, slot, "Stream reader disconnected", 502
                    )
                    return

                if isinstance(item, _StreamEOFType):
                    try:
                        await send(
                            {
                                "type": "http.response.body",
                                "body": b"",
                                "more_body": False,
                            }
                        )
                    except Exception:
                        if expected is not None and bytes_sent == expected:
                            _mark_reader_satisfied()
                            return
                        slot.reader_disconnected = True
                        self._abort_slot(
                            pair_key, slot, "Stream reader disconnected", 502
                        )
                        return
                    await asyncio.sleep(0)
                    await asyncio.sleep(0)
                    if _reader_disconnected_now():
                        if expected is not None and bytes_sent == expected:
                            _mark_reader_satisfied()
                            return
                        slot.reader_disconnected = True
                        self._abort_slot(
                            pair_key, slot, "Stream reader disconnected", 502
                        )
                        return
                    _mark_reader_satisfied()
                    return

                try:
                    await send(
                        {
                            "type": "http.response.body",
                            "body": item,
                            "more_body": True,
                        }
                    )
                except Exception:
                    if expected is not None and bytes_sent == expected:
                        await _drain_post_expected_writer_eof()
                        return
                    slot.reader_disconnected = True
                    self._abort_slot(
                        pair_key, slot, "Stream reader disconnected", 502
                    )
                    return
                await asyncio.sleep(0)
                await asyncio.sleep(0)
                bytes_sent += len(item)
                if _reader_disconnected_now():
                    if expected is not None and bytes_sent == expected:
                        await _drain_post_expected_writer_eof()
                        return
                    slot.reader_disconnected = True
                    self._abort_slot(
                        pair_key, slot, "Stream reader disconnected", 502
                    )
                    return
        finally:
            if q_task is not None and not q_task.done():
                q_task.cancel()
            if q_task is not None:
                await asyncio.gather(q_task, return_exceptions=True)
            if not disconnect_task.done():
                disconnect_task.cancel()
            await asyncio.gather(disconnect_task, return_exceptions=True)
            self._streams.pop(pair_key, None)
            if not slot.settled:
                self._abort_slot(
                    pair_key,
                    slot,
                    slot.abort_reason or "Stream reader disconnected",
                    slot.abort_status or 502,
                )
            if not get_done.done():
                get_done.set_exception(
                    HttpError(
                        slot.abort_status or 502,
                        slot.abort_reason or "Stream reader disconnected",
                    )
                )

    async def _handle_device_control_http(
        self,
        *,
        method: str,
        parts: list[str],
        device_id: str,
        resource: str,
        headers: Any,
        query: Mapping[str, str],
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        secret = self._config.server_secret
        await require_device_access(
            self._config.stores.devices, headers, device_id, secret
        )
        if resource == "commands":
            if method == "POST" and len(parts) == 3:
                require_server(headers, secret)
                body = await self._read_json_body(
                    headers, receive, MAX_SMALL_JSON_BODY_BYTES
                )
                require_object(body)
                await self._send_data(
                    send,
                    await self.control.submit(device_id, body),
                    status=202,
                )
                return
            if method == "GET" and len(parts) == 3:
                await self._device_auth(headers, device_id)
                await self._reconcile_expired_sms(device_id)
                await self._send_data(
                    send,
                    await self.control.pending(device_id),
                    strip_private=False,
                )
                return
            if method == "GET" and len(parts) == 4:
                await self._reconcile_expired_sms(device_id)
                await self._send_data(
                    send,
                    await self.control.command(device_id, parts[3]),
                )
                return

        elif resource == "results" and len(parts) == 3 and method == "POST":
            await self._device_auth(headers, device_id)
            body = await self._read_json_body(
                headers, receive, MAX_MEDIUM_JSON_BODY_BYTES
            )
            require_object(body)
            completed = await self.control.complete(device_id, body)
            if completed.get("status") == "expired" and completed.get(
                "type"
            ) in ("sms.send", "mms.send"):
                await self._reconcile_expired_sms(device_id)
            await self._send_data(send, completed)
            return

        elif resource == "events" and len(parts) == 3:
            if method == "GET":
                if "after" not in query:
                    after = 0
                else:
                    raw_after = query["after"]
                    if not _DIGITS_RE.fullmatch(raw_after) or len(raw_after) > 18:
                        raise bad_request("Invalid event cursor")
                    after = int(raw_after)
                ev_type = query["type"] if "type" in query else None
                await self._send_data(
                    send,
                    await self.control.events(device_id, after, ev_type),
                    strip_private=False,
                )
                return
            if method == "POST":
                await self._device_auth(headers, device_id)
                body = await self._read_json_body(
                    headers, receive, MAX_SMALL_JSON_BODY_BYTES
                )
                require_object(body)
                stored = await self.control.event(device_id, body)
                await self._send_data(send, stored, strip_private=False)
                return

        elif resource == "capabilities" and len(parts) == 3:
            if method == "GET":
                if not verify_server_secret(headers, secret):
                    await self.control.require_enabled(device_id)
                data = await self.control.capabilities(device_id)
                online = (
                    device_id in self._sockets
                    and (_now_ms() - (data["lastSeenAt"] or 0)) < _HEARTBEAT_MS
                )
                await self._send_data(
                    send,
                    {**data, "online": online},
                    strip_private=False,
                )
                return
            if method == "PATCH":
                require_server(headers, secret)
                body = await self._read_json_body(
                    headers, receive, MAX_SMALL_JSON_BODY_BYTES
                )
                require_object(body)
                require_allowed_keys(body, ("scopes",), "scopes")
                await self._send_data(
                    send,
                    await self.control.grant(device_id, body.get("scopes")),
                    strip_private=False,
                )
                return

        raise not_found("Not found")

    async def _handle_device_sms_http(
        self,
        *,
        method: str,
        parts: list[str],
        device_id: str,
        resource: str,
        headers: Any,
        query: Mapping[str, str],
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> bool:
        secret = self._config.server_secret
        devices = self._config.stores.devices

        if resource == "send-sms" and len(parts) == 3 and method == "POST":
            await require_device_access(devices, headers, device_id, secret)
            body = await self._read_json_body(
                headers, receive, MAX_REQUEST_BODY_BYTES
            )
            require_object(body)
            await self._send_data(
                send, await self.sender.send_sms({**body, "deviceId": device_id})
            )
            return True

        if resource == "send-bulk-sms" and len(parts) == 3 and method == "POST":
            await require_device_access(devices, headers, device_id, secret)
            body = await self._read_json_body(
                headers, receive, MAX_MEDIUM_JSON_BODY_BYTES
            )
            require_object(body)
            await self._send_data(
                send,
                await self.sender.send_bulk_sms({**body, "deviceId": device_id}),
            )
            return True

        if resource == "receive-sms" and len(parts) == 3 and method == "POST":
            await require_device_access(devices, headers, device_id, secret)
            body = await self._read_json_body(
                headers, receive, MAX_REQUEST_BODY_BYTES
            )
            require_object(body)
            await self._send_data(
                send,
                await self.sender.receive_sms({**body, "deviceId": device_id}),
            )
            return True

        if resource == "messages" and len(parts) == 3 and method == "GET":
            await require_device_access(devices, headers, device_id, secret)
            await self._send_data(
                send,
                await self.sender.get_messages(
                    device_id,
                    {
                        "type": query.get("type"),
                        "page": _parse_optional_query_int(query, "page"),
                        "limit": _parse_optional_query_int(query, "limit"),
                    },
                ),
            )
            return True

        if (
            resource == "get-received-sms"
            and len(parts) == 3
            and method == "GET"
        ):
            await require_device_access(devices, headers, device_id, secret)
            await self._send_data(
                send,
                await self.sender.get_received_sms(
                    device_id,
                    {
                        "page": _parse_optional_query_int(query, "page"),
                        "limit": _parse_optional_query_int(query, "limit"),
                    },
                ),
            )
            return True

        if resource == "sms-status" and len(parts) == 3 and method == "PATCH":
            await require_device_access(devices, headers, device_id, secret)
            body = await self._read_json_body(
                headers, receive, MAX_SMALL_JSON_BODY_BYTES
            )
            require_object(body)
            await self._send_data(
                send,
                await self.sender.update_sms_status(
                    {**body, "deviceId": device_id}
                ),
            )
            return True

        if resource == "sms" and len(parts) == 4 and method == "GET":
            await require_device_access(devices, headers, device_id, secret)
            await self._send_data(
                send, await self.sender.get_sms(device_id, parts[3])
            )
            return True

        if resource == "sms-batch" and len(parts) == 4 and method == "GET":
            await require_device_access(devices, headers, device_id, secret)
            await self._send_data(
                send, await self.sender.get_sms_batch(device_id, parts[3])
            )
            return True

        if resource == "media" and len(parts) == 4 and method == "GET":
            await require_device_access(devices, headers, device_id, secret)
            await self._send_data(
                send, await self.sender.get_media(device_id, parts[3])
            )
            return True

        return False

    # ── HTTP Router ────────────────────────────────────────────────────
    async def _handle_http(
        self,
        scope: Mapping[str, Any],
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        method = str(scope.get("method", "GET")).upper()
        headers = scope.get("headers") or []
        query = _parse_query_params(scope.get("query_string", b""))
        secret = self._config.server_secret
        stores = self._config.stores

        try:
            path, parts = _route_parts(scope)
            if path == "/health" and method == "GET":
                await self._send_data(
                    send, {"ok": True, "protocol": 1}, strip_private=False
                )
                return

            if len(parts) == 1 and parts[0] == "enrollments" and method == "POST":
                require_server(headers, secret)
                body = await self._read_json_body(
                    headers, receive, MAX_SMALL_JSON_BODY_BYTES
                )
                require_object(body)
                require_allowed_keys(body, ("scopes",), "scopes")
                await self._send_data(
                    send,
                    await self.control.enrollment(body.get("scopes")),
                    strip_private=False,
                )
                return

            if len(parts) == 1 and parts[0] == "devices":
                if method == "POST":
                    is_admin = verify_server_secret(headers, secret)
                    raw_token = (
                        None if is_admin else get_header(headers, "x-enrollment-token")
                    )
                    if not is_admin and (
                        not raw_token or not ENROLLMENT_TOKEN_RE.fullmatch(raw_token)
                    ):
                        raise unauthorized("Missing or invalid credentials")
                    body = await self._read_json_body(
                        headers, receive, MAX_SMALL_JSON_BODY_BYTES
                    )
                    require_object(body)
                    enrollment = (
                        {"scopes": ["sms"], "metadata": None}
                        if is_admin
                        else await self.control.consume_enrollment(raw_token)
                    )
                    registered = await self.control.register(
                        body, enrollment["scopes"]
                    )
                    pub_dev = public_data(registered.device)
                    if self._config.on_registered is not None:
                        res = self._config.on_registered(
                            pub_dev, enrollment["metadata"]
                        )
                        if inspect.isawaitable(res):
                            await res
                    await self._send_data(
                        send,
                        {**pub_dev, "apiKey": registered.api_key},
                        status=201,
                    )
                    return
                if method == "GET":
                    require_server(headers, secret)
                    await self._send_data(send, await self.sender.get_devices())
                    return

            if len(parts) == 2 and parts[0] == "devices" and is_uuid(parts[1]):
                device_id = parts[1]
                identity = await require_device_access(
                    stores.devices, headers, device_id, secret
                )
                if method == "GET":
                    device = await self.sender.get_device(device_id)
                    if device is None:
                        raise not_found("Device not found")
                    await self._send_data(send, device)
                    return
                if method == "PATCH":
                    body = await self._read_json_body(
                        headers, receive, MAX_SMALL_JSON_BODY_BYTES
                    )
                    require_object(body)
                    if identity.kind == "server" and body.get("enabled") is False:
                        device = await self.sender.revoke_device(device_id, body)
                    else:
                        device = await self.sender.update_device(device_id, body)
                    await self._send_data(send, device)
                    return

            if len(parts) >= 3 and parts[0] == "devices":
                device_id = parts[1]
                resource = parts[2]

                if resource in ("socket", "audio", "screen"):
                    raise HttpError(400, "WebSocket upgrade required")

                if resource == "streams":
                    if len(parts) != 4:
                        raise HttpError(404, "Not found")
                    try:
                        await self._handle_stream(
                            scope, receive, send, device_id, parts[3]
                        )
                    except _AsgiStreamAbort:
                        raise
                    except Exception as stream_err:
                        await self._send_error(
                            send, stream_err, extra_headers={"Connection": "close"}
                        )
                    return

                if resource in ("commands", "results", "events", "capabilities"):
                    await self._handle_device_control_http(
                        method=method,
                        parts=parts,
                        device_id=device_id,
                        resource=resource,
                        headers=headers,
                        query=query,
                        receive=receive,
                        send=send,
                    )
                    return

                if await self._handle_device_sms_http(
                    method=method,
                    parts=parts,
                    device_id=device_id,
                    resource=resource,
                    headers=headers,
                    query=query,
                    receive=receive,
                    send=send,
                ):
                    return

            # ── Stats ──────────────────────────────────────────────────
            if len(parts) == 1 and parts[0] == "stats" and method == "GET":
                require_server(headers, secret)
                await self._send_data(send, await self.sender.get_stats())
                return

            # ── Webhooks ───────────────────────────────────────────────
            if len(parts) == 1 and parts[0] == "webhooks":
                require_server(headers, secret)
                if method == "POST":
                    body = await self._read_json_body(
                        headers, receive, MAX_SMALL_JSON_BODY_BYTES
                    )
                    require_object(body)
                    await self._send_data(
                        send, await self.sender.create_webhook(body), status=201
                    )
                    return
                if method == "GET":
                    await self._send_data(send, await self.sender.list_webhooks())
                    return

            if (
                len(parts) == 2
                and parts[0] == "webhooks"
                and parts[1] == "notifications"
                and method == "GET"
            ):
                require_server(headers, secret)
                raw_sub_id = query.get("webhookSubscriptionId")
                sub_id = canonical_id(raw_sub_id) if raw_sub_id is not None else None
                if sub_id is not None and not is_uuid(sub_id):
                    raise bad_request("webhookSubscriptionId must be a UUID")
                await self._send_data(
                    send,
                    await self.sender.list_notifications(
                        {
                            "page": _parse_optional_query_int(query, "page"),
                            "limit": _parse_optional_query_int(query, "limit"),
                            "webhookSubscriptionId": sub_id,
                            "event": query.get("event") or None,
                        }
                    ),
                )
                return

            if len(parts) == 2 and parts[0] == "webhooks" and is_uuid(parts[1]):
                require_server(headers, secret)
                wh_id = parts[1]
                if method == "GET":
                    wh = await self.sender.get_webhook(wh_id)
                    if wh is None:
                        raise not_found("Webhook not found")
                    await self._send_data(send, wh)
                    return
                if method == "PATCH":
                    body = await self._read_json_body(
                        headers, receive, MAX_SMALL_JSON_BODY_BYTES
                    )
                    require_object(body)
                    await self._send_data(
                        send, await self.sender.update_webhook(wh_id, body)
                    )
                    return

            await self._send_error(send, not_found("Not found"))
        except _AsgiStreamAbort:
            raise
        except Exception as err:
            await self._send_error(send, err)

    # ── WebSocket Channels (`/socket`, `/audio/{callId}`, `/screen/{sessionId}`) ──
    @staticmethod
    async def _reject_ws_handshake(
        scope: Mapping[str, Any],
        send: Callable[[dict[str, Any]], Awaitable[None]],
        err: BaseException,
    ) -> None:
        status, body = to_response(err)
        extensions = scope.get("extensions") or {}
        if "websocket.http.response" in extensions:
            payload = compact_json_dumps(body).encode("utf-8")
            await send(
                {
                    "type": "websocket.http.response.start",
                    "status": status,
                    "headers": [
                        (b"content-type", b"application/json; charset=utf-8"),
                        (b"content-length", str(len(payload)).encode("ascii")),
                    ],
                }
            )
            await send(
                {
                    "type": "websocket.http.response.body",
                    "body": payload,
                    "more_body": False,
                }
            )
        else:
            msg = str(body.get("error", "Unauthorized"))[:120]
            await send({"type": "websocket.close", "code": 1008, "reason": msg})

    async def _authorize_ws(
        self,
        headers: Any,
        parts: list[str],
    ) -> _WsSession:
        if self._stopped:
            raise HttpError(503, "Server stopping")
        if len(parts) < 3 or parts[0] != "devices":
            raise HttpError(404, "Not found")
        resource = parts[2]
        if resource not in ("socket", "audio", "screen"):
            raise HttpError(404, "Not found")

        device_id = parts[1]
        if not is_uuid(device_id):
            raise HttpError(400, "Invalid device id")
        dev_id = canonical_id(device_id)
        ws_epoch = self._ws_auth_epoch.get(dev_id, 0)

        is_consumer = resource in ("audio", "screen") and verify_server_secret(
            headers, self._config.server_secret
        )
        if is_consumer:
            key = ""
            await self.control.require_enabled(dev_id)
        else:
            key = await self._device_auth(headers, dev_id)
        if self._stopped:
            raise HttpError(503, "Server stopping")
        if self._ws_auth_epoch.get(dev_id, 0) != ws_epoch:
            raise HttpError(403, "Authorization changed; retry")

        sub_id = parts[3] if len(parts) >= 4 else None
        if resource == "socket":
            if len(parts) != 3:
                raise HttpError(404, "Not found")
            return _WsSession(
                device_id=dev_id,
                key=key,
                role="device",
                channel="control",
                auth_epoch=ws_epoch,
            )

        if resource == "audio":
            if (
                len(parts) != 4
                or not sub_id
                or len(sub_id) > 128
                or not sub_id.strip()
                or "\r" in sub_id
                or "\n" in sub_id
                or "\x00" in sub_id
            ):
                raise HttpError(400, "Invalid call id")
            caps = await self.control.capabilities(dev_id)
            if self._stopped:
                raise HttpError(503, "Server stopping")
            if self._ws_auth_epoch.get(dev_id, 0) != ws_epoch:
                raise HttpError(403, "Authorization changed; retry")
            if "voice" not in caps["grants"]:
                raise HttpError(403, "Voice is not granted")
            active = self._active_calls.get(dev_id)
            if (
                not self._is_live(self._sockets.get(dev_id))
                or active is None
                or active[0] != sub_id
                or active[1] != "raw"
            ):
                raise HttpError(
                    409, "Raw call is not active on the current connection"
                )
            pair = self._audio.get(f"{dev_id}:{sub_id}")
            role = "consumer" if is_consumer else "device"
            if pair and role in pair:
                raise HttpError(409, "Audio peer already attached")
            return _WsSession(
                device_id=dev_id,
                key=key,
                role=role,
                channel="audio",
                call_id=sub_id,
                auth_epoch=ws_epoch,
            )

        # resource == "screen"
        if len(parts) != 4 or not sub_id or not SCREEN_SESSION_ID_RE.fullmatch(sub_id):
            raise HttpError(400, "Invalid session id")
        caps = await self.control.capabilities(dev_id)
        if self._stopped:
            raise HttpError(503, "Server stopping")
        if self._ws_auth_epoch.get(dev_id, 0) != ws_epoch:
            raise HttpError(403, "Authorization changed; retry")
        if "screen" not in caps["grants"]:
            raise HttpError(403, "Screen is not granted")
        pair_key = f"{dev_id}:{sub_id}"
        scr_pair = self._screens.get(pair_key)
        role = "consumer" if is_consumer else "device"
        if scr_pair is not None and getattr(scr_pair, role) is not None:
            raise HttpError(409, "Screen peer already attached")
        if (
            scr_pair is None
            and self._count_device_screens(dev_id) >= self._max_screen_sessions
        ):
            raise HttpError(409, "Too many active screen sessions")
        return _WsSession(
            device_id=dev_id,
            key=key,
            role=role,
            channel="screen",
            session_id=sub_id,
            auth_epoch=ws_epoch,
        )

    def _attach_ws(self, session: _WsSession, peer: _AsgiSocketPeer) -> bool:
        if self._stopped:
            self._safe_close(peer, 1001, "Server stopping")
            return False
        if self._ws_auth_epoch.get(session.device_id, 0) != session.auth_epoch:
            self._safe_close(peer, 1008, "Authorization changed; reconnect")
            return False

        session.peer = peer
        if session.channel == "control":
            prev_call = self._active_calls.pop(session.device_id, None)
            if prev_call is not None:
                self._close_audio(session.device_id, prev_call[0])
            old = self._sockets.pop(session.device_id, None)
            if old is not None:
                old.closed = True
                self._safe_close(old.peer, 1000, "Replaced by a new connection")
            self._sockets[session.device_id] = session
            return True

        if session.channel == "audio":
            assert session.call_id is not None
            active = self._active_calls.get(session.device_id)
            if (
                not self._is_live(self._sockets.get(session.device_id))
                or active is None
                or active[0] != session.call_id
                or active[1] != "raw"
            ):
                self._safe_close(
                    peer,
                    1008,
                    "Raw call is not active on the current connection",
                )
                return False
            pair_id = f"{session.device_id}:{session.call_id}"
            pair = self._audio.setdefault(pair_id, {})
            if session.role in pair:
                self._safe_close(peer, 1008, "Audio peer already attached")
                return False
            pair[session.role] = session
            return True

        # screen
        assert session.session_id is not None
        pair_id = f"{session.device_id}:{session.session_id}"
        scr_pair = self._screens.get(pair_id)
        if scr_pair is not None and getattr(scr_pair, session.role) is not None:
            self._safe_close(peer, 1008, "Screen peer already attached")
            return False
        if (
            scr_pair is None
            and self._count_device_screens(session.device_id)
            >= self._max_screen_sessions
        ):
            self._safe_close(peer, 1008, "Too many active screen sessions")
            return False

        if scr_pair is None:
            scr_pair = _ScreenPair(
                device_id=session.device_id,
                session_id=session.session_id,
                control_allowed=self._get_screen_control_allowed(
                    session.device_id, session.session_id
                ),
            )
            self._screens[pair_id] = scr_pair

        setattr(scr_pair, session.role, session)
        other = (
            scr_pair.consumer if session.role == "device" else scr_pair.device
        )
        if other is None:
            loop = asyncio.get_running_loop()
            dev_id = session.device_id
            sess_id = session.session_id
            scr_pair.rendezvous_handle = loop.call_later(
                self._screen_rendezvous_s,
                lambda: self._close_screen(
                    dev_id,
                    sess_id,
                    1008,
                    "Screen peer rendezvous timed out",
                ),
            )
            return True

        if scr_pair.rendezvous_handle is not None:
            scr_pair.rendezvous_handle.cancel()
            scr_pair.rendezvous_handle = None
        if not self._get_screen_control_allowed(
            session.device_id, session.session_id
        ):
            scr_pair.control_allowed = False
        if not scr_pair.control_allowed and scr_pair.pending_for_device:
            self._close_screen(
                session.device_id,
                session.session_id,
                1008,
                "Screen control is disabled for this session",
                offender_role="consumer",
            )
            return False

        queue = (
            scr_pair.pending_for_consumer
            if session.role == "consumer"
            else scr_pair.pending_for_device
        )
        for frame in queue:
            if peer.buffered_amount() + len(frame) > MAX_SCREEN_BUFFERED_BYTES:
                self._close_screen(
                    session.device_id,
                    session.session_id,
                    1008,
                    "Screen backpressure limit exceeded",
                )
                return False
            peer.send(frame)
            scr_pair.pending_bytes -= len(frame)
        queue.clear()
        return True

    def _detach_ws(self, session: _WsSession) -> None:
        session.closed = True
        if session.channel == "control":
            if self._sockets.get(session.device_id) is session:
                self._sockets.pop(session.device_id, None)
                active = self._active_calls.pop(session.device_id, None)
                if active is not None:
                    self._close_audio(session.device_id, active[0])
            return

        if session.channel == "audio":
            assert session.call_id is not None
            pair_id = f"{session.device_id}:{session.call_id}"
            pair = self._audio.get(pair_id)
            if not pair or pair.get(session.role) is not session:
                return
            self._audio.pop(pair_id, None)
            other_role = "consumer" if session.role == "device" else "device"
            other = pair.get(other_role)
            if other is not None:
                self._safe_close(other.peer, 1000, "Audio peer disconnected")
            return

        assert session.session_id is not None
        pair_id = f"{session.device_id}:{session.session_id}"
        scr_pair = self._screens.get(pair_id)
        if scr_pair is None or getattr(scr_pair, session.role) is not session:
            return
        self._screens.pop(pair_id, None)
        if scr_pair.rendezvous_handle is not None:
            scr_pair.rendezvous_handle.cancel()
            scr_pair.rendezvous_handle = None
        scr_pair.pending_for_consumer.clear()
        scr_pair.pending_for_device.clear()
        scr_pair.pending_bytes = 0
        other = (
            scr_pair.consumer if session.role == "device" else scr_pair.device
        )
        if other is not None:
            self._safe_close(other.peer, 1000, "Screen peer disconnected")

    async def _handle_control_frame(
        self, session: _WsSession, text: str
    ) -> None:
        if not self._is_current_control_session(session):
            return
        peer = session.peer
        assert peer is not None
        await self.control.require_enabled(session.device_id)
        if not self._is_current_control_session(session):
            return
        resolved = await resolve_device_by_api_key(
            self._config.stores.devices, session.key
        )
        if resolved != session.device_id:
            raise HttpError(403, "Key revoked")
        if not self._is_current_control_session(session):
            return

        frame = strict_json_loads(text)
        require_object(frame)
        session.last_seen = _now_ms()
        kind = frame.get("kind")

        if kind in ("hello", "heartbeat"):
            require_allowed_keys(
                frame, ("kind", "capabilities", "health"), kind
            )
            await self.control.presence(
                session.device_id,
                frame["capabilities"] if "capabilities" in frame else UNSET,
                frame["health"]
                if "health" in frame and frame["health"] is not None
                else {},
            )
            if not self._is_current_control_session(session):
                return
            caps = await self.control.capabilities(session.device_id)
            if not self._is_current_control_session(session):
                return
            peer.send_priority(compact_json_dumps({"kind": "ready", **caps}))
            session.ready = True
            await self._deliver_pending(session.device_id)
            if kind == "hello":
                self._spawn_background_reconcile(session.device_id)
        elif kind == "result":
            res_input = {k: v for k, v in frame.items() if k != "kind"}
            try:
                completed = await self.control.complete(
                    session.device_id, res_input
                )
            except HttpError as exc:
                if exc.status != 404:
                    raise
                completed = None
            if (
                completed is not None
                and completed.get("status") == "expired"
                and completed.get("type") in ("sms.send", "mms.send")
            ):
                await self._reconcile_expired_sms(session.device_id)
            if not self._is_current_control_session(session):
                return
            peer.send_priority(
                compact_json_dumps(
                    {"kind": "result.ack", "commandId": frame.get("commandId")}
                )
            )
        elif kind == "event":
            ev_input = {k: v for k, v in frame.items() if k != "kind"}
            raw_ev_id = ev_input.get("id")
            ev_key = (
                (session.device_id, canonical_id(raw_ev_id))
                if isinstance(raw_ev_id, str) and is_uuid(raw_ev_id)
                else None
            )
            if ev_key is not None:
                self._recent_created_events.pop(ev_key, None)
            await self.control.event(session.device_id, ev_input)
            created = (
                ev_key is not None and ev_key in self._recent_created_events
            )
            if ev_key is not None:
                self._recent_created_events.pop(ev_key, None)
            if not self._is_current_control_session(session):
                return
            ev_type = frame.get("type")
            ev_data = frame.get("data") or {}
            if created and ev_type == "voice.call":
                st = ev_data.get("state")
                cid = str(ev_data.get("callId", ""))
                if st == "active":
                    self._active_calls[session.device_id] = (
                        cid,
                        str(ev_data.get("mode", "")),
                    )
                elif st in ("ended", "failed"):
                    cur = self._active_calls.get(session.device_id)
                    if cur and cur[0] == cid:
                        self._active_calls.pop(session.device_id, None)
            peer.send_priority(
                compact_json_dumps({"kind": "event.ack", "id": frame.get("id")})
            )
            if (
                created
                and ev_type == "voice.call"
                and ev_data.get("state")
                in (
                    "ended",
                    "failed",
                )
            ):
                self._close_audio(
                    session.device_id, str(ev_data.get("callId", ""))
                )
        else:
            raise HttpError(400, "Unknown control frame")

    def _handle_audio_frame(
        self, session: _WsSession, text: str | None, data: bytes | None
    ) -> None:
        if text is not None or data is None or len(data) != 320:
            self._safe_close(session.peer, 1008, "Expected 320-byte PCM frame")
            return
        assert session.call_id is not None
        pair = self._audio.get(f"{session.device_id}:{session.call_id}")
        if not pair:
            return
        target_role = "consumer" if session.role == "device" else "device"
        target = pair.get(target_role)
        if (
            target is not None
            and target.peer is not None
            and target.peer.buffered_amount() < _AUDIO_BACKPRESSURE_BYTES
        ):
            target.peer.send(data)

    def _handle_screen_frame(
        self, session: _WsSession, text: str | None, data: bytes | None
    ) -> None:
        assert session.session_id is not None
        pair_id = f"{session.device_id}:{session.session_id}"
        pair = self._screens.get(pair_id)
        if pair is None or getattr(pair, session.role) is not session:
            return
        if text is not None or data is None:
            self._close_screen(
                session.device_id,
                session.session_id,
                1008,
                "Expected binary screen frame",
                offender_role=session.role,
            )
            return
        if len(data) > MAX_SCREEN_WS_PAYLOAD_BYTES:
            self._close_screen(
                session.device_id,
                session.session_id,
                1009,
                "Screen frame too large",
                offender_role=session.role,
            )
            return
        if len(data) < 2:
            self._close_screen(
                session.device_id,
                session.session_id,
                1008,
                "Invalid screen frame",
                offender_role=session.role,
            )
            return

        tag = data[0]
        if tag not in (SCREEN_FRAME_TAG_VIDEO, SCREEN_FRAME_TAG_CONTROL):
            self._close_screen(
                session.device_id,
                session.session_id,
                1008,
                "Unknown screen frame tag",
                offender_role=session.role,
            )
            return
        if tag == SCREEN_FRAME_TAG_VIDEO and session.role != "device":
            self._close_screen(
                session.device_id,
                session.session_id,
                1008,
                "Consumer cannot send video frames",
                offender_role=session.role,
            )
            return
        if (
            tag == SCREEN_FRAME_TAG_CONTROL
            and session.role == "consumer"
            and not pair.control_allowed
        ):
            self._close_screen(
                session.device_id,
                session.session_id,
                1008,
                "Screen control is disabled for this session",
                offender_role=session.role,
            )
            return

        target = pair.consumer if session.role == "device" else pair.device
        if target is not None and target.peer is not None:
            if (
                target.peer.buffered_amount() + len(data)
                > MAX_SCREEN_BUFFERED_BYTES
            ):
                self._close_screen(
                    session.device_id,
                    session.session_id,
                    1008,
                    "Screen backpressure limit exceeded",
                )
                return
            target.peer.send(data)
            return

        if pair.pending_bytes + len(data) > MAX_SCREEN_BUFFERED_BYTES:
            self._close_screen(
                session.device_id,
                session.session_id,
                1008,
                "Screen backpressure limit exceeded",
            )
            return
        copy_bytes = bytes(data)
        if session.role == "device":
            pair.pending_for_consumer.append(copy_bytes)
        else:
            pair.pending_for_device.append(copy_bytes)
        pair.pending_bytes += len(copy_bytes)

    async def _handle_websocket(
        self,
        scope: Mapping[str, Any],
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        first = await receive()
        if first.get("type") != "websocket.connect":
            return

        headers = scope.get("headers") or []

        try:
            _, parts = _route_parts(scope)
            session = await self._authorize_ws(headers, parts)
        except Exception as err:
            await self._reject_ws_handshake(scope, send, err)
            return

        await send({"type": "websocket.accept"})
        peer = _AsgiSocketPeer(send)
        writer_task = asyncio.create_task(peer.writer_loop())

        attached = self._attach_ws(session, peer)
        recv_task: asyncio.Task[dict[str, Any]] | None = None
        closed_task: asyncio.Task[bool] | None = None
        try:
            if not attached:
                await writer_task
                return

            max_limit = (
                MAX_SCREEN_WS_PAYLOAD_BYTES
                if session.channel == "screen"
                else MAX_WS_PAYLOAD_BYTES
            )

            while not peer.closed_event.is_set():
                recv_task = asyncio.create_task(_recv_coro(receive))
                closed_task = asyncio.create_task(peer.closed_event.wait())
                done_set, _ = await asyncio.wait(
                    {recv_task, closed_task},
                    return_when=asyncio.FIRST_COMPLETED,
                )
                if recv_task not in done_set:
                    if not recv_task.done():
                        recv_task.cancel()
                    await asyncio.gather(recv_task, return_exceptions=True)
                    recv_task = None
                    if not closed_task.done():
                        closed_task.cancel()
                    await asyncio.gather(closed_task, return_exceptions=True)
                    closed_task = None
                    break
                if not closed_task.done():
                    closed_task.cancel()
                await asyncio.gather(closed_task, return_exceptions=True)
                closed_task = None

                msg = await recv_task
                recv_task = None
                msg_type = msg.get("type")
                if msg_type == "websocket.disconnect":
                    peer.mark_disconnected()
                    break
                if msg_type != "websocket.receive":
                    continue

                text_val: str | None = msg.get("text")
                bytes_val: bytes | None = msg.get("bytes")

                if session.channel == "screen":
                    self._handle_screen_frame(session, text_val, bytes_val)
                    continue

                # Control & Audio frame max payload check (`1009`)
                raw_len = (
                    len(bytes_val)
                    if bytes_val is not None
                    else len(text_val.encode("utf-8"))
                    if text_val is not None
                    else 0
                )
                if raw_len > max_limit:
                    self._safe_close(peer, 1009, "Message too big")
                    break

                if session.channel == "audio":
                    self._handle_audio_frame(session, text_val, bytes_val)
                    continue

                # Control channel
                if bytes_val is not None or text_val is None:
                    self._safe_close(
                        peer, 1008, "Invalid or unauthorized control frame"
                    )
                    break
                try:
                    await self._handle_control_frame(session, text_val)
                except Exception:
                    self._safe_close(
                        peer, 1008, "Invalid or unauthorized control frame"
                    )
                    break
        finally:
            for t in (recv_task, closed_task):
                if t is not None and not t.done():
                    t.cancel()
            for t in (recv_task, closed_task):
                if t is not None:
                    try:
                        await t
                    except (asyncio.CancelledError, Exception):
                        pass
            self._detach_ws(session)
            peer.mark_disconnected()
            try:
                await asyncio.wait_for(writer_task, timeout=2.0)
            except Exception:
                if not writer_task.done():
                    writer_task.cancel()
                await asyncio.gather(writer_task, return_exceptions=True)

    def stop(self) -> None:
        self._stopped = True
        if self._sweep_task is not None and not self._sweep_task.done():
            self._sweep_task.cancel()
        for bg in list(self._bg_tasks):
            if not bg.done():
                bg.cancel()
        self._bg_tasks.clear()
        for sess in list(self._sockets.values()):
            self._safe_close(sess.peer, 1001, "Server stopping")
        for pair in list(self._audio.values()):
            for role_sess in pair.values():
                self._safe_close(role_sess.peer)
        for scr_pair in list(self._screens.values()):
            self._close_screen(
                scr_pair.device_id,
                scr_pair.session_id,
                1001,
                "Server stopping",
            )
        for pair_key, slot in list(self._streams.items()):
            self._abort_slot(pair_key, slot, "Server stopping", 503)

        for wake_state in list(self._wake_states.values()):
            if wake_state.runner is not None and not wake_state.runner.done():
                wake_state.runner.cancel()
            if not wake_state.active_waiters.done():
                wake_state.active_waiters.set_result(None)
            if (
                wake_state.trailing_waiters is not None
                and not wake_state.trailing_waiters.done()
            ):
                wake_state.trailing_waiters.set_result(None)

        self._sockets.clear()
        self._active_calls.clear()
        self._audio.clear()
        self._screens.clear()
        self._screen_policies.clear()
        self._seen_screen_commands.clear()
        self._streams.clear()
        self._burned_streams.clear()
        self._data_auth_epoch.clear()
        self._ws_auth_epoch.clear()
        self._recent_created_events.clear()
        self._last_active_dispatch_at.clear()
        self._wake_states.clear()


def create_gateway(config: GatewayConfig | Mapping[str, Any]) -> Gateway:
    if isinstance(config, GatewayConfig):
        return Gateway(config)
    return Gateway(
        GatewayConfig(
            stores=config["stores"],
            state=config["state"],
            server_secret=str(
                config.get("server_secret") or config.get("serverSecret") or ""
            ),
            fcm=config["fcm"],
            on_event=config.get("on_event") or config.get("onEvent"),
            on_device_event=(
                config.get("on_device_event") or config.get("onDeviceEvent")
            ),
            on_registered=(
                config.get("on_registered") or config.get("onRegistered")
            ),
            screen_rendezvous_timeout_ms=int(
                config.get(
                    "screen_rendezvous_timeout_ms",
                    config.get(
                        "screenRendezvousTimeoutMs", SCREEN_RENDEZVOUS_TIMEOUT_MS
                    ),
                )
            ),
            max_screen_sessions_per_device=int(
                config.get(
                    "max_screen_sessions_per_device",
                    config.get(
                        "maxScreenSessionsPerDevice",
                        MAX_SCREEN_SESSIONS_PER_DEVICE,
                    ),
                )
            ),
            stream_rendezvous_timeout_ms=int(
                config.get(
                    "stream_rendezvous_timeout_ms",
                    config.get(
                        "streamRendezvousTimeoutMs", STREAM_RENDEZVOUS_TIMEOUT_MS
                    ),
                )
            ),
            max_streams_per_device=int(
                config.get(
                    "max_streams_per_device",
                    config.get("maxStreamsPerDevice", MAX_STREAMS_PER_DEVICE),
                )
            ),
            max_stream_bytes=int(
                config.get(
                    "max_stream_bytes",
                    config.get("maxStreamBytes", MAX_STREAM_BYTES),
                )
            ),
        )
    )


__all__ = [
    "Gateway",
    "GatewayConfig",
    "MAX_CONTROL_BUFFERED_BYTES",
    "MAX_MEDIUM_JSON_BODY_BYTES",
    "MAX_REQUEST_BODY_BYTES",
    "MAX_SCREEN_BUFFERED_BYTES",
    "MAX_SCREEN_SESSIONS_PER_DEVICE",
    "MAX_SCREEN_WS_PAYLOAD_BYTES",
    "MAX_SMALL_JSON_BODY_BYTES",
    "MAX_STREAMS_PER_DEVICE",
    "MAX_STREAM_BYTES",
    "MAX_WS_PAYLOAD_BYTES",
    "SCREEN_FRAME_TAG_CONTROL",
    "SCREEN_FRAME_TAG_VIDEO",
    "SCREEN_RENDEZVOUS_TIMEOUT_MS",
    "STREAM_RENDEZVOUS_TIMEOUT_MS",
    "create_gateway",
    "public_data",
    "setup_link",
]
