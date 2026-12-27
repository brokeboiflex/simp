from __future__ import annotations

import asyncio
import base64
from collections.abc import AsyncIterator
import gc
import hashlib
import hmac
import json
import socket
from typing import Any
import uuid

import pytest
import uvicorn

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    MemoryStateStore,
    MemoryStores,
    ScreenClient,
    SimpClient,
    create_gateway,
    hash_api_key,
    verify_command_delivery,
)
from simp.client import _format_polled_command


def _make_gateway(
    *,
    server_secret: str = "r2-secret",
    stream_rendezvous_timeout_ms: int = 10_000,
    fcm_transport: Any = None,
) -> Gateway:
    stores = MemoryStores()
    state = MemoryStateStore()

    async def _default_fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="ok") for _ in msgs
            ],
        )

    return create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=server_secret,
            fcm=FcmConfig(
                project_id="r2-test",
                transport=fcm_transport or _default_fcm,
            ),
            stream_rendezvous_timeout_ms=stream_rendezvous_timeout_ms,
        )
    )


def _stream_scope(
    method: str,
    device_id: str,
    stream_id: str,
    auth_header: tuple[bytes, bytes],
    extra_headers: list[tuple[bytes, bytes]] | None = None,
) -> dict[str, Any]:
    headers: list[tuple[bytes, bytes]] = [auth_header]
    if extra_headers:
        headers.extend(extra_headers)
    return {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": method,
        "path": f"/devices/{device_id}/streams/{stream_id}",
        "query_string": b"",
        "headers": headers,
    }


def _ws_scope(
    path: str,
    auth_header: tuple[bytes, bytes],
    *,
    with_http_response_ext: bool = True,
) -> dict[str, Any]:
    scope: dict[str, Any] = {
        "type": "websocket",
        "asgi": {"version": "3.0"},
        "path": path,
        "query_string": b"",
        "headers": [auth_header],
    }
    if with_http_response_ext:
        scope["extensions"] = {"websocket.http.response": {}}
    return scope


def _decode_asgi_json(messages: list[dict[str, Any]]) -> tuple[int, Any]:
    status = int(messages[0]["status"])
    body = b"".join(
        m.get("body", b"")
        for m in messages
        if m.get("type") == "http.response.body"
    )
    return status, json.loads(body.decode("utf-8"))


# ── Item 1: Active stream writer OSError & CancelledError abort paired GET ──


