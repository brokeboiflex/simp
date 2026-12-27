from __future__ import annotations

import asyncio
import base64
from collections.abc import AsyncIterator
import json
import os
import socket
import time
from typing import Any
import uuid

import pytest
import uvicorn
import websockets

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    GatewayConfig,
    create_gateway,
    hash_api_key,
    start_webhook_delivery,
    verify_command_delivery,
    verify_webhook_signature,
)
from simp.abstractions import (
    ListNotificationsOptions,
    NewWebhookNotification,
    NewWebhookSubscription,
)
from simp.adapters.postgres import (
    PostgresStateStore,
    PostgresStores,
    open_postgres_adapter,
)
from simp.domain import utc_now

DEFAULT_PG_URL = "postgresql://simp:simp@127.0.0.1:55439/simp_py_test"


async def _start_uvicorn(
    app: Any,
) -> tuple[str, uvicorn.Server, asyncio.Task[None], socket.socket]:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.listen(256)
    sock.setblocking(False)
    srv = uvicorn.Server(
        uvicorn.Config(
            app=app,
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
    return f"http://127.0.0.1:{port}", srv, task, sock


async def _stop_uvicorn(
    srv: uvicorn.Server, task: asyncio.Task[None], sock: socket.socket
) -> None:
    srv.should_exit = True
    try:
        await asyncio.wait_for(task, timeout=5.0)
    finally:
        sock.close()


@pytest.fixture
async def pg_env() -> AsyncIterator[
    tuple[Any, PostgresStores, PostgresStateStore]
]:
    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, state = await open_postgres_adapter(
        db_url, min_size=2, max_size=12
    )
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
    try:
        yield pool, stores, state
    finally:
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
        await pool.close()


# ──────────────────────────────────────────────────────────────────────────
# Fix 1: Gate WebSocket Command Push Until `hello` -> `ready` Completes
# ──────────────────────────────────────────────────────────────────────────


async def test_postgres_ws_connect_before_hello_pushes_zero_frames_until_ready(
    pg_env: tuple[Any, PostgresStores, PostgresStateStore],
) -> None:
    _pool, stores, state = pg_env
    fcm_wakes: list[list[dict[str, Any]]] = []

    async def _track_fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        fcm_wakes.append(list(msgs))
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
            server_secret="ws-ready-gate-secret",
            fcm=FcmConfig(project_id="ws-ready-proj", transport=_track_fcm),
        )
    )
    base_url, srv, srv_task, sock = await _start_uvicorn(gw)
    ws_base = base_url.replace("http://", "ws://", 1)
    try:
        reg = await gw.control.register(
            {"fcmToken": "ws-ready-fcm-tok"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        key_hash = hash_api_key(dev_key)

        async with AsyncSimpClient(
            base_url, server_secret="ws-ready-gate-secret"
        ) as admin:
            # 1. Connect control WebSocket, but do NOT send `hello` yet
            async with websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers={"x-api-key": dev_key},
            ) as ws1:
                await asyncio.sleep(0.03)
                assert dev_id in gw._sockets
                assert gw._sockets[dev_id].ready is False

                # Queue SMS while socket is open pre-hello -> 0 frames pushed on WS, FCM wake fires
                sent_1 = await admin.send_sms(
                    dev_id,
                    ["+48500300001"],
                    "Pre-hello SMS must wait for ready",
                )
                sms_1_id = sent_1["smsIds"][0]
                assert len(fcm_wakes) == 1

                with pytest.raises(asyncio.TimeoutError):
                    await asyncio.wait_for(ws1.recv(), timeout=0.15)

                # Send `hello` -> `ready` MUST arrive strictly before `command`
                await ws1.send(
                    json.dumps(
                        {
                            "kind": "hello",
                            "capabilities": list(ALL_SCOPES),
                            "health": {"battery": 91},
                        }
                    )
                )
                first_frame = json.loads(
                    await asyncio.wait_for(ws1.recv(), timeout=2.0)
                )
                assert first_frame["kind"] == "ready"
                assert "sms" in first_frame["grants"]

                second_frame = json.loads(
                    await asyncio.wait_for(ws1.recv(), timeout=2.0)
                )
                assert second_frame["kind"] == "command"
                env_1 = verify_command_delivery(second_frame, key_hash)
                assert env_1["type"] == "sms.send"
                assert env_1["params"]["smsId"] == sms_1_id

                # Complete command 1 so queue is clean for reconnect check
                await ws1.send(
                    json.dumps(
                        {
                            "kind": "result",
                            "commandId": env_1["id"],
                            "status": "succeeded",
                            "result": {"dispatched": True},
                        }
                    )
                )
                ack_1 = json.loads(
                    await asyncio.wait_for(ws1.recv(), timeout=2.0)
                )
                assert ack_1 == {
                    "kind": "result.ack",
                    "commandId": env_1["id"],
                }

                # Post-ready `send_sms` pushes directly over WS with 0 new FCM wakes
                wakes_before_live = len(fcm_wakes)
                sent_live = await admin.send_sms(
                    dev_id,
                    ["+48500300002"],
                    "Post-ready immediate push",
                )
                live_frame = json.loads(
                    await asyncio.wait_for(ws1.recv(), timeout=2.0)
                )
                assert live_frame["kind"] == "command"
                env_live = verify_command_delivery(live_frame, key_hash)
                assert env_live["params"]["smsId"] == sent_live["smsIds"][0]
                assert len(fcm_wakes) == wakes_before_live

                await ws1.send(
                    json.dumps(
                        {
                            "kind": "result",
                            "commandId": env_live["id"],
                            "status": "succeeded",
                        }
                    )
                )
                await asyncio.wait_for(ws1.recv(), timeout=2.0)

                # 2. Reconnect replacement socket `ws2`: reset ready=False until new `hello`/`heartbeat`
                async with websockets.connect(
                    f"{ws_base}/devices/{dev_id}/socket",
                    additional_headers={"x-api-key": dev_key},
                ) as ws2:
                    with pytest.raises(websockets.exceptions.ConnectionClosed):
                        await asyncio.wait_for(ws1.recv(), timeout=2.0)
                    assert gw._sockets[dev_id].ready is False

                    sent_reconn = await admin.send_sms(
                        dev_id,
                        ["+48500300003"],
                        "Reconnect pre-hello gated",
                    )
                    with pytest.raises(asyncio.TimeoutError):
                        await asyncio.wait_for(ws2.recv(), timeout=0.15)

                    await ws2.send(
                        json.dumps({"kind": "heartbeat", "health": {}})
                    )
                    r2_first = json.loads(
                        await asyncio.wait_for(ws2.recv(), timeout=2.0)
                    )
                    r2_second = json.loads(
                        await asyncio.wait_for(ws2.recv(), timeout=2.0)
                    )
                    assert r2_first["kind"] == "ready"
                    assert r2_second["kind"] == "command"
                    env_reconn = verify_command_delivery(r2_second, key_hash)
                    assert (
                        env_reconn["params"]["smsId"]
                        == sent_reconn["smsIds"][0]
                    )
    finally:
        gw.stop()
        await _stop_uvicorn(srv, srv_task, sock)


# ──────────────────────────────────────────────────────────────────────────
# Fix 2A: `sms.send` / `mms.send` with `status="failed"` Reconciles Immediately
# ──────────────────────────────────────────────────────────────────────────


async def test_postgres_sms_and_mms_failed_result_reconciles_immediately_and_preserves_sent(
    pg_env: tuple[Any, PostgresStores, PostgresStateStore],
) -> None:
    pool, stores, state = pg_env
    sms_events: list[tuple[str, str, str | None]] = []

    async def _ok_fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="ok") for _ in msgs
            ],
        )

    def _on_sms_event(event: str, row: Any) -> None:
        sms_events.append((event, row.id, row.error_code))

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="cmd-failed-secret",
            fcm=FcmConfig(project_id="cmd-failed-proj", transport=_ok_fcm),
            on_event=_on_sms_event,
        )
    )
    base_url, srv, srv_task, sock = await _start_uvicorn(gw)
    ws_base = base_url.replace("http://", "ws://", 1)
    try:
        reg = await gw.control.register(
            {"fcmToken": "cmd-failed-tok"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        key_hash = hash_api_key(dev_key)

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/cmd-failed",
                "signingSecret": "whsec_cmd_failed_123",
                "events": ["message.failed", "message.sent", "message.delivered"],
            }
        )

        async with (
            AsyncSimpClient(base_url, server_secret="cmd-failed-secret") as admin,
            AsyncSimpClient(base_url, api_key=dev_key) as phone,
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
            ready = json.loads(await asyncio.wait_for(ws.recv(), timeout=2.0))
            assert ready["kind"] == "ready"

            # 1. WebSocket `{kind: "result", status: "failed"}` on `sms.send`
            sms_sent = await admin.send_sms(
                dev_id, ["+48500400001"], "WS command failure"
            )
            sms_batch_1 = sms_sent["smsBatchId"]
            sms_id_1 = sms_sent["smsIds"][0]
            cmd_frame_1 = json.loads(
                await asyncio.wait_for(ws.recv(), timeout=2.0)
            )
            env_1 = verify_command_delivery(cmd_frame_1, key_hash)

            await ws.send(
                json.dumps(
                    {
                        "kind": "result",
                        "commandId": env_1["id"],
                        "status": "failed",
                        "error": "  Radio unavailable  ",
                    }
                )
            )
            ack_1 = json.loads(await asyncio.wait_for(ws.recv(), timeout=2.0))
            assert ack_1 == {"kind": "result.ack", "commandId": env_1["id"]}

            sms_wire_1 = await admin.get_sms(dev_id, sms_id_1)
            assert sms_wire_1["status"] == "failed"
            assert sms_wire_1["errorCode"] == "COMMAND_FAILED"
            assert sms_wire_1["errorMessage"] == "Radio unavailable"
            assert sms_wire_1["failedAt"] is not None

            batch_wire_1 = await admin.get_sms_batch(dev_id, sms_batch_1)
            assert batch_wire_1["batch"]["status"] == "failed"
            assert batch_wire_1["batch"]["failureCount"] == 1
            assert batch_wire_1["batch"]["completedAt"] is not None

            cmd_wire_1 = await admin.get_command(dev_id, env_1["id"])
            assert cmd_wire_1["status"] == "failed"
            assert "smsExpiredReconciled" not in cmd_wire_1

            # Duplicate replay of failed WS result is idempotent and enqueues no 2nd webhook
            await ws.send(
                json.dumps(
                    {
                        "kind": "result",
                        "commandId": env_1["id"],
                        "status": "failed",
                        "error": "  Radio unavailable  ",
                    }
                )
            )
            await asyncio.wait_for(ws.recv(), timeout=2.0)

            # 2. HTTP `POST /devices/{id}/results` with omitted error on `mms.send`
            mms_sent = await admin.send_sms(
                dev_id,
                ["+48500400002"],
                "HTTP MMS command failure",
                subject="Fail MMS",
                attachments=[
                    {
                        "contentType": "image/jpeg",
                        "name": "dot.jpg",
                        "data": base64.b64encode(b"\xff\xd8\xff\xd9").decode(
                            "ascii"
                        ),
                    }
                ],
            )
            mms_batch_id = mms_sent["smsBatchId"]
            mms_id = mms_sent["smsIds"][0]
            cmd_frame_2 = json.loads(
                await asyncio.wait_for(ws.recv(), timeout=2.0)
            )
            env_2 = verify_command_delivery(cmd_frame_2, key_hash)
            assert env_2["type"] == "mms.send"

            http_res_2 = await phone.request(
                "POST",
                f"/devices/{dev_id}/results",
                body={"commandId": env_2["id"], "status": "failed"},
            )
            assert http_res_2["status"] == "failed"

            mms_wire = await admin.get_sms(dev_id, mms_id)
            assert mms_wire["status"] == "failed"
            assert mms_wire["errorCode"] == "COMMAND_FAILED"
            assert (
                mms_wire["errorMessage"] == "Device failed to execute SMS command"
            )
            mms_batch_wire = await admin.get_sms_batch(dev_id, mms_batch_id)
            assert mms_batch_wire["batch"]["status"] == "failed"
            assert mms_batch_wire["batch"]["failureCount"] == 1

            # 3. Direct `gateway.control.complete(...)` on 2-recipient batch where
            #    recipient A is ALREADY `sent` and recipient B is still `pending`!
            mixed_sent = await admin.send_sms(
                dev_id,
                ["+48500400003", "+48500400004"],
                "Mixed sent vs failed command result",
            )
            mixed_batch_id = mixed_sent["smsBatchId"]
            sms_already_sent_id, sms_pending_fail_id = mixed_sent["smsIds"]

            env_3a = verify_command_delivery(
                json.loads(await asyncio.wait_for(ws.recv(), timeout=2.0)),
                key_hash,
            )
            env_3b = verify_command_delivery(
                json.loads(await asyncio.wait_for(ws.recv(), timeout=2.0)),
                key_hash,
            )
            cmd_by_sms = {
                env_3a["params"]["smsId"]: env_3a["id"],
                env_3b["params"]["smsId"]: env_3b["id"],
            }

            # Carrier `sent` arrives BEFORE command `failed` for `sms_already_sent_id`
            await phone.update_sms_status(
                dev_id,
                sms_already_sent_id,
                "sent",
                sms_batch_id=mixed_batch_id,
                sent_at_in_millis=int(time.time() * 1000),
            )

            await gw.control.complete(
                dev_id,
                {
                    "commandId": cmd_by_sms[sms_already_sent_id],
                    "status": "failed",
                    "error": "Late spurious failure after sent",
                },
            )
            await gw.control.complete(
                dev_id,
                {
                    "commandId": cmd_by_sms[sms_pending_fail_id],
                    "status": "failed",
                    "error": "SIM slot 2 inactive",
                },
            )

            preserved_wire = await admin.get_sms(dev_id, sms_already_sent_id)
            assert preserved_wire["status"] == "sent"
            assert preserved_wire["errorCode"] is None
            assert preserved_wire["failedAt"] is None

            failed_wire = await admin.get_sms(dev_id, sms_pending_fail_id)
            assert failed_wire["status"] == "failed"
            assert failed_wire["errorCode"] == "COMMAND_FAILED"
            assert failed_wire["errorMessage"] == "SIM slot 2 inactive"

            # Deliver `sms_already_sent_id` -> mixed batch completes cleanly (1 success, 1 failure)
            await phone.update_sms_status(
                dev_id,
                sms_already_sent_id,
                "delivered",
                sms_batch_id=mixed_batch_id,
                delivered_at_in_millis=int(time.time() * 1000),
            )
            mixed_batch_wire = await admin.get_sms_batch(dev_id, mixed_batch_id)
            assert mixed_batch_wire["batch"]["status"] == "completed"
            assert mixed_batch_wire["batch"]["successCount"] == 1
            assert mixed_batch_wire["batch"]["failureCount"] == 1

            # Verify PostgreSQL `simp_state` preserved `status == "failed"` on all 4 command records
            async with pool.connection() as conn:
                st_cur = await conn.execute(
                    "SELECT data FROM simp_state WHERE id = %s",
                    (f"device:{dev_id}",),
                )
                st_row = await st_cur.fetchone()
                assert st_row is not None
                cmds_in_pg = st_row[0]["commands"]
                assert len(cmds_in_pg) == 4
                for c in cmds_in_pg:
                    assert c["status"] == "failed"
                    assert c["smsExpiredReconciled"] is True

            # Exactly 3 `message.failed` webhooks queued (NEVER for `sms_already_sent_id`)
            failed_notifs = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert failed_notifs.meta.total == 3
            assert {n.sms_id for n in failed_notifs.data} == {
                sms_id_1,
                mms_id,
                sms_pending_fail_id,
            }
            failed_hook_ids = [
                sid for ev, sid, code in sms_events if ev == "message.failed" and code == "COMMAND_FAILED"
            ]
            assert set(failed_hook_ids) == {
                sms_id_1,
                mms_id,
                sms_pending_fail_id,
            }
            assert len(failed_hook_ids) == 3
    finally:
        gw.stop()
        await _stop_uvicorn(srv, srv_task, sock)


# ──────────────────────────────────────────────────────────────────────────
# Fix 2B: `sms.send` with `status="indeterminate"` Waits Until `expiresAt`
# ──────────────────────────────────────────────────────────────────────────


async def test_postgres_sms_indeterminate_accepts_delivered_before_expiry_and_fails_at_expiry(
    pg_env: tuple[Any, PostgresStores, PostgresStateStore],
) -> None:
    pool, stores, state = pg_env

    async def _ok_fcm(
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
            server_secret="cmd-indet-secret",
            fcm=FcmConfig(project_id="cmd-indet-proj", transport=_ok_fcm),
        )
    )
    now_box = [1_710_000_000_000]
    gw.control._now = lambda: now_box[0]

    base_url, srv, srv_task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "cmd-indet-tok"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        key_hash = hash_api_key(dev_key)

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/cmd-indet",
                "signingSecret": "whsec_cmd_indet_123",
                "events": ["message.failed", "message.delivered"],
            }
        )

        async with (
            AsyncSimpClient(base_url, server_secret="cmd-indet-secret") as admin,
            AsyncSimpClient(base_url, api_key=dev_key) as phone,
        ):
            # 0. Submit an indeterminate SMS BEFORE 115 unrelated completed commands to prove
            #    `_needs_expired_sms_reconcile` pins it past the 100-command ring until reconciled!
            sent_pinned = await admin.send_sms(
                dev_id,
                ["+48500500000"],
                "Pinned across >100 completed command churn",
            )
            sms_pinned_id = sent_pinned["smsIds"][0]
            pinned_deliveries = await phone.pending_commands(dev_id)
            assert len(pinned_deliveries) == 1
            pinned_cmd_id = verify_command_delivery(
                pinned_deliveries[0], key_hash
            )["id"]
            now_box[0] += 1_000
            await phone.request(
                "POST",
                f"/devices/{dev_id}/results",
                body={
                    "commandId": pinned_cmd_id,
                    "status": "indeterminate",
                },
            )

            for idx in range(115):
                other = await gw.control.submit(
                    dev_id,
                    {
                        "type": "signals.status",
                        "params": {},
                        "idempotencyKey": f"ring-churn-{idx}",
                    },
                )
                await gw.control.complete(
                    dev_id,
                    {
                        "commandId": other["id"],
                        "status": "succeeded",
                        "result": {"seq": idx},
                    },
                )

            # `pinned_cmd_id` is still retained in the ring while unreconciled despite 115 newer commands!
            pinned_wire_before = await admin.get_command(dev_id, pinned_cmd_id)
            assert pinned_wire_before["status"] == "indeterminate"

            # 1. Now send the 3 primary SMS commands (within the latest 100 completed commands)
            sent_batch = await admin.send_sms(
                dev_id,
                ["+48500500001", "+48500500002"],
                "Crash recovery indeterminate batch",
            )
            batch_id = sent_batch["smsBatchId"]
            sms_delivered_id, sms_unreported_id = sent_batch["smsIds"]

            sent_custom = await admin.send_sms(
                dev_id,
                ["+48500500003"],
                "Crash recovery with custom error",
            )
            custom_batch_id = sent_custom["smsBatchId"]
            sms_custom_id = sent_custom["smsIds"][0]

            deliveries = await phone.pending_commands(dev_id)
            assert len(deliveries) == 3
            cmd_by_sms: dict[str, str] = {}
            for d in deliveries:
                env = verify_command_delivery(d, key_hash)
                cmd_by_sms[env["params"]["smsId"]] = env["id"]

            # Complete all 3 `sms.send` commands as `indeterminate` (phone crash recovery)
            now_box[0] += 5_000
            await phone.request(
                "POST",
                f"/devices/{dev_id}/results",
                body={
                    "commandId": cmd_by_sms[sms_delivered_id],
                    "status": "indeterminate",
                },
            )
            await phone.request(
                "POST",
                f"/devices/{dev_id}/results",
                body={
                    "commandId": cmd_by_sms[sms_unreported_id],
                    "status": "indeterminate",
                },
            )
            await phone.request(
                "POST",
                f"/devices/{dev_id}/results",
                body={
                    "commandId": cmd_by_sms[sms_custom_id],
                    "status": "indeterminate",
                    "error": "  Process died after journal claim  ",
                },
            )

            # Before `expiresAt`: all 4 SMS rows remain `pending` and 0 `message.failed` webhooks exist
            for sid in (
                sms_pinned_id,
                sms_delivered_id,
                sms_unreported_id,
                sms_custom_id,
            ):
                s_before = await admin.get_sms(dev_id, sid)
                assert s_before["status"] == "pending"
                assert s_before["errorCode"] is None

            failed_before = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert failed_before.meta.total == 0

            # Carrier `delivered` callback arrives before `expiresAt` for `sms_delivered_id` -> accepted!
            await phone.update_sms_status(
                dev_id,
                sms_delivered_id,
                "delivered",
                sms_batch_id=batch_id,
                delivered_at_in_millis=now_box[0],
            )
            s_deliv_mid = await admin.get_sms(dev_id, sms_delivered_id)
            assert s_deliv_mid["status"] == "delivered"

            # Advance clock past the original 24h SMS `expiresAt`
            now_box[0] += 86_400_000

            batch_after = await admin.get_sms_batch(dev_id, batch_id)
            assert batch_after["batch"]["status"] == "completed"
            assert batch_after["batch"]["successCount"] == 1
            assert batch_after["batch"]["failureCount"] == 1
            assert batch_after["batch"]["completedAt"] is not None
            by_id = {m["id"]: m for m in batch_after["messages"]}
            assert by_id[sms_delivered_id]["status"] == "delivered"
            assert by_id[sms_delivered_id]["errorCode"] is None
            assert by_id[sms_unreported_id]["status"] == "failed"
            assert by_id[sms_unreported_id]["errorCode"] == "COMMAND_INDETERMINATE"
            assert (
                by_id[sms_unreported_id]["errorMessage"]
                == "SMS command outcome was indeterminate and no status was reported before expiry"
            )

            # Pinned pre-churn indeterminate command ALSO reconciled to COMMAND_INDETERMINATE!
            pinned_after = await admin.get_sms(dev_id, sms_pinned_id)
            assert pinned_after["status"] == "failed"
            assert pinned_after["errorCode"] == "COMMAND_INDETERMINATE"

            custom_after = await admin.get_sms(dev_id, sms_custom_id)
            assert custom_after["status"] == "failed"
            assert custom_after["errorCode"] == "COMMAND_INDETERMINATE"
            assert (
                custom_after["errorMessage"]
                == "Process died after journal claim"
            )
            custom_batch_after = await admin.get_sms_batch(
                dev_id, custom_batch_id
            )
            assert custom_batch_after["batch"]["status"] == "failed"
            assert custom_batch_after["batch"]["failureCount"] == 1

            # CommandRecord.status MUST remain `"indeterminate"` (never overwritten with `"expired"`)!
            for sid in (sms_delivered_id, sms_unreported_id, sms_custom_id):
                cid = cmd_by_sms[sid]
                cmd_wire = await admin.get_command(dev_id, cid)
                assert cmd_wire["status"] == "indeterminate"
                assert "smsExpiredReconciled" not in cmd_wire

            async with pool.connection() as conn:
                st_cur = await conn.execute(
                    "SELECT data FROM simp_state WHERE id = %s",
                    (f"device:{dev_id}",),
                )
                st_row = await st_cur.fetchone()
                assert st_row is not None
                cmds_list = st_row[0].get("commands", [])
                # Once reconciled, ring trims back down to 100 completed commands (no memory leak!)
                assert len(cmds_list) == 100
                by_cmd_id = {c["id"]: c for c in cmds_list}
                for sid in (sms_delivered_id, sms_unreported_id, sms_custom_id):
                    raw_cmd = by_cmd_id[cmd_by_sms[sid]]
                    assert raw_cmd["status"] == "indeterminate"
                    assert raw_cmd["smsExpiredReconciled"] is True

            failed_after = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert failed_after.meta.total == 3
            assert {n.sms_id for n in failed_after.data} == {
                sms_pinned_id,
                sms_unreported_id,
                sms_custom_id,
            }
    finally:
        gw.stop()
        await _stop_uvicorn(srv, srv_task, sock)


