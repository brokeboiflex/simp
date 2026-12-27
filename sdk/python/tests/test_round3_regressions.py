from __future__ import annotations

import asyncio
import base64
import gc
import hashlib
import hmac
import json
from typing import Any
import uuid

import pytest

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    HttpError,
    MemoryStateStore,
    MemoryStores,
    ScreenClient,
    compact_json_dumps,
    create_gateway,
    encode_screen_control_frame,
    hash_api_key,
    verify_command_delivery,
)


def _make_gateway(
    *,
    server_secret: str = "r3-secret",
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
                project_id="r3-test",
                transport=fcm_transport or _default_fcm,
            ),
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


# ── Item 1: was_replay from _device_tx prior + serialized policy before on_queued ─


async def test_submit_screen_policy_after_403_grant_retry_and_concurrent_crossover() -> None:
    observed_during_fcm: list[tuple[str, bool]] = []
    gw_ref: list[Gateway] = []
    dev_ref: list[str] = []
    active_sid_ref: list[str] = [""]

    async def _probe_fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        if gw_ref and dev_ref and active_sid_ref[0]:
            sid = active_sid_ref[0]
            observed_during_fcm.append(
                (sid, gw_ref[0]._get_screen_control_allowed(dev_ref[0], sid))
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
        # Part A: Start WITHOUT "screen" grant -> first submit writes idempotency:... then fails 403 in _device_tx
        reg = await gw.control.register({"fcmToken": "r3-t1"}, ["sms"])
        dev_id = reg.device.id
        dev_ref.append(dev_id)

        sid_retry = "scr_403_then_retry_01"
        active_sid_ref[0] = sid_retry
        with pytest.raises(HttpError) as err_403:
            await gw.control.submit(
                dev_id,
                {
                    "type": "screen.start",
                    "params": {"sessionId": sid_retry, "control": False},
                    "idempotencyKey": "idem-403-then-grant",
                },
            )
        assert err_403.value.status == 403
        assert gw._get_screen_control_allowed(dev_id, sid_retry) is True

        # Grant "screen" and retry with the EXACT SAME idempotencyKey -> must install control=False!
        await gw.control.grant(dev_id, ["sms", "screen"])
        await gw.control.submit(
            dev_id,
            {
                "type": "screen.start",
                "params": {"sessionId": sid_retry, "control": False},
                "idempotencyKey": "idem-403-then-grant",
            },
        )
        assert (sid_retry, False) in observed_during_fcm
        assert gw._get_screen_control_allowed(dev_id, sid_retry) is False

        # Part B: Concurrent idempotent submits on the same device serialize cleanly under _hold_submit_lock!
        sid_cross = "scr_crossover_race_02"
        active_sid_ref[0] = sid_cross
        observed_during_fcm.clear()

        orig_transact = gw.control.store.transact
        idem_calls = 0
        call2_finished_idem = asyncio.Event()

        async def _crossover_transact(key: str, fn: Any) -> Any:
            nonlocal idem_calls
            res = await orig_transact(key, fn)
            if key.startswith("idempotency:") and "crossover" in key or (
                key.startswith("idempotency:") and active_sid_ref[0] == sid_cross
            ):
                idem_calls += 1
                if idem_calls == 1:
                    # Pause Call 1 briefly after _idem_tx; _hold_submit_lock prevents Call 2 from overtaking!
                    await asyncio.sleep(0.02)
                    assert not call2_finished_idem.is_set()
                elif idem_calls == 2:
                    call2_finished_idem.set()
            return res

        gw.control.store.transact = _crossover_transact  # type: ignore[method-assign]

        r1, r2 = await asyncio.gather(
            gw.control.submit(
                dev_id,
                {
                    "type": "screen.start",
                    "params": {"sessionId": sid_cross, "control": False},
                    "idempotencyKey": "idem-crossover-key",
                },
            ),
            gw.control.submit(
                dev_id,
                {
                    "type": "screen.start",
                    "params": {"sessionId": sid_cross, "control": False},
                    "idempotencyKey": "idem-crossover-key",
                },
            ),
        )
        assert r1["id"] == r2["id"]
        # Every single FCM send_each invocation MUST see control_allowed == False!
        assert observed_during_fcm
        assert all(allowed is False for _s, allowed in observed_during_fcm)
        assert gw._get_screen_control_allowed(dev_id, sid_cross) is False
        assert gw.control._submit_locks == {}
    finally:
        gw.stop()


# ── Item 2: Cancel & await active child tasks (put_task, recv_task, WS tasks) ─


async def test_cancelling_stream_writer_during_queue_put_and_ws_leaves_zero_pending_tasks() -> None:
    loop = asyncio.get_running_loop()
    loop_errors: list[dict[str, Any]] = []
    prev_handler = loop.get_exception_handler()
    loop.set_exception_handler(lambda _loop, ctx: loop_errors.append(ctx))

    gw = _make_gateway()
    try:
        reg = await gw.control.register(
            {"fcmToken": "r3-t2"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        api_key = reg.api_key
        never = asyncio.Event()

        # Trigger sweeper once upfront so baseline includes _sweep_task
        await gw(
            {
                "type": "http",
                "asgi": {"version": "3.0"},
                "method": "GET",
                "path": "/health",
                "query_string": b"",
                "headers": [],
            },
            lambda: never.wait(),  # type: ignore[arg-type,return-value]
            lambda _m: asyncio.sleep(0),
        )
        baseline_tasks = set(asyncio.all_tasks())

        # Case A: Cancel active PUT while blocked inside `slot.chunk_queue.put(chunk2)` (backpressured queue!)
        sid_qput = "stream_cancel_in_queue_put01"
        get_stall_gate = asyncio.Event()
        put_on_chunk_3 = asyncio.Event()

        async def _slow_get_recv() -> dict[str, Any]:
            await never.wait()
            return {"type": "http.disconnect"}

        async def _slow_get_send(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and msg.get("body"):
                # Stall reader while holding chunk 1 so chunk 2 fills queue(maxsize=1) and chunk 3 blocks put_task!
                await get_stall_gate.wait()

        put_step = 0

        async def _fast_put_recv() -> dict[str, Any]:
            nonlocal put_step
            put_step += 1
            if put_step <= 3:
                if put_step == 3:
                    put_on_chunk_3.set()
                return {
                    "type": "http.request",
                    "body": f"chunk{put_step}".encode("ascii"),
                    "more_body": True,
                }
            await never.wait()
            return {"type": "http.disconnect"}

        async def _noop_send(_msg: dict[str, Any]) -> None:
            return None

        get_t = asyncio.create_task(
            gw(
                _stream_scope(
                    "GET",
                    dev_id,
                    sid_qput,
                    (b"x-server-secret", b"r3-secret"),
                ),
                _slow_get_recv,
                _slow_get_send,
            )
        )
        put_t = asyncio.create_task(
            gw(
                _stream_scope(
                    "PUT",
                    dev_id,
                    sid_qput,
                    (b"x-api-key", api_key.encode("ascii")),
                    [(b"content-type", b"application/octet-stream")],
                ),
                _fast_put_recv,
                _noop_send,
            )
        )

        await asyncio.wait_for(put_on_chunk_3.wait(), timeout=2.0)
        await asyncio.sleep(0.01)  # Ensure put_task is actively parked on chunk_queue.put()

        put_t.cancel()
        with pytest.raises(asyncio.CancelledError):
            await put_t

        get_stall_gate.set()
        with pytest.raises(RuntimeError):
            await asyncio.wait_for(get_t, timeout=2.0)

        assert gw._streams == {}
        assert set(asyncio.all_tasks()) == baseline_tasks

        # Case B: Cancel active `_handle_websocket` while parked on `asyncio.wait({recv_task, closed_task})`
        ws_accepted = asyncio.Event()
        ws_conn_sent = False

        async def _ws_recv() -> dict[str, Any]:
            nonlocal ws_conn_sent
            if not ws_conn_sent:
                ws_conn_sent = True
                return {"type": "websocket.connect"}
            await never.wait()
            return {"type": "websocket.disconnect"}

        async def _ws_send(msg: dict[str, Any]) -> None:
            if msg.get("type") == "websocket.accept":
                ws_accepted.set()

        ws_task = asyncio.create_task(
            gw(
                {
                    "type": "websocket",
                    "asgi": {"version": "3.0"},
                    "path": f"/devices/{dev_id}/socket",
                    "query_string": b"",
                    "headers": [(b"x-api-key", api_key.encode("ascii"))],
                },
                _ws_recv,
                _ws_send,
            )
        )
        await asyncio.wait_for(ws_accepted.wait(), timeout=2.0)
        await asyncio.sleep(0.01)
        assert dev_id in gw._sockets

        ws_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await ws_task

        assert gw._sockets == {}
        assert set(asyncio.all_tasks()) == baseline_tasks

        # Case C: Cancel active PUT while parked inside `recv_task = asyncio.create_task(_recv_coro(receive))`
        sid_recv_cancel = "stream_cancel_in_writer_recv"
        chunk1_delivered_c = asyncio.Event()

        async def _get_recv_c() -> dict[str, Any]:
            await never.wait()
            return {"type": "http.disconnect"}

        async def _get_send_c(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and msg.get("body") == b"c1":
                chunk1_delivered_c.set()

        step_c = 0

        async def _put_recv_c() -> dict[str, Any]:
            nonlocal step_c
            step_c += 1
            if step_c == 1:
                return {
                    "type": "http.request",
                    "body": b"c1",
                    "more_body": True,
                }
            await never.wait()
            return {"type": "http.disconnect"}

        get_tc = asyncio.create_task(
            gw(
                _stream_scope(
                    "GET",
                    dev_id,
                    sid_recv_cancel,
                    (b"x-server-secret", b"r3-secret"),
                ),
                _get_recv_c,
                _get_send_c,
            )
        )
        put_tc = asyncio.create_task(
            gw(
                _stream_scope(
                    "PUT",
                    dev_id,
                    sid_recv_cancel,
                    (b"x-api-key", api_key.encode("ascii")),
                    [(b"content-type", b"application/octet-stream")],
                ),
                _put_recv_c,
                _noop_send,
            )
        )
        await asyncio.wait_for(chunk1_delivered_c.wait(), timeout=2.0)
        await asyncio.sleep(0.01)

        put_tc.cancel()
        with pytest.raises(asyncio.CancelledError):
            await put_tc
        with pytest.raises(RuntimeError):
            await asyncio.wait_for(get_tc, timeout=2.0)

        assert gw._streams == {}
        assert set(asyncio.all_tasks()) == baseline_tasks

        del get_t, put_t, ws_task, get_tc, put_tc
        gc.collect()
        await asyncio.sleep(0)
        assert loop_errors == []
    finally:
        gw.stop()
        loop.set_exception_handler(prev_handler)


async def test_cancelling_client_screen_record_during_meta_watch_leaves_zero_pending_tasks(
    tmp_path: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    gw = _make_gateway()
    try:
        reg = await gw.control.register(
            {"fcmToken": "r3-rec"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        mock_sock = _MockScreenSocket()

        async with AsyncSimpClient(
            "http://127.0.0.1:9999", server_secret="r3-secret"
        ) as client:
            submitted = asyncio.Event()

            async def _fake_screen_connect(
                _did: str, _sid: str, **_kw: Any
            ) -> ScreenClient:
                return ScreenClient(mock_sock, control=False)

            async def _fake_submit_command(
                did: str, cmd_type: str, params: Any, **kw: Any
            ) -> dict[str, Any]:
                res = await gw.control.submit(
                    did,
                    {
                        "type": cmd_type,
                        "params": params,
                        "idempotencyKey": kw.get("idempotency_key", "k"),
                    },
                )
                if cmd_type == "screen.start":
                    submitted.set()
                return res

            async def _fake_get_command(did: str, cid: str) -> dict[str, Any]:
                return await gw.control.command(did, cid)

            monkeypatch.setattr(client, "screen_connect", _fake_screen_connect)
            monkeypatch.setattr(client, "submit_command", _fake_submit_command)
            monkeypatch.setattr(client, "get_command", _fake_get_command)

            baseline = set(asyncio.all_tasks())
            rec_task = asyncio.create_task(
                client.screen_record(dev_id, tmp_path / "cancel.h264")
            )
            await asyncio.wait_for(submitted.wait(), timeout=2.0)
            await asyncio.sleep(0.02)

            rec_task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await rec_task

            assert set(asyncio.all_tasks()) == baseline
    finally:
        gw.stop()


# ── Item 3: Replaced control socket does not resurrect old active voice.call ─


async def test_replaced_control_socket_finishing_event_does_not_resurrect_active_call() -> None:
    gw = _make_gateway()
    try:
        reg = await gw.control.register(
            {"fcmToken": "r3-t3"}, ["sms", "voice"]
        )
        dev_id = reg.device.id
        api_key = reg.api_key

        orig_event = gw.control.event
        s1_in_event = asyncio.Event()
        release_s1_event = asyncio.Event()

        async def _hooked_event(
            did: str, ev: dict[str, Any]
        ) -> dict[str, Any]:
            res = await orig_event(did, ev)
            s1_in_event.set()
            await release_s1_event.wait()
            return res

        gw.control.event = _hooked_event  # type: ignore[method-assign]

        # Connect control socket S1 and send voice.call state="active"
        s1_step = 0
        hold = asyncio.Event()

        async def _s1_recv() -> dict[str, Any]:
            nonlocal s1_step
            s1_step += 1
            if s1_step == 1:
                return {"type": "websocket.connect"}
            if s1_step == 2:
                return {
                    "type": "websocket.receive",
                    "text": json.dumps(
                        {
                            "kind": "event",
                            "id": str(uuid.uuid4()),
                            "type": "voice.call",
                            "data": {
                                "callId": "stale-call-1",
                                "state": "active",
                                "mode": "raw",
                            },
                        }
                    ),
                }
            await hold.wait()
            return {"type": "websocket.disconnect"}

        s1_sent: list[dict[str, Any]] = []

        async def _s1_send(msg: dict[str, Any]) -> None:
            s1_sent.append(msg)

        ws_scope = {
            "type": "websocket",
            "asgi": {"version": "3.0"},
            "path": f"/devices/{dev_id}/socket",
            "query_string": b"",
            "headers": [(b"x-api-key", api_key.encode("ascii"))],
        }
        s1_task = asyncio.create_task(gw(ws_scope, _s1_recv, _s1_send))
        await asyncio.wait_for(s1_in_event.wait(), timeout=2.0)

        # While S1 is paused inside control.event, connect replacement control socket S2!
        s2_accepted = asyncio.Event()
        s2_conn = False

        async def _s2_recv() -> dict[str, Any]:
            nonlocal s2_conn
            if not s2_conn:
                s2_conn = True
                return {"type": "websocket.connect"}
            await hold.wait()
            return {"type": "websocket.disconnect"}

        async def _s2_send(msg: dict[str, Any]) -> None:
            if msg.get("type") == "websocket.accept":
                s2_accepted.set()

        s2_task = asyncio.create_task(gw(ws_scope, _s2_recv, _s2_send))
        await asyncio.wait_for(s2_accepted.wait(), timeout=2.0)
        await asyncio.sleep(0.01)

        # Release S1 from control.event -> S1 closes (replaced) and MUST NOT write stale-call-1 into _active_calls!
        release_s1_event.set()
        await asyncio.wait_for(s1_task, timeout=2.0)
        assert dev_id not in gw._active_calls
        assert dev_id in gw._sockets

        hold.set()
        await asyncio.wait_for(s2_task, timeout=2.0)
    finally:
        gw.stop()


# ── Item 4: ScreenClient.set_clipboard cleans _clipboard_waiters on cancel ──


class _MockScreenSocket:
    def __init__(self) -> None:
        self.inbound: asyncio.Queue[bytes] = asyncio.Queue()

    async def send(self, message: bytes) -> None:
        del message
        return None

    async def recv(self) -> bytes:
        return await self.inbound.get()

    async def close(self, code: int = 1000, reason: str = "") -> None:
        del code, reason
        return None


async def test_screen_client_set_clipboard_cancellation_cleans_clipboard_waiters() -> None:
    sock = _MockScreenSocket()
    sc = ScreenClient(sock)
    try:
        t = asyncio.create_task(
            sc.set_clipboard("hello", sequence=7, timeout_ms=10_000)
        )
        while 7 not in sc._clipboard_waiters:
            await asyncio.sleep(0.005)

        t.cancel()
        with pytest.raises(asyncio.CancelledError):
            await t

        assert 7 not in sc._clipboard_waiters

        # Sequence 7 can immediately be reused and acknowledged cleanly!
        t2 = asyncio.create_task(
            sc.set_clipboard("world", sequence=7, timeout_ms=2_000)
        )
        while 7 not in sc._clipboard_waiters:
            await asyncio.sleep(0.005)
        # Device sends ACK_CLIPBOARD (type 1 + big-endian uint64 sequence=7)
        await sock.inbound.put(
            encode_screen_control_frame(b"\x01" + (7).to_bytes(8, "big"))
        )
        await asyncio.wait_for(t2, timeout=2.0)
        assert 7 not in sc._clipboard_waiters
    finally:
        await sc.close()


# ── Item 5: verify_command_delivery rejects unknown command types ────────────


def test_verify_command_delivery_rejects_unknown_command_types() -> None:
    key_hash = hash_api_key("sk_" + "z" * 32)
    dev_id = str(uuid.uuid4())

    bad_envelopes: list[dict[str, Any]] = [
        # scope_of("unknown.cmd") is None AND envelope omits "scope" (None == None trap!)
        {
            "version": 1,
            "id": str(uuid.uuid4()),
            "deviceId": dev_id,
            "type": "unknown.cmd",
            "params": {},
        },
        # scope_of("unknown.cmd") is None AND envelope sets "scope": None
        {
            "version": 1,
            "id": str(uuid.uuid4()),
            "deviceId": dev_id,
            "scope": None,
            "type": "unknown.cmd",
            "params": {},
        },
        # Prefix matches "ui." (scope_of == "ui") but type is not one of the 42 COMMAND_TYPES
        {
            "version": 1,
            "id": str(uuid.uuid4()),
            "deviceId": dev_id,
            "scope": "ui",
            "type": "ui.nonexistent_action",
            "params": {},
        },
    ]

    for env in bad_envelopes:
        payload = (
            base64.urlsafe_b64encode(compact_json_dumps(env).encode("utf-8"))
            .rstrip(b"=")
            .decode("ascii")
        )
        sig = hmac.new(
            key_hash.encode("utf-8"),
            payload.encode("ascii"),
            hashlib.sha256,
        ).hexdigest()
        with pytest.raises(ValueError, match="Invalid command envelope structure"):
            verify_command_delivery(
                {"kind": "command", "payload": payload, "signature": sig},
                key_hash,
            )
