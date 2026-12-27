from __future__ import annotations

import asyncio
import hashlib
import json
import os
from pathlib import Path
import socket
from typing import Any
import uuid

import httpx
import pytest
import uvicorn
import websockets

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    ControlPlane,
    FcmConfig,
    FcmErrorInfo,
    FcmSendResponse,
    FcmSingleResponse,
    GatewayConfig,
    HttpError,
    MAX_CONTROL_BUFFERED_BYTES,
    MemoryStateStore,
    MemoryStores,
    SenderConfig,
    SimpClient,
    create_command_transport,
    create_gateway,
    create_sender,
    hash_api_key,
    verify_command_delivery,
    wake_message,
)
from simp.adapters.postgres import open_postgres_adapter

DEFAULT_PG_URL = "postgresql://simp:simp@127.0.0.1:55439/simp_py_test"


async def _start_uvicorn(
    app: Any,
) -> tuple[str, uvicorn.Server, asyncio.Task[None], socket.socket]:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.listen(128)
    sock.setblocking(False)
    srv = uvicorn.Server(
        uvicorn.Config(
            app=app,
            host="127.0.0.1",
            port=port,
            log_level="critical",
            ws="websockets-sansio",
            ws_max_size=16 * 1024 * 1024,
        )
    )
    srv.install_signal_handlers = lambda: None  # type: ignore[method-assign]
    task = asyncio.create_task(srv.serve(sockets=[sock]))
    while not srv.started:
        await asyncio.sleep(0.01)
    return f"http://127.0.0.1:{port}", srv, task, sock


async def _stop_uvicorn(
    srv: uvicorn.Server, task: asyncio.Task[None], sock: socket.socket
) -> None:
    srv.should_exit = True
    try:
        await asyncio.wait_for(task, timeout=5.0)
    finally:
        sock.close()


# ──────────────────────────────────────────────────────────────────────────
# Defect 1: O(N) Bulk SMS Delivery, Priority Control Acks, Backpressure,
#           1-Arg on_queued Compat, & 2-Slot Singleflight FCM Wake Coalescing
# ──────────────────────────────────────────────────────────────────────────