# ──────────────────────────────────────────────────────────────────────────
# Fix 3: Multi-Hanging-Subscriber Webhook Concurrency Headroom (`webhooks.py`)
# ──────────────────────────────────────────────────────────────────────────


async def test_postgres_two_simultaneously_hanging_webhook_subscribers_do_not_stall_40_healthy_rows(
    pg_env: tuple[Any, PostgresStores, PostgresStateStore],
) -> None:
    _pool, stores, _state = pg_env

    release_hang = asyncio.Event()
    hang1_active = 0
    hang2_active = 0
    hang1_peak = 0
    hang2_peak = 0
    both_hanging_saturated = asyncio.Event()

    healthy_received_ids: set[str] = set()
    healthy_all_40_done = asyncio.Event()

    sec_h1 = "whsec_multi_hang_1"
    sec_h2 = "whsec_multi_hang_2"
    sec_ok = "whsec_multi_healthy_3"

    async def _receiver_asgi(
        scope: dict[str, Any], receive: Any, send: Any
    ) -> None:
        nonlocal hang1_active, hang2_active, hang1_peak, hang2_peak
        if scope["type"] != "http":
            return
        chunks: list[bytes] = []
        while True:
            msg = await receive()
            if msg["type"] == "http.disconnect":
                return
            if msg["type"] == "http.request":
                if msg.get("body"):
                    chunks.append(msg["body"])
                if not msg.get("more_body", False):
                    break
        raw_body = b"".join(chunks)
        headers = {
            k.decode("latin-1").lower(): v.decode("latin-1")
            for k, v in (scope.get("headers") or [])
        }
        sig = headers.get("x-anytech-signature")
        path = scope.get("path", "")

        if path == "/hang-1":
            assert verify_webhook_signature(sec_h1, raw_body, sig)
            hang1_active += 1
            hang1_peak = max(hang1_peak, hang1_active)
            if hang1_active >= 4 and hang2_active >= 4:
                both_hanging_saturated.set()
            try:
                try:
                    await asyncio.wait_for(release_hang.wait(), timeout=10.0)
                except asyncio.TimeoutError:
                    pass
            finally:
                hang1_active -= 1
            await send(
                {"type": "http.response.start", "status": 504, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"timeout"})
            return

        if path == "/hang-2":
            assert verify_webhook_signature(sec_h2, raw_body, sig)
            hang2_active += 1
            hang2_peak = max(hang2_peak, hang2_active)
            if hang1_active >= 4 and hang2_active >= 4:
                both_hanging_saturated.set()
            try:
                try:
                    await asyncio.wait_for(release_hang.wait(), timeout=10.0)
                except asyncio.TimeoutError:
                    pass
            finally:
                hang2_active -= 1
            await send(
                {"type": "http.response.start", "status": 504, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"timeout"})
            return

        if path == "/healthy":
            assert verify_webhook_signature(sec_ok, raw_body, sig)
            payload = json.loads(raw_body.decode("utf-8"))
            healthy_received_ids.add(str(payload["smsId"]))
            if len(healthy_received_ids) >= 40:
                healthy_all_40_done.set()
            await send(
                {"type": "http.response.start", "status": 200, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"ok"})
            return

        await send(
            {"type": "http.response.start", "status": 404, "headers": []}
        )
        await send({"type": "http.response.body", "body": b"not found"})

    wh_url, srv, srv_task, sock = await _start_uvicorn(_receiver_asgi)
    stop_wh: Any = None
    try:
        sub_h1 = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"{wh_url}/hang-1",
                signing_secret=sec_h1,
            )
        )
        sub_h2 = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"{wh_url}/hang-2",
                signing_secret=sec_h2,
            )
        )
        sub_ok = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["message.sent"],
                delivery_url=f"{wh_url}/healthy",
                signing_secret=sec_ok,
            )
        )

        # Queue 50 due rows for hanging sub 1 + 50 due rows for hanging sub 2
        now_due = utc_now()
        for sub_hang in (sub_h1, sub_h2):
            for _ in range(50):
                await stores.webhooks.create_notification(
                    NewWebhookNotification(
                        webhook_subscription_id=sub_hang.id,
                        event="message.received",
                        payload={
                            "event": "message.received",
                            "smsId": str(uuid.uuid4()),
                        },
                        next_delivery_attempt_at=now_due,
                    )
                )

        stop_wh = start_webhook_delivery(
            stores.webhooks,
            interval_ms=400,
            timeout_seconds=10.0,
        )

        # Wait until BOTH hanging subscribers simultaneously saturate their 4 slots (8 hanging workers!)
        await asyncio.wait_for(both_hanging_saturated.wait(), timeout=2.0)
        assert hang1_peak == 4
        assert hang2_peak == 4

        # Now queue 40 due rows for the healthy subscriber while 8 slots are actively hung!
        expected_healthy_ids: set[str] = set()
        now_healthy = utc_now()
        for _ in range(40):
            sid = str(uuid.uuid4())
            expected_healthy_ids.add(sid)
            await stores.webhooks.create_notification(
                NewWebhookNotification(
                    webhook_subscription_id=sub_ok.id,
                    event="message.sent",
                    payload={"event": "message.sent", "smsId": sid},
                    next_delivery_attempt_at=now_healthy,
                )
            )
        t_queued = time.monotonic()

        await asyncio.wait_for(healthy_all_40_done.wait(), timeout=2.5)
        drain_s = time.monotonic() - t_queued
        assert drain_s < 2.5, (
            f"Expected all 40 healthy rows to drain in < 2.5s under 2 hanging subs, took {drain_s:.3f}s"
        )
        assert healthy_received_ids == expected_healthy_ids
        assert hang1_peak <= 4
        assert hang2_peak <= 4
    finally:
        release_hang.set()
        if stop_wh is not None:
            stop_wh()
        await asyncio.sleep(0.05)
        await _stop_uvicorn(srv, srv_task, sock)