async def test_active_stream_writer_oserror_and_cancelled_error_abort_paired_get() -> None:
    gw = _make_gateway()
    try:
        reg = await gw.control.register({"fcmToken": "r2-t1"}, ["data"])
        dev_id = reg.device.id
        api_key = reg.api_key

        # Case A: Active writer receive() raises OSError("Connection reset") -> GET aborts, PUT 502, _streams empty
        sid_oserr = "stream_writer_oserror_abort01"
        never = asyncio.Event()
        first_chunk_delivered = asyncio.Event()

        async def _get_recv_a() -> dict[str, Any]:
            await never.wait()
            return {"type": "http.disconnect"}

        async def _get_send_a(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and msg.get("body") == b"ab":
                first_chunk_delivered.set()

        step_a = 0
        put_sent_a: list[dict[str, Any]] = []

        async def _put_recv_a() -> dict[str, Any]:
            nonlocal step_a
            step_a += 1
            if step_a == 1:
                return {
                    "type": "http.request",
                    "body": b"ab",
                    "more_body": True,
                }
            await first_chunk_delivered.wait()
            raise OSError("Connection reset by peer")

        async def _put_send_a(msg: dict[str, Any]) -> None:
            put_sent_a.append(msg)

        res_a = await asyncio.wait_for(
            asyncio.gather(
                gw(
                    _stream_scope(
                        "GET",
                        dev_id,
                        sid_oserr,
                        (b"x-server-secret", b"r2-secret"),
                    ),
                    _get_recv_a,
                    _get_send_a,
                ),
                gw(
                    _stream_scope(
                        "PUT",
                        dev_id,
                        sid_oserr,
                        (b"x-api-key", api_key.encode("ascii")),
                        [
                            (b"content-type", b"application/octet-stream"),
                            (b"content-length", b"10"),
                        ],
                    ),
                    _put_recv_a,
                    _put_send_a,
                ),
                return_exceptions=True,
            ),
            timeout=2.0,
        )
        assert isinstance(res_a[0], RuntimeError)
        st_a, body_a = _decode_asgi_json(put_sent_a)
        assert st_a == 502
        assert "writer disconnected" in body_a["error"]
        assert gw._streams == {}

        # Case B: Active writer task receives CancelledError mid-stream -> GET aborts promptly, _streams empty
        sid_cancel = "stream_writer_cancelled_err02"
        chunk_seen_b = asyncio.Event()

        async def _get_recv_b() -> dict[str, Any]:
            await never.wait()
            return {"type": "http.disconnect"}

        async def _get_send_b(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and msg.get("body") == b"xy":
                chunk_seen_b.set()

        step_b = 0

        async def _put_recv_b() -> dict[str, Any]:
            nonlocal step_b
            step_b += 1
            if step_b == 1:
                return {
                    "type": "http.request",
                    "body": b"xy",
                    "more_body": True,
                }
            await never.wait()
            return {"type": "http.disconnect"}

        async def _put_send_b(_msg: dict[str, Any]) -> None:
            return None

        get_task = asyncio.create_task(
            gw(
                _stream_scope(
                    "GET",
                    dev_id,
                    sid_cancel,
                    (b"x-server-secret", b"r2-secret"),
                ),
                _get_recv_b,
                _get_send_b,
            )
        )
        put_task = asyncio.create_task(
            gw(
                _stream_scope(
                    "PUT",
                    dev_id,
                    sid_cancel,
                    (b"x-api-key", api_key.encode("ascii")),
                    [
                        (b"content-type", b"application/octet-stream"),
                        (b"content-length", b"10"),
                    ],
                ),
                _put_recv_b,
                _put_send_b,
            )
        )

        await asyncio.wait_for(chunk_seen_b.wait(), timeout=2.0)
        put_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(put_task, timeout=2.0)
        with pytest.raises(RuntimeError):
            await asyncio.wait_for(get_task, timeout=2.0)
        assert gw._streams == {}
    finally:
        gw.stop()


# ── Item 2: gateway.stop() and grant revocation race during WS auth/attach ──


async def test_ws_authorize_and_attach_races_with_stop_and_grant_revocation() -> None:
    # Part 1: Grant revocation racing during capabilities() AND during websocket.accept
    gw = _make_gateway()
    try:
        reg = await gw.control.register(
            {"fcmToken": "r2-ws-1"}, ["sms", "screen"]
        )
        dev_id = reg.device.id

        # 1a. Grant revoked WHILE capabilities() is returning ["sms", "screen"] inside _authorize_ws
        orig_caps = gw.control.capabilities

        async def _hooked_caps(did: str) -> dict[str, Any]:
            res = await orig_caps(did)
            # Revoke screen AFTER capabilities() fetched ["sms", "screen"]!
            await gw.control.grant(did, ["sms"])
            return res

        gw.control.capabilities = _hooked_caps  # type: ignore[method-assign]

        sent_1a: list[dict[str, Any]] = []
        conn_sent_1a = False

        async def _recv_1a() -> dict[str, Any]:
            nonlocal conn_sent_1a
            if not conn_sent_1a:
                conn_sent_1a = True
                return {"type": "websocket.connect"}
            return {"type": "websocket.disconnect"}

        async def _send_1a(msg: dict[str, Any]) -> None:
            sent_1a.append(msg)

        await gw(
            _ws_scope(
                f"/devices/{dev_id}/screen/sess_race_1a",
                (b"x-server-secret", b"r2-secret"),
            ),
            _recv_1a,
            _send_1a,
        )
        assert sent_1a[0]["type"] == "websocket.http.response.start"
        assert sent_1a[0]["status"] == 403
        assert gw._screens == {}

        # Restore capabilities and re-grant screen for 1b
        gw.control.capabilities = orig_caps  # type: ignore[method-assign]
        await gw.control.grant(dev_id, ["sms", "screen"])

        # 1b. Grant revoked WHILE `await send({"type": "websocket.accept"})` is suspended
        sent_1b: list[dict[str, Any]] = []
        conn_sent_1b = False

        async def _recv_1b() -> dict[str, Any]:
            nonlocal conn_sent_1b
            if not conn_sent_1b:
                conn_sent_1b = True
                return {"type": "websocket.connect"}
            await asyncio.sleep(5)
            return {"type": "websocket.disconnect"}

        async def _send_1b(msg: dict[str, Any]) -> None:
            sent_1b.append(msg)
            if msg.get("type") == "websocket.accept":
                await gw.control.grant(dev_id, ["sms"])

        await asyncio.wait_for(
            gw(
                _ws_scope(
                    f"/devices/{dev_id}/screen/sess_race_1b",
                    (b"x-server-secret", b"r2-secret"),
                ),
                _recv_1b,
                _send_1b,
            ),
            timeout=2.0,
        )
        assert [m["type"] for m in sent_1b] == [
            "websocket.accept",
            "websocket.close",
        ]
        assert sent_1b[1]["code"] == 1008
        assert gw._screens == {}
    finally:
        gw.stop()

    # Part 2: gw.stop() racing during `await send({"type": "websocket.accept"})` -> closes 1001, zero registrations
    gw2 = _make_gateway()
    try:
        reg2 = await gw2.control.register(
            {"fcmToken": "r2-ws-2"}, ["sms", "screen"]
        )
        dev2 = reg2.device.id
        sent_2: list[dict[str, Any]] = []
        conn_sent_2 = False

        async def _recv_2() -> dict[str, Any]:
            nonlocal conn_sent_2
            if not conn_sent_2:
                conn_sent_2 = True
                return {"type": "websocket.connect"}
            await asyncio.sleep(5)
            return {"type": "websocket.disconnect"}

        async def _send_2(msg: dict[str, Any]) -> None:
            sent_2.append(msg)
            if msg.get("type") == "websocket.accept":
                gw2.stop()

        await asyncio.wait_for(
            gw2(
                _ws_scope(
                    f"/devices/{dev2}/screen/sess_stop_race",
                    (b"x-server-secret", b"r2-secret"),
                ),
                _recv_2,
                _send_2,
            ),
            timeout=2.0,
        )
        assert [m["type"] for m in sent_2] == [
            "websocket.accept",
            "websocket.close",
        ]
        assert sent_2[1]["code"] == 1001
        assert gw2._screens == {}
        assert gw2._sockets == {}
    finally:
        gw2.stop()


# ── Item 3: Cancelling waiting GET or PUT during rendezvous cleans up ────────


async def test_cancelling_waiting_get_and_waiting_put_during_rendezvous_cleans_slot_and_tasks() -> None:
    loop = asyncio.get_running_loop()
    loop_errors: list[dict[str, Any]] = []
    prev_handler = loop.get_exception_handler()
    loop.set_exception_handler(lambda _loop, ctx: loop_errors.append(ctx))

    gw = _make_gateway(stream_rendezvous_timeout_ms=15_000)
    try:
        reg = await gw.control.register({"fcmToken": "r2-t3"}, ["data"])
        dev_id = reg.device.id
        api_key = reg.api_key
        never = asyncio.Event()

        # 1. Cancel waiting GET during rendezvous
        async def _get_recv() -> dict[str, Any]:
            await never.wait()
            return {"type": "http.disconnect"}

        async def _noop_send(_msg: dict[str, Any]) -> None:
            return None

        get_task = asyncio.create_task(
            gw(
                _stream_scope(
                    "GET",
                    dev_id,
                    "stream_cancel_waiting_get_01",
                    (b"x-server-secret", b"r2-secret"),
                ),
                _get_recv,
                _noop_send,
            )
        )
        while len(gw._streams) == 0:
            await asyncio.sleep(0.005)
        assert len(gw._streams) == 1

        get_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await get_task
        assert gw._streams == {}

        # 2. Cancel waiting PUT during rendezvous (after pre-reading first chunk while in_flight_recv is pending)
        put_preread_done = asyncio.Event()
        put_step = 0

        async def _put_recv() -> dict[str, Any]:
            nonlocal put_step
            put_step += 1
            if put_step == 1:
                put_preread_done.set()
                return {
                    "type": "http.request",
                    "body": b"preread",
                    "more_body": True,
                }
            await never.wait()
            return {"type": "http.disconnect"}

        put_task = asyncio.create_task(
            gw(
                _stream_scope(
                    "PUT",
                    dev_id,
                    "stream_cancel_waiting_put_02",
                    (b"x-api-key", api_key.encode("ascii")),
                    [(b"content-type", b"application/octet-stream")],
                ),
                _put_recv,
                _noop_send,
            )
        )
        await asyncio.wait_for(put_preread_done.wait(), timeout=2.0)
        await asyncio.sleep(0.01)
        assert len(gw._streams) == 1

        put_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await put_task
        assert gw._streams == {}

        del get_task, put_task
        gc.collect()
        await asyncio.sleep(0)
        assert loop_errors == []
    finally:
        gw.stop()
        loop.set_exception_handler(prev_handler)


# ── Item 4: Screen policy installed synchronously post-commit before FCM ─────


async def test_screen_start_policy_installed_synchronously_before_fcm_and_concurrent_retries() -> None:
    observed_during_fcm: list[bool] = []
    target_sid = "scr_sync_policy_01"
    gw_ref: list[Gateway] = []
    dev_ref: list[str] = []

    async def _probe_fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        if gw_ref and dev_ref:
            observed_during_fcm.append(
                gw_ref[0]._get_screen_control_allowed(dev_ref[0], target_sid)
            )
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="ok") for _ in msgs
            ],
        )

    gw = _make_gateway(fcm_transport=_probe_fcm)
    gw_ref.append(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "r2-fcm-probe"}, ["sms", "screen"]
        )
        dev_id = reg.device.id
        dev_ref.append(dev_id)

        assert gw._get_screen_control_allowed(dev_id, target_sid) is True
        await gw.control.submit(
            dev_id,
            {
                "type": "screen.start",
                "params": {"sessionId": target_sid, "control": False},
                "idempotencyKey": "sync-policy-idem-1",
            },
        )
        # Already False inside fcm.send_each BEFORE submit() even returned!
        assert observed_during_fcm == [False]
        assert gw._get_screen_control_allowed(dev_id, target_sid) is False

        # Concurrent retries on a fresh sessionId never poison policy installation
        race_sid = "scr_sync_policy_02"
        await asyncio.gather(
            *(
                gw.control.submit(
                    dev_id,
                    {
                        "type": "screen.start",
                        "params": {"sessionId": race_sid, "control": False},
                        "idempotencyKey": "sync-policy-race-key",
                    },
                )
                for _ in range(12)
            )
        )
        assert gw._get_screen_control_allowed(dev_id, race_sid) is False
    finally:
        gw.stop()