async def test_200_recipient_send_sms_delivers_exact_200_commands_and_priority_heartbeat() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
    fcm_calls: list[list[dict[str, Any]]] = []

    async def _fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        fcm_calls.append(list(msgs))
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="ok") for _ in msgs
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="bulk-200-secret",
            fcm=FcmConfig(project_id="bulk-proj", transport=_fcm),
        )
    )
    base_url, srv, srv_task, sock = await _start_uvicorn(gw)
    ws_base = base_url.replace("http://", "ws://", 1)

    try:
        reg = await gw.control.register(
            {"fcmToken": "live-tok-200"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        key_hash = hash_api_key(dev_key)

        pending_scan_count = 0
        orig_pending = gw.control.pending

        async def _counted_pending(d_id: str) -> list[dict[str, str]]:
            nonlocal pending_scan_count
            pending_scan_count += 1
            return await orig_pending(d_id)

        gw.control.pending = _counted_pending  # type: ignore[method-assign]

        async with (
            AsyncSimpClient(base_url, server_secret="bulk-200-secret") as admin,
            websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers={"x-api-key": dev_key},
            ) as ws,
        ):
            await ws.send(
                json.dumps(
                    {
                        "kind": "hello",
                        "capabilities": list(ALL_SCOPES),
                        "health": {},
                    }
                )
            )
            hello_ready = json.loads(await asyncio.wait_for(ws.recv(), timeout=2.0))
            assert hello_ready["kind"] == "ready"
            # Initial `hello` performs 1 pending scan; reset counter before 200-recipient send_sms
            assert pending_scan_count == 1
            pending_scan_count = 0

            recipients = [f"+4850000{i:04d}" for i in range(200)]
            send_res = await admin.send_sms(dev_id, recipients, "Bulk 200 check")
            assert len(send_res["smsIds"]) == 200

            # Must use _deliver_batch with 0 control.pending() scans and 0 FCM wakes
            assert pending_scan_count == 0
            assert fcm_calls == []

            received_commands: list[dict[str, Any]] = []
            for _ in range(200):
                raw = await asyncio.wait_for(ws.recv(), timeout=3.0)
                frame = json.loads(raw)
                assert frame["kind"] == "command"
                env = verify_command_delivery(frame, key_hash)
                received_commands.append(env)

            # Confirm ZERO extra duplicate command frames (not 20,100!) are queued behind the 200
            with pytest.raises(asyncio.TimeoutError):
                await asyncio.wait_for(ws.recv(), timeout=0.1)

            assert len(received_commands) == 200
            delivered_sms_ids = [c["params"]["smsId"] for c in received_commands]
            assert delivered_sms_ids == send_res["smsIds"]

            # Complete all 200 commands so heartbeat doesn't redeliver them, then verify heartbeat -> ready
            for env in received_commands:
                await gw.control.complete(
                    dev_id,
                    {
                        "commandId": env["id"],
                        "status": "succeeded",
                        "result": {"ok": True},
                    },
                )

            await ws.send(json.dumps({"kind": "heartbeat", "health": {"ok": True}}))
            hb_ready = json.loads(await asyncio.wait_for(ws.recv(), timeout=1.0))
            assert hb_ready["kind"] == "ready"
    finally:
        gw.stop()
        await _stop_uvicorn(srv, srv_task, sock)


async def test_priority_control_acks_bypass_200_slow_queued_sms_commands_in_fifo_order() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()

    async def _fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="ok") for _ in msgs
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="prio-secret",
            fcm=FcmConfig(project_id="prio-proj", transport=_fcm),
        )
    )
    try:
        reg = await gw.control.register(
            {"fcmToken": "prio-tok"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        key_hash = hash_api_key(dev_key)

        in_q: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
        out_frames: list[dict[str, Any]] = []
        hello_ready_ev = asyncio.Event()
        third_cmd_sent_ev = asyncio.Event()
        all_acks_seen_ev = asyncio.Event()
        slow_mode = False
        cmd_frames_sent = 0
        seen_ack_kinds: list[str] = []

        await in_q.put({"type": "websocket.connect"})

        async def _receive() -> dict[str, Any]:
            return await in_q.get()

        async def _send(msg: dict[str, Any]) -> None:
            nonlocal cmd_frames_sent
            if msg.get("type") != "websocket.send":
                return
            if slow_mode:
                await asyncio.sleep(0.005)
            parsed = json.loads(msg["text"])
            out_frames.append(parsed)
            kind = parsed.get("kind")
            if kind == "ready" and not hello_ready_ev.is_set():
                hello_ready_ev.set()
                return
            if kind == "command":
                cmd_frames_sent += 1
                if cmd_frames_sent == 3:
                    third_cmd_sent_ev.set()
            elif kind in ("result.ack", "event.ack", "ready"):
                seen_ack_kinds.append(kind)
                if len(seen_ack_kinds) == 3:
                    all_acks_seen_ev.set()

        ws_scope = {
            "type": "websocket",
            "asgi": {"version": "3.0"},
            "path": f"/devices/{dev_id}/socket",
            "query_string": b"",
            "headers": [(b"x-api-key", dev_key.encode("ascii"))],
        }
        ws_task = asyncio.create_task(gw(ws_scope, _receive, _send))

        await in_q.put(
            {
                "type": "websocket.receive",
                "text": json.dumps(
                    {
                        "kind": "hello",
                        "capabilities": list(ALL_SCOPES),
                        "health": {},
                    }
                ),
            }
        )
        await asyncio.wait_for(hello_ready_ev.wait(), timeout=2.0)

        # Turn on slow outbound link (5ms/frame -> 200 frames would take ~1.0s to drain)
        slow_mode = True
        await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": [f"+4851100{i:04d}" for i in range(200)],
                "message": "Slow link priority test",
            }
        )

        # Wait until just 3 of the 200 command frames have been written
        await asyncio.wait_for(third_cmd_sent_ev.wait(), timeout=2.0)
        first_cmd_env = verify_command_delivery(out_frames[1], key_hash)
        ev_id = str(uuid.uuid4())

        # Enqueue result, event, and heartbeat while ~195 command frames are still buffered!
        await in_q.put(
            {
                "type": "websocket.receive",
                "text": json.dumps(
                    {
                        "kind": "result",
                        "commandId": first_cmd_env["id"],
                        "status": "succeeded",
                        "result": {"done": 1},
                    }
                ),
            }
        )
        await in_q.put(
            {
                "type": "websocket.receive",
                "text": json.dumps(
                    {
                        "kind": "event",
                        "id": ev_id,
                        "type": "signals.status",
                        "data": {
                            "collectedAt": 1000,
                            "reason": "initial",
                            "battery": {"level": 80},
                            "network": {"connected": True},
                            "sims": [],
                        },
                    }
                ),
            }
        )
        await in_q.put(
            {
                "type": "websocket.receive",
                "text": json.dumps({"kind": "heartbeat", "health": {}}),
            }
        )

        # All 3 priority frames MUST arrive promptly (< 150ms), well before 200 commands (~1000ms)!
        await asyncio.wait_for(all_acks_seen_ev.wait(), timeout=0.25)
        assert seen_ack_kinds == ["result.ack", "event.ack", "ready"]
        assert cmd_frames_sent < 30

        slow_mode = False
        await in_q.put({"type": "websocket.disconnect", "code": 1000})
        await asyncio.wait_for(ws_task, timeout=2.0)
    finally:
        gw.stop()


async def test_control_backpressure_bound_and_one_arg_on_queued_compat() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
    cp = ControlPlane(stores.devices, state)
    reg = await cp.register({"fcmToken": "compat-tok"}, list(ALL_SCOPES))
    dev_id = reg.device.id

    # 1. 1-arg `cp.on_queued` backward compatibility for both submit() and _CommandSmsTransport
    one_arg_calls: list[str] = []

    async def _legacy_one_arg(d_id: str) -> None:
        one_arg_calls.append(d_id)

    cp.on_queued = _legacy_one_arg
    await cp.submit(
        dev_id,
        {
            "type": "signals.status",
            "params": {},
            "idempotencyKey": "legacy-1arg-submit",
        },
    )
    assert one_arg_calls == [dev_id]

    transport = create_command_transport(cp)
    sender = create_sender(
        SenderConfig(
            stores=stores,
            server_secret="compat-sec",
            fcm=FcmConfig(project_id="p"),
            sms_transport=transport,
        )
    )
    await sender.send_sms(
        {
            "deviceId": dev_id,
            "recipients": ["+48500111222", "+48500111333", "+48500111444"],
            "message": "Batch via legacy 1-arg callback",
        }
    )
    # Coalesced into a single on_queued notification for the whole 3-recipient batch!
    assert one_arg_calls == [dev_id, dev_id]

    # 2. Control socket backpressure cap (`MAX_CONTROL_BUFFERED_BYTES == 4 MiB`)
    fcm_wakes: list[Any] = []

    async def _fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        fcm_wakes.append(msgs)
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[FcmSingleResponse(success=True) for _ in msgs],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="bp-sec",
            fcm=FcmConfig(project_id="bp", transport=_fcm),
        )
    )
    try:
        assert MAX_CONTROL_BUFFERED_BYTES == 4 * 1024 * 1024
        reg2 = await gw.control.register({"fcmToken": "bp-tok"}, ["signals"])
        d2 = reg2.device.id

        in_q: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
        block_send = asyncio.Event()
        ready_sent = asyncio.Event()
        await in_q.put({"type": "websocket.connect"})

        async def _recv() -> dict[str, Any]:
            return await in_q.get()

        async def _send(msg: dict[str, Any]) -> None:
            if msg.get("type") == "websocket.send":
                data = json.loads(msg["text"])
                if data.get("kind") == "ready":
                    ready_sent.set()
                    return
                await block_send.wait()

        ws_scope = {
            "type": "websocket",
            "asgi": {"version": "3.0"},
            "path": f"/devices/{d2}/socket",
            "query_string": b"",
            "headers": [(b"x-api-key", reg2.api_key.encode("ascii"))],
        }
        ws_t = asyncio.create_task(gw(ws_scope, _recv, _send))
        await in_q.put(
            {
                "type": "websocket.receive",
                "text": json.dumps(
                    {"kind": "hello", "capabilities": ["signals"], "health": {}}
                ),
            }
        )
        await asyncio.wait_for(ready_sent.wait(), timeout=2.0)

        sess = gw._sockets[d2]
        assert sess.peer is not None
        # Artificially saturate peer buffer to MAX_CONTROL_BUFFERED_BYTES - 10 bytes
        sess.peer._buffered = MAX_CONTROL_BUFFERED_BYTES - 10

        cmd = await gw.control.submit(
            d2,
            {
                "type": "signals.status",
                "params": {},
                "idempotencyKey": "bp-overflow-cmd",
            },
        )
        # Frame was rejected by backpressure guard, NOT pushed past 4 MiB, and NO FCM wake sent while live!
        assert sess.peer.buffered_amount() == MAX_CONTROL_BUFFERED_BYTES - 10
        assert fcm_wakes == []
        # Command remains durable in StateStore for next heartbeat/reconnect
        stored = await gw.control.command(d2, cmd["id"])
        assert stored["status"] == "pending"

        sess.peer._buffered = 0
        block_send.set()
        await in_q.put({"type": "websocket.disconnect", "code": 1000})
        await asyncio.wait_for(ws_t, timeout=2.0)
    finally:
        gw.stop()