# ── Item 5: complete_command(result=None) vs omitted result ──────────────────


@pytest.fixture
async def live_r2_url() -> AsyncIterator[tuple[str, Gateway]]:
    gw = _make_gateway()
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    sock.listen(128)
    port = sock.getsockname()[1]
    srv = uvicorn.Server(
        uvicorn.Config(
            gw,
            host="127.0.0.1",
            port=port,
            log_level="critical",
            ws="websockets-sansio",
        )
    )
    srv.install_signal_handlers = lambda: None  # type: ignore[method-assign]
    task = asyncio.create_task(srv.serve(sockets=[sock]))
    while not srv.started:
        await asyncio.sleep(0.01)
    try:
        yield f"http://127.0.0.1:{port}", gw
    finally:
        gw.stop()
        srv.should_exit = True
        try:
            await asyncio.wait_for(task, timeout=3.0)
        except Exception:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        sock.close()


async def test_client_complete_command_explicit_null_vs_omitted_and_polled_format(
    live_r2_url: tuple[str, Gateway],
) -> None:
    base_url, gw = live_r2_url
    reg = await gw.control.register({"fcmToken": "r2-t5"}, list(ALL_SCOPES))
    dev_id = reg.device.id
    api_key = reg.api_key

    async with AsyncSimpClient(base_url, server_secret="r2-secret") as admin, AsyncSimpClient(
        base_url, api_key=api_key
    ) as phone:
        # 1. Omitted `result` does NOT send `"result"` and `_format_polled_command` does NOT fabricate `"result": None`
        c_omitted = await admin.submit_command(
            dev_id, "ui.global", {"action": "home"}, idempotency_key="r2-omit"
        )
        done_omitted = await phone.complete_command(
            dev_id, c_omitted["id"], "succeeded"
        )
        assert "result" not in done_omitted
        polled_omitted = _format_polled_command(done_omitted)
        assert "result" not in polled_omitted

        # 2. Explicit `result=None` sends `"result": null` and `_format_polled_command` preserves `"result": None`
        c_null = await admin.submit_command(
            dev_id, "ui.global", {"action": "back"}, idempotency_key="r2-null"
        )
        done_null = await phone.complete_command(
            dev_id, c_null["id"], "succeeded", result=None
        )
        assert "result" in done_null and done_null["result"] is None
        polled_null = _format_polled_command(done_null)
        assert "result" in polled_null and polled_null["result"] is None

        # 3. Sync `SimpClient.complete_command(..., result=None)` also preserves `"result": null`
        c_sync = await admin.submit_command(
            dev_id,
            "ui.global",
            {"action": "recents"},
            idempotency_key="r2-sync-null",
        )

        def _sync_complete() -> dict[str, Any]:
            with SimpClient(base_url, api_key=api_key) as sync_phone:
                return sync_phone.complete_command(
                    dev_id, c_sync["id"], "succeeded", result=None
                )

        done_sync = await asyncio.to_thread(_sync_complete)
        assert "result" in done_sync and done_sync["result"] is None