async def test_100_recipient_offline_send_sms_and_concurrent_submits_coalesce_fcm_wakes() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
    fcm_invocations: list[list[dict[str, Any]]] = []

    async def _delayed_fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        await asyncio.sleep(0.03)  # 30ms simulated FCM HTTP latency
        fcm_invocations.append(list(msgs))
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-wake")
                for _ in msgs
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="wake-secret",
            fcm=FcmConfig(project_id="wake-proj", transport=_delayed_fcm),
        )
    )
    try:
        reg = await gw.control.register(
            {"fcmToken": "offline-fcm-token-100"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id

        # 1. 100-recipient `send_sms` while phone is offline -> EXACTLY 1 `fcm.send_each` wake call!
        res = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": [f"+4860000{i:04d}" for i in range(100)],
                "message": "Offline 100 recipients",
            }
        )
        assert len(res.sms_ids) == 100
        assert len(fcm_invocations) == 1
        assert fcm_invocations[0] == [wake_message("offline-fcm-token-100")]
        assert fcm_invocations[0][0]["data"] == {"simpWake": "1"}

        # 2. 40 concurrent `control.submit` calls while offline with 30ms FCM delay -> coalesced to <= 2 wakes!
        fcm_invocations.clear()
        await asyncio.gather(
            *(
                gw.control.submit(
                    dev_id,
                    {
                        "type": "signals.status",
                        "params": {},
                        "idempotencyKey": f"concurrent-offline-{i}",
                    },
                )
                for i in range(40)
            )
        )
        assert 1 <= len(fcm_invocations) <= 2
        for batch_call in fcm_invocations:
            assert batch_call == [wake_message("offline-fcm-token-100")]

        # 3. Phone connecting live WebSocket during active wake suppresses trailing FCM wake
        fcm_invocations.clear()
        wake_started = asyncio.Event()
        release_wake = asyncio.Event()

        async def _gated_fcm(
            msgs: list[dict[str, Any]], _dev_id: str | None = None
        ) -> FcmSendResponse:
            wake_started.set()
            await release_wake.wait()
            fcm_invocations.append(list(msgs))
            return FcmSendResponse(
                success_count=len(msgs),
                failure_count=0,
                responses=[FcmSingleResponse(success=True) for _ in msgs],
            )

        gw_live_race = create_gateway(
            GatewayConfig(
                stores=stores,
                state=state,
                server_secret="wake-secret-2",
                fcm=FcmConfig(project_id="wake-proj", transport=_gated_fcm),
            )
        )
        try:
            t1 = asyncio.create_task(
                gw_live_race.control.submit(
                    dev_id,
                    {
                        "type": "signals.status",
                        "params": {},
                        "idempotencyKey": "live-race-1",
                    },
                )
            )
            await asyncio.wait_for(wake_started.wait(), timeout=1.0)
            # Queue trailing wake while active wake is still in flight
            t2 = asyncio.create_task(
                gw_live_race.control.submit(
                    dev_id,
                    {
                        "type": "signals.status",
                        "params": {},
                        "idempotencyKey": "live-race-2",
                    },
                )
            )
            await asyncio.sleep(0.01)

            # Simulate phone attaching live control socket before active wake completes
            in_q: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
            ready_ev = asyncio.Event()
            await in_q.put({"type": "websocket.connect"})

            async def _recv() -> dict[str, Any]:
                return await in_q.get()

            async def _send(msg: dict[str, Any]) -> None:
                if msg.get("type") == "websocket.send":
                    if json.loads(msg["text"]).get("kind") == "ready":
                        ready_ev.set()

            ws_t = asyncio.create_task(
                gw_live_race(
                    {
                        "type": "websocket",
                        "asgi": {"version": "3.0"},
                        "path": f"/devices/{dev_id}/socket",
                        "query_string": b"",
                        "headers": [(b"x-api-key", reg.api_key.encode("ascii"))],
                    },
                    _recv,
                    _send,
                )
            )
            await in_q.put(
                {
                    "type": "websocket.receive",
                    "text": json.dumps(
                        {"kind": "hello", "capabilities": list(ALL_SCOPES), "health": {}}
                    ),
                }
            )
            await asyncio.wait_for(ready_ev.wait(), timeout=1.0)

            release_wake.set()
            await asyncio.gather(t1, t2)
            # Active wake completed (1 call), trailing wake saw live socket and skipped FCM!
            assert len(fcm_invocations) == 1

            await in_q.put({"type": "websocket.disconnect", "code": 1000})
            await asyncio.wait_for(ws_t, timeout=1.0)
        finally:
            gw_live_race.stop()
    finally:
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# Defect 2: Atomic Post-Dispatch SmsBatch Rollup Under Concurrent Status Race
# ──────────────────────────────────────────────────────────────────────────


async def test_postgres_concurrent_partial_transport_failure_and_update_sms_status_race() -> None:
    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, _state = await open_postgres_adapter(
        db_url, min_size=4, max_size=12
    )
    try:
        async with pool.connection() as conn:
            await conn.execute(
                """
                TRUNCATE TABLE
                    webhook_notifications,
                    webhook_subscriptions,
                    sms_media,
                    sms,
                    sms_batches,
                    devices,
                    simp_state
                CASCADE
                """
            )

        sender_ref: list[Any] = []
        race_tasks: list[asyncio.Task[Any]] = []
        race_mode = "all_failed"

        class _RacingPartialFailTransport:
            supports_mms = False

            async def send_each(
                self,
                messages: list[dict[str, Any]],
                device_id: str | None = None,
            ) -> FcmSendResponse:
                assert device_id is not None
                responses: list[FcmSingleResponse] = []
                half = len(messages) // 2
                for idx, msg in enumerate(messages):
                    sms_data = json.loads(msg["data"]["smsData"])
                    sms_id = sms_data["smsId"]
                    if idx < half:
                        responses.append(
                            FcmSingleResponse(
                                success=True, message_id=f"ok-{idx}"
                            )
                        )
                        # Fire concurrent update_sms_status tasks right as send_each returns,
                        # racing directly against _queue_messages's failed-item transitions!
                        target_status = (
                            "failed"
                            if race_mode == "all_failed" or idx % 2 == 1
                            else "delivered"
                        )
                        payload: dict[str, Any] = {
                            "deviceId": device_id,
                            "smsId": sms_id,
                            "status": target_status,
                        }
                        if target_status == "failed":
                            payload["failedAtInMillis"] = 1700000099000
                            payload["errorCode"] = "E_RADIO"
                            payload["errorMessage"] = "Radio failure"
                        else:
                            payload["deliveredAtInMillis"] = 1700000088000

                        async def _fire_update(
                            p: dict[str, Any] = payload, delay_idx: int = idx
                        ) -> None:
                            if delay_idx % 2 == 0:
                                await asyncio.sleep(0)
                            await sender_ref[0].update_sms_status(p)

                        race_tasks.append(asyncio.create_task(_fire_update()))
                    else:
                        responses.append(
                            FcmSingleResponse(
                                success=False,
                                error=FcmErrorInfo(
                                    code="E_TRANSPORT",
                                    message="Transport dispatch failed",
                                ),
                            )
                        )
                return FcmSendResponse(
                    success_count=half,
                    failure_count=len(messages) - half,
                    responses=responses,
                )

        sender = create_sender(
            SenderConfig(
                stores=stores,
                server_secret="pg-race-sec",
                fcm=FcmConfig(project_id="pg-race"),
                sms_transport=_RacingPartialFailTransport(),
            )
        )
        sender_ref.append(sender)

        reg = await sender.register_device({"fcmToken": "pg-race-tok"})
        dev_id = reg.device.id
        await sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/pg-race",
                "signingSecret": "whsec_pg_race_123",
                "events": ["message.delivered", "message.failed"],
            }
        )

        # 1. 25 rounds of 10-message partial transport fail (5) + concurrent status="failed" (5)
        race_mode = "all_failed"
        for round_idx in range(25):
            race_tasks.clear()
            sent = await sender.send_sms(
                {
                    "deviceId": dev_id,
                    "recipients": [
                        f"+48700{round_idx:02d}{i:04d}" for i in range(10)
                    ],
                    "message": f"PG race round {round_idx}",
                }
            )
            await asyncio.gather(*race_tasks)

            batch = await stores.sms.get_batch_by_id(sent.sms_batch_id)
            assert batch is not None, f"round {round_idx}: missing batch"
            assert batch.failure_count == 10, (
                f"round {round_idx}: expected failure_count=10, got {batch.failure_count}"
            )
            assert batch.success_count == 0
            assert batch.status == "failed", (
                f"round {round_idx}: expected status='failed', got {batch.status!r}"
            )
            assert batch.completed_at is not None

        # 2. 10 rounds of mixed concurrent delivered (3) + concurrent failed (2) + transport failed (5)
        race_mode = "mixed"
        for round_idx in range(10):
            race_tasks.clear()
            sent = await sender.send_sms(
                {
                    "deviceId": dev_id,
                    "recipients": [
                        f"+48711{round_idx:02d}{i:04d}" for i in range(10)
                    ],
                    "message": f"PG mixed round {round_idx}",
                }
            )
            await asyncio.gather(*race_tasks)

            batch = await stores.sms.get_batch_by_id(sent.sms_batch_id)
            assert batch is not None
            assert batch.success_count == 3
            assert batch.failure_count == 7
            assert batch.status == "completed"
            assert batch.completed_at is not None

        # 3. 100% transport failure records batch.error while preserving rolled-up status/failure_count
        class _TotalFailTransport:
            supports_mms = False

            async def send_each(
                self,
                messages: list[dict[str, Any]],
                device_id: str | None = None,
            ) -> FcmSendResponse:
                return FcmSendResponse(
                    success_count=0,
                    failure_count=len(messages),
                    responses=[
                        FcmSingleResponse(
                            success=False,
                            error=FcmErrorInfo(
                                code="E_ALL_DOWN",
                                message="FCM project quota exceeded",
                            ),
                        )
                        for _ in messages
                    ],
                )

        fail_sender = create_sender(
            SenderConfig(
                stores=stores,
                server_secret="pg-fail-sec",
                fcm=FcmConfig(project_id="pg-fail"),
                sms_transport=_TotalFailTransport(),
            )
        )
        reg_fail = await fail_sender.register_device({"fcmToken": "pg-fail-tok"})
        with pytest.raises(HttpError) as exc_info:
            await fail_sender.send_sms(
                {
                    "deviceId": reg_fail.device.id,
                    "recipients": ["+48799000111", "+48799000222", "+48799000333"],
                    "message": "Total fail check",
                }
            )
        assert exc_info.value.status == 400

        async with pool.connection() as conn:
            async with conn.cursor() as cur:
                await cur.execute(
                    "SELECT status, failure_count, error, completed_at FROM sms_batches WHERE device_id = %s",
                    (reg_fail.device.id,),
                )
                b_row = await cur.fetchone()
                assert b_row is not None
                assert b_row[0] == "failed"
                assert b_row[1] == 3
                assert b_row[2] == "FCM project quota exceeded"
                assert b_row[3] is not None
    finally:
        await pool.close()