# ── Item 6: Single-flight ScreenClient.close() ──────────────────────────────


class _SlowClosingMockSocket:
    def __init__(self, close_delay_s: float = 0.06) -> None:
        self.close_calls = 0
        self._delay = close_delay_s
        self._closed_evt = asyncio.Event()

    async def send(self, message: bytes) -> None:
        del message
        return None

    async def recv(self) -> bytes:
        await self._closed_evt.wait()
        raise asyncio.CancelledError()

    async def close(self, code: int = 1000, reason: str = "") -> None:
        del code, reason
        self.close_calls += 1
        await asyncio.sleep(self._delay)
        self._closed_evt.set()


async def test_screen_client_close_is_single_flight_and_cancellation_safe() -> None:
    # 1. Concurrent sc.close() calls invoke ws.close() exactly once
    ws1 = _SlowClosingMockSocket(0.05)
    sc1 = ScreenClient(ws1)
    await asyncio.gather(
        sc1.close(1000, "a"),
        sc1.close(1000, "b"),
        sc1.close(1000, "c"),
    )
    assert ws1.close_calls == 1
    assert sc1.is_closed is True
    assert sc1._reader_task.done() is True

    # 2. Cancelling first close() caller mid-flight still lets single-flight close finish cleanly
    ws2 = _SlowClosingMockSocket(0.08)
    sc2 = ScreenClient(ws2)
    t1 = asyncio.create_task(sc2.close(1000, "first"))
    await asyncio.sleep(0.01)
    t1.cancel()
    with pytest.raises(asyncio.CancelledError):
        await t1

    await sc2.close(1000, "second")
    assert ws2.close_calls == 1
    assert sc2.is_closed is True
    assert sc2._reader_task.done() is True