# ──────────────────────────────────────────────────────────────────────────
# Defect 3: Forward ttl_ms Matching wait_ms in SimpClient & AsyncSimpClient
# ──────────────────────────────────────────────────────────────────────────


async def test_client_forwards_ttl_ms_matching_wait_ms_across_file_app_and_command_helpers(
    tmp_path: Path,
) -> None:
    stores = MemoryStores()
    state = MemoryStateStore()

    async def _fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[FcmSingleResponse(success=True) for _ in msgs],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="ttl-secret",
            fcm=FcmConfig(project_id="ttl-proj", transport=_fcm),
        )
    )

    submitted_bodies: list[dict[str, Any]] = []
    orig_submit = gw.control.submit

    async def _recording_submit(
        device_id: str,
        inp: Any,
        *,
        _skip_on_queued: bool = False,
    ) -> dict[str, Any]:
        submitted_bodies.append(dict(inp))
        return await orig_submit(
            device_id, inp, _skip_on_queued=_skip_on_queued
        )

    gw.control.submit = _recording_submit  # type: ignore[method-assign]

    base_url, srv, srv_task, sock = await _start_uvicorn(gw)
    ws_base = base_url.replace("http://", "ws://", 1)

    pull_payload = b"pulled-binary-payload-280s"
    pull_sha = hashlib.sha256(pull_payload).hexdigest()

    push_src = tmp_path / "push_input.bin"
    push_src.write_bytes(b"pushed-file-contents-280s")

    apk_src = tmp_path / "sample_app.apk"
    apk_src.write_bytes(b"PK\x03\x04fake-apk-payload")

    stop_phone = asyncio.Event()

    try:
        reg = await gw.control.register(
            {"fcmToken": "ttl-tok"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        key_hash = hash_api_key(dev_key)

        async def _phone_responder() -> None:
            async with (
                websockets.connect(
                    f"{ws_base}/devices/{dev_id}/socket",
                    additional_headers={"x-api-key": dev_key},
                ) as ws,
                httpx.AsyncClient() as phone_http,
            ):
                await ws.send(
                    json.dumps(
                        {
                            "kind": "hello",
                            "capabilities": list(ALL_SCOPES),
                            "health": {},
                        }
                    )
                )
                while not stop_phone.is_set():
                    try:
                        raw = await asyncio.wait_for(ws.recv(), timeout=0.05)
                    except asyncio.TimeoutError:
                        continue
                    except websockets.exceptions.ConnectionClosed:
                        break
                    frame = json.loads(raw)
                    if frame.get("kind") != "command":
                        continue
                    env = verify_command_delivery(frame, key_hash)
                    ctype = env["type"]
                    cid = env["id"]
                    params = env["params"]

                    if ctype == "data.files.pull":
                        sid = params["streamId"]
                        put_res = await phone_http.put(
                            f"{base_url}/devices/{dev_id}/streams/{sid}",
                            headers={
                                "x-api-key": dev_key,
                                "Content-Type": "application/octet-stream",
                                "Content-Length": str(len(pull_payload)),
                            },
                            content=pull_payload,
                        )
                        assert put_res.status_code == 200
                        await ws.send(
                            json.dumps(
                                {
                                    "kind": "result",
                                    "commandId": cid,
                                    "status": "succeeded",
                                    "result": {
                                        "size": len(pull_payload),
                                        "sha256": pull_sha,
                                    },
                                }
                            )
                        )
                    elif ctype in ("data.files.push", "data.apps.install"):
                        sid = params["streamId"]
                        async with phone_http.stream(
                            "GET",
                            f"{base_url}/devices/{dev_id}/streams/{sid}",
                            headers={"x-api-key": dev_key},
                        ) as gs:
                            buf = await gs.aread()
                        await ws.send(
                            json.dumps(
                                {
                                    "kind": "result",
                                    "commandId": cid,
                                    "status": "succeeded",
                                    "result": {"receivedBytes": len(buf)},
                                }
                            )
                        )
                    elif ctype == "ui.screenshot":
                        import base64

                        await ws.send(
                            json.dumps(
                                {
                                    "kind": "result",
                                    "commandId": cid,
                                    "status": "succeeded",
                                    "result": {
                                        "format": "webp",
                                        "width": 100,
                                        "height": 100,
                                        "data": base64.b64encode(b"RIFFwebp").decode(
                                            "ascii"
                                        ),
                                    },
                                }
                            )
                        )
                    else:
                        await ws.send(
                            json.dumps(
                                {
                                    "kind": "result",
                                    "commandId": cid,
                                    "status": "succeeded",
                                    "result": {"ok": True},
                                }
                            )
                        )

        phone_task = asyncio.create_task(_phone_responder())
        await asyncio.sleep(0.05)

        def _run_sync_client_checks() -> tuple[dict[str, Any], dict[str, Any], dict[str, Any]]:
            with SimpClient(base_url, server_secret="ttl-secret") as sync_c:
                r_pull = sync_c.pull_file(
                    dev_id,
                    "/sdcard/large.bin",
                    tmp_path / "pulled_280.bin",
                    wait_ms=280_000,
                )
                r_push = sync_c.push_file(
                    dev_id,
                    push_src,
                    "/sdcard/pushed_280.bin",
                    wait_ms=280_000,
                )
                r_inst = sync_c.install_apk(
                    dev_id,
                    apk_src,
                    wait_ms=280_000,
                )
                return r_pull, r_push, r_inst

        try:
            r_pull, r_push, r_inst = await asyncio.to_thread(
                _run_sync_client_checks
            )
            assert r_pull["status"] == "succeeded"
            assert r_push["status"] == "succeeded"
            assert r_inst["status"] == "succeeded"
            assert len(submitted_bodies) == 3
            assert [b["type"] for b in submitted_bodies] == [
                "data.files.pull",
                "data.files.push",
                "data.apps.install",
            ]
            assert all(b.get("ttlMs") == 295_000 for b in submitted_bodies)

            # Verify persisted command envelope TTL in ControlPlane is 295_000 ms (not 120_000 ms)
            for res_item in (r_pull, r_push, r_inst):
                cmd_rec = await gw.control.command(dev_id, res_item["commandId"])
                assert cmd_rec["expiresAt"] - cmd_rec["createdAt"] == 295_000

            # Also verify AsyncSimpClient canonical names (`files_pull`, `files_push`, `apps_install`),
            # `ui_wait`, `ui_screenshot`, 300_000 cap, and <= 105_000 omission!
            submitted_bodies.clear()
            async with AsyncSimpClient(
                base_url, server_secret="ttl-secret"
            ) as async_c:
                await async_c.files_pull(
                    dev_id,
                    "/sdcard/large2.bin",
                    tmp_path / "pulled_async_280.bin",
                    wait_ms=280_000,
                )
                await async_c.files_push(
                    dev_id,
                    push_src,
                    "/sdcard/pushed_async_280.bin",
                    wait_ms=280_000,
                )
                await async_c.apps_install(
                    dev_id,
                    apk_src,
                    wait_ms=280_000,
                )
                await async_c.ui_wait(
                    dev_id,
                    state="idle",
                    timeoutMs=5000,
                    wait_ms=280_000,
                )
                await async_c.ui_screenshot(
                    dev_id,
                    out_path=tmp_path / "shot_280.webp",
                    wait_ms=280_000,
                )
                # wait_ms=350_000 caps ttlMs at 300_000 (max non-SMS command TTL)
                await async_c.files_list(dev_id, "/sdcard", wait_ms=350_000)
                # wait_ms <= 105_000 omits ttlMs (server applies default 120_000)
                await async_c.files_list(dev_id, "/sdcard", wait_ms=105_000)

            assert [b.get("ttlMs") for b in submitted_bodies] == [
                295_000,
                295_000,
                295_000,
                295_000,
                295_000,
                300_000,
                None,
            ]
        finally:
            stop_phone.set()
            await phone_task
    finally:
        gw.stop()
        await _stop_uvicorn(srv, srv_task, sock)