# ── Item 7: Strict unpadded canonical base64url in verify_command_delivery ──


async def test_verify_command_delivery_rejects_padded_and_non_canonical_base64url() -> None:
    gw = _make_gateway()
    try:
        reg = await gw.control.register({"fcmToken": "r2-t7"}, ["ui"])
        dev_id = reg.device.id
        key_hash = hash_api_key(reg.api_key)

        # Find a payload length with len(payload) % 4 != 0 so `=` padding and trailing pad bits exist
        chosen_delivery: dict[str, str] | None = None
        for pad_try in range(1, 6):
            cmd = await gw.control.submit(
                dev_id,
                {
                    "type": "ui.find",
                    "params": {"text": "x" * pad_try},
                    "idempotencyKey": f"b64-pad-{pad_try}",
                },
            )
            deliveries = await gw.control.pending(dev_id)
            candidate = next(
                d
                for d in deliveries
                if verify_command_delivery(d, key_hash)["id"] == cmd["id"]
            )
            if len(candidate["payload"]) % 4 in (2, 3):
                chosen_delivery = candidate
                break

        assert chosen_delivery is not None
        unpadded_payload = chosen_delivery["payload"]

        # 1. `=`-padded base64url (even with valid HMAC over the padded string!) must be rejected
        padded_payload = unpadded_payload + (
            "=" * ((-len(unpadded_payload)) % 4)
        )
        padded_sig = hmac.new(
            key_hash.encode("utf-8"),
            padded_payload.encode("ascii"),
            hashlib.sha256,
        ).hexdigest()
        with pytest.raises(ValueError, match="Malformed command delivery"):
            verify_command_delivery(
                {
                    "kind": "command",
                    "payload": padded_payload,
                    "signature": padded_sig,
                },
                key_hash,
            )

        # 2. Non-canonical trailing pad bits (mutating low bit of final base64url char) must be rejected
        b64url_alphabet = (
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        )
        last_idx = b64url_alphabet.index(unpadded_payload[-1])
        mutated_last = b64url_alphabet[last_idx ^ 1]
        non_canonical_payload = unpadded_payload[:-1] + mutated_last
        # Confirm stdlib urlsafe_b64decode would have decoded it to identical bytes without our check
        raw_orig = base64.urlsafe_b64decode(padded_payload.encode("ascii"))
        raw_mut = base64.urlsafe_b64decode(
            (
                non_canonical_payload
                + ("=" * ((-len(non_canonical_payload)) % 4))
            ).encode("ascii")
        )
        assert raw_orig == raw_mut

        non_canonical_sig = hmac.new(
            key_hash.encode("utf-8"),
            non_canonical_payload.encode("ascii"),
            hashlib.sha256,
        ).hexdigest()
        with pytest.raises(ValueError, match="Invalid command payload encoding"):
            verify_command_delivery(
                {
                    "kind": "command",
                    "payload": non_canonical_payload,
                    "signature": non_canonical_sig,
                },
                key_hash,
            )
    finally:
        gw.stop()
