from __future__ import annotations

import asyncio
import base64
from collections.abc import AsyncIterator
import copy
from datetime import datetime
import json
import os
import socket
import time
from typing import Any
import uuid

import httpx
import pytest
import uvicorn

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    GatewayConfig,
    MemoryStateStore,
    MemoryStores,
    create_gateway,
    deliver_due_webhooks_once,
    start_webhook_delivery,
    verify_webhook_signature,
)
from simp.abstractions import (
    ListNotificationsOptions,
    MemoryWebhookStore,
    NewWebhookNotification,
    NewWebhookSubscription,
    Paginated,
    WebhookNotification,
    WebhookNotificationUpdate,
    WebhookSubscription,
    WebhookSubscriptionUpdate,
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
# Fix 1: Per-Subscriber Fair Webhook Claiming & Fast Event-Driven Refill
# ──────────────────────────────────────────────────────────────────────────


async def test_postgres_webhook_fairness_under_80_hanging_rows_and_120_row_fast_refill(
    pg_env: tuple[Any, PostgresStores, PostgresStateStore],
) -> None:
    pool, stores, _state = pg_env

    release_hang = asyncio.Event()
    hang_active = 0
    hang_peak = 0
    hang_four_active = asyncio.Event()

    b_received: list[tuple[float, dict[str, Any]]] = []
    b_first_done = asyncio.Event()
    b_second_done = asyncio.Event()

    c_received_ids: set[str] = set()
    c_all_120_done = asyncio.Event()

    secret_a = "whsec_hang_sub_a_secret"
    secret_b = "whsec_healthy_sub_b_secret"
    secret_c = "whsec_healthy_sub_c_secret"

    async def _receiver_asgi(
        scope: dict[str, Any],
        receive: Any,
        send: Any,
    ) -> None:
        nonlocal hang_active, hang_peak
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

        if path == "/sub-a-hang":
            assert verify_webhook_signature(secret_a, raw_body, sig)
            hang_active += 1
            if hang_active > hang_peak:
                hang_peak = hang_active
            if hang_active >= 4:
                hang_four_active.set()
            try:
                # Simulate a 10s hanging subscriber endpoint (released early on teardown)
                try:
                    await asyncio.wait_for(release_hang.wait(), timeout=10.0)
                except asyncio.TimeoutError:
                    pass
            finally:
                hang_active -= 1
            await send(
                {"type": "http.response.start", "status": 504, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"timeout"})
            return

        if path == "/sub-b-healthy":
            assert verify_webhook_signature(secret_b, raw_body, sig)
            payload = json.loads(raw_body.decode("utf-8"))
            b_received.append((time.monotonic(), payload))
            if len(b_received) == 1:
                b_first_done.set()
            elif len(b_received) >= 2:
                b_second_done.set()
            await send(
                {"type": "http.response.start", "status": 200, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"ok"})
            return

        if path == "/sub-c-burst":
            assert verify_webhook_signature(secret_c, raw_body, sig)
            payload = json.loads(raw_body.decode("utf-8"))
            c_received_ids.add(str(payload["smsId"]))
            if len(c_received_ids) >= 120:
                c_all_120_done.set()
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
        sub_a = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"{wh_url}/sub-a-hang",
                signing_secret=secret_a,
            )
        )
        sub_b = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"{wh_url}/sub-b-healthy",
                signing_secret=secret_b,
            )
        )
        sub_c = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["message.sent"],
                delivery_url=f"{wh_url}/sub-c-burst",
                signing_secret=secret_c,
            )
        )

        # 1. Queue 80 due notifications for hanging Subscriber A
        now = utc_now()
        for _ in range(80):
            await stores.webhooks.create_notification(
                NewWebhookNotification(
                    webhook_subscription_id=sub_a.id,
                    event="message.received",
                    payload={
                        "event": "message.received",
                        "smsId": str(uuid.uuid4()),
                    },
                    next_delivery_attempt_at=now,
                )
            )

        stop_wh = start_webhook_delivery(
            stores.webhooks,
            interval_ms=1000,
            timeout_seconds=10.0,
        )

        # Queue 1 healthy webhook for Subscriber B 100ms later
        await asyncio.sleep(0.1)
        b1_sms_id = str(uuid.uuid4())
        b1_queued_at = time.monotonic()
        await stores.webhooks.create_notification(
            NewWebhookNotification(
                webhook_subscription_id=sub_b.id,
                event="message.received",
                payload={"event": "message.received", "smsId": b1_sms_id},
                next_delivery_attempt_at=utc_now(),
            )
        )

        await asyncio.wait_for(b_first_done.wait(), timeout=2.5)
        b1_latency = b_received[0][0] - b1_queued_at
        assert b1_latency < 2.5, (
            f"Expected Subscriber B webhook in < 2.5s, took {b1_latency:.3f}s"
        )
        assert b_received[0][1]["smsId"] == b1_sms_id

        # Ensure Subscriber A is actively saturating all 4 of its per-subscriber concurrency slots,
        # and verify PostgreSQL only leased 8 rows for A (leaving 72 unleased due rows in DB!)
        await asyncio.wait_for(hang_four_active.wait(), timeout=2.0)
        assert hang_peak <= 4

        async with pool.connection() as conn:
            cur = await conn.execute(
                """
                SELECT COUNT(*) FROM webhook_notifications
                WHERE webhook_subscription_id = %s
                  AND next_delivery_attempt_at <= %s
                """,
                (sub_a.id, utc_now()),
            )
            still_unleased_row = await cur.fetchone()
            assert still_unleased_row is not None
            assert int(still_unleased_row[0]) == 72

        # Queue a 2nd webhook for Subscriber B WHILE A is actively saturated (8 in-flight, 72 due in DB):
        # exclude_subscription_ids=[sub_a.id] ensures B is still served on the very next 1s tick!
        await asyncio.sleep(0.1)
        b2_sms_id = str(uuid.uuid4())
        b2_queued_at = time.monotonic()
        await stores.webhooks.create_notification(
            NewWebhookNotification(
                webhook_subscription_id=sub_b.id,
                event="message.received",
                payload={"event": "message.received", "smsId": b2_sms_id},
                next_delivery_attempt_at=utc_now(),
            )
        )
        await asyncio.wait_for(b_second_done.wait(), timeout=2.5)
        b2_latency = b_received[1][0] - b2_queued_at
        assert b2_latency < 2.5
        assert b_received[1][1]["smsId"] == b2_sms_id

        # 2. Queue 120 due rows for healthy Subscriber C while A is STILL hanging!
        #    With interval_ms=1000 and max_per_subscription=8, without fast refill 15 waves
        #    would take ~15s; with event-driven fast refill, all 120 drain in < 2.0s!
        expected_c_ids: set[str] = set()
        now_c = utc_now()
        for _ in range(120):
            cid = str(uuid.uuid4())
            expected_c_ids.add(cid)
            await stores.webhooks.create_notification(
                NewWebhookNotification(
                    webhook_subscription_id=sub_c.id,
                    event="message.sent",
                    payload={"event": "message.sent", "smsId": cid},
                    next_delivery_attempt_at=now_c,
                )
            )
        c_queued_at = time.monotonic()

        await asyncio.wait_for(c_all_120_done.wait(), timeout=2.0)
        c_drain_s = time.monotonic() - c_queued_at
        assert c_drain_s < 2.0, (
            f"Expected 120 healthy rows to drain in < 2.0s via fast refill, took {c_drain_s:.3f}s"
        )
        assert c_received_ids == expected_c_ids
        assert hang_peak <= 4

        # Wait briefly for final stats update on sub_c
        for _ in range(20):
            sub_c_row = await stores.webhooks.get_subscription(sub_c.id)
            if (
                sub_c_row is not None
                and sub_c_row.successful_delivery_count == 120
            ):
                break
            await asyncio.sleep(0.02)
        sub_c_row = await stores.webhooks.get_subscription(sub_c.id)
        assert (
            sub_c_row is not None
            and sub_c_row.successful_delivery_count == 120
        )
    finally:
        release_hang.set()
        if stop_wh is not None:
            stop_wh()
        await asyncio.sleep(0.05)
        await _stop_uvicorn(srv, srv_task, sock)


async def test_webhook_custom_3arg_claim_and_list_only_fallback_fairness() -> None:
    release_hang = asyncio.Event()
    b_arrived = asyncio.Event()
    three_arg_delivered: list[str] = []

    async def _receiver_asgi(
        scope: dict[str, Any], receive: Any, send: Any
    ) -> None:
        if scope["type"] != "http":
            return
        body = b""
        while True:
            msg = await receive()
            if msg["type"] == "http.disconnect":
                return
            if msg["type"] == "http.request":
                body += msg.get("body", b"")
                if not msg.get("more_body", False):
                    break
        path = scope.get("path", "")
        if path == "/hang":
            try:
                await asyncio.wait_for(release_hang.wait(), timeout=10.0)
            except asyncio.TimeoutError:
                pass
            await send(
                {"type": "http.response.start", "status": 504, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"hang"})
            return
        if path == "/fast-b":
            b_arrived.set()
            await send(
                {"type": "http.response.start", "status": 200, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"ok"})
            return
        if path == "/three-arg":
            three_arg_delivered.append(
                str(json.loads(body.decode("utf-8"))["smsId"])
            )
            await send(
                {"type": "http.response.start", "status": 200, "headers": []}
            )
            await send({"type": "http.response.body", "body": b"ok"})

    wh_url, srv, srv_task, sock = await _start_uvicorn(_receiver_asgi)
    stop_list_loop: Any = None
    stop_3arg_loop: Any = None
    try:
        # 1. Legacy 3-arg claim_due_notifications(now, limit, lease_until) compatibility
        class _Legacy3ArgWebhookStore:
            def __init__(self) -> None:
                self._inner = MemoryWebhookStore()

            async def create_subscription(
                self, input: NewWebhookSubscription
            ) -> WebhookSubscription:
                return await self._inner.create_subscription(input)

            async def get_subscription(
                self, id: str
            ) -> WebhookSubscription | None:
                return await self._inner.get_subscription(id)

            async def list_subscriptions(self) -> list[WebhookSubscription]:
                return await self._inner.list_subscriptions()

            async def update_subscription(
                self, id: str, patch: WebhookSubscriptionUpdate
            ) -> WebhookSubscription | None:
                return await self._inner.update_subscription(id, patch)

            async def list_active_subscriptions_for_event(
                self, event: str
            ) -> list[WebhookSubscription]:
                return await self._inner.list_active_subscriptions_for_event(
                    event
                )

            async def increment_subscription_delivery_stats(
                self, id: str, ok: bool
            ) -> None:
                await self._inner.increment_subscription_delivery_stats(id, ok)

            async def create_notification(
                self, input: NewWebhookNotification
            ) -> WebhookNotification:
                return await self._inner.create_notification(input)

            async def list_notifications(
                self, opts: ListNotificationsOptions | None = None
            ) -> Paginated[WebhookNotification]:
                return await self._inner.list_notifications(opts)

            async def list_due_notifications(
                self, limit: int
            ) -> list[WebhookNotification]:
                return await self._inner.list_due_notifications(limit)

            async def claim_due_notifications(
                self,
                now: datetime,
                limit: int,
                lease_until: datetime,
            ) -> list[WebhookNotification]:
                # Strictly 3 positional parameters — rejects unexpected kwargs!
                return await self._inner.claim_due_notifications(
                    now, limit, lease_until
                )

            async def update_notification(
                self, id: str, patch: WebhookNotificationUpdate
            ) -> None:
                await self._inner.update_notification(id, patch)

        legacy_store = _Legacy3ArgWebhookStore()
        sub_3 = await legacy_store.create_subscription(
            NewWebhookSubscription(
                events=["message.sent"],
                delivery_url=f"{wh_url}/three-arg",
                signing_secret="sec-3arg",
            )
        )
        for _ in range(5):
            await legacy_store.create_notification(
                NewWebhookNotification(
                    webhook_subscription_id=sub_3.id,
                    event="message.sent",
                    payload={
                        "event": "message.sent",
                        "smsId": str(uuid.uuid4()),
                    },
                    next_delivery_attempt_at=utc_now(),
                )
            )
        assert await deliver_due_webhooks_once(legacy_store, batch_limit=2) == 2
        stop_3arg_loop = start_webhook_delivery(legacy_store, interval_ms=50)
        for _ in range(40):
            if len(three_arg_delivered) == 5:
                break
            await asyncio.sleep(0.025)
        assert len(three_arg_delivered) == 5

        # 2. Store WITHOUT claim_due_notifications (list_due_notifications fallback):
        #    80 hanging rows for A + 1 row for B at index 81 must still deliver B immediately!
        class _ListOnlyWebhookStore:
            def __init__(self) -> None:
                self._inner = MemoryWebhookStore()

            def __getattr__(self, name: str) -> Any:
                if name == "claim_due_notifications":
                    raise AttributeError(name)
                return getattr(self._inner, name)

        list_only_store: Any = _ListOnlyWebhookStore()
        sub_hang = await list_only_store.create_subscription(
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"{wh_url}/hang",
                signing_secret="sec-hang",
            )
        )
        sub_fast = await list_only_store.create_subscription(
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"{wh_url}/fast-b",
                signing_secret="sec-fast",
            )
        )
        base_now = utc_now()
        for _ in range(80):
            await list_only_store.create_notification(
                NewWebhookNotification(
                    webhook_subscription_id=sub_hang.id,
                    event="message.received",
                    payload={
                        "event": "message.received",
                        "smsId": str(uuid.uuid4()),
                    },
                    next_delivery_attempt_at=base_now,
                )
            )
        stop_list_loop = start_webhook_delivery(
            list_only_store, interval_ms=150, timeout_seconds=10.0
        )
        await asyncio.sleep(0.05)
        await list_only_store.create_notification(
            NewWebhookNotification(
                webhook_subscription_id=sub_fast.id,
                event="message.received",
                payload={
                    "event": "message.received",
                    "smsId": str(uuid.uuid4()),
                },
                next_delivery_attempt_at=utc_now(),
            )
        )
        await asyncio.wait_for(b_arrived.wait(), timeout=1.5)
    finally:
        release_hang.set()
        if stop_3arg_loop is not None:
            stop_3arg_loop()
        if stop_list_loop is not None:
            stop_list_loop()
        await asyncio.sleep(0.05)
        await _stop_uvicorn(srv, srv_task, sock)


# ──────────────────────────────────────────────────────────────────────────
# Fix 2: Reconcile Expired `sms.send` / `mms.send` Commands
# ──────────────────────────────────────────────────────────────────────────


async def test_expired_sms_and_mms_reconciled_via_logical_clock_and_http_reads() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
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
            server_secret="exp-logical-secret",
            fcm=FcmConfig(project_id="exp-proj", transport=_ok_fcm),
            on_event=_on_sms_event,
        )
    )
    now_box = [1_700_000_000_000]
    gw.control._now = lambda: now_box[0]

    base_url, srv, srv_task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "exp-fcm-tok"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/sms-expired",
                "signingSecret": "whsec_sms_expired_123",
                "events": ["message.failed", "message.sent", "message.delivered"],
            }
        )

        async with (
            AsyncSimpClient(
                base_url, server_secret="exp-logical-secret"
            ) as admin,
            AsyncSimpClient(base_url, api_key=dev_key) as phone,
        ):
            # 1. Queue 2-recipient SMS batch + 1 MMS batch
            sms_sent = await admin.send_sms(
                dev_id,
                ["+48500111001", "+48500111002"],
                "Expiring SMS batch",
            )
            sms_batch_id = sms_sent["smsBatchId"]
            sms_id_1, sms_id_2 = sms_sent["smsIds"]

            mms_sent = await admin.send_sms(
                dev_id,
                ["+48500111003"],
                "Expiring MMS",
                subject="MMS Exp",
                attachments=[
                    {
                        "contentType": "image/jpeg",
                        "name": "tiny.jpg",
                        "data": base64.b64encode(b"\xff\xd8\xff\xd9").decode(
                            "ascii"
                        ),
                    }
                ],
            )
            mms_batch_id = mms_sent["smsBatchId"]
            mms_id = mms_sent["smsIds"][0]

            # While not expired, pure read returns 0 unreconciled commands with 0 state transactions
            tx_count = 0
            orig_transact = state.transact

            async def _counted_transact(key: str, mutate: Any) -> Any:
                nonlocal tx_count
                tx_count += 1
                return await orig_transact(key, mutate)

            state.transact = _counted_transact  # type: ignore[method-assign]

            s1_before = await admin.get_sms(dev_id, sms_id_1)
            assert s1_before["status"] == "pending"
            assert tx_count == 0  # Zero writes/locks when nothing is expired!

            # Advance logical clock past 24h SMS TTL (86_400_000 ms)
            expected_expires_at = now_box[0] + 86_400_000
            now_box[0] += 86_400_001

            # Concurrent GET reads serialize cleanly and reconcile once
            s1_after, batch_after, pend_after = await asyncio.gather(
                admin.get_sms(dev_id, sms_id_1),
                admin.get_sms_batch(dev_id, sms_batch_id),
                phone.pending_commands(dev_id),
            )
            assert pend_after == []
            assert s1_after["status"] == "failed"
            assert s1_after["errorCode"] == "COMMAND_EXPIRED"
            assert (
                s1_after["errorMessage"]
                == "SMS command expired before device dispatch"
            )
            assert s1_after["failedAt"] is not None

            assert batch_after["batch"]["status"] == "failed"
            assert batch_after["batch"]["failureCount"] == 2
            assert batch_after["batch"]["successCount"] == 0
            assert batch_after["batch"]["completedAt"] is not None
            assert all(
                m["status"] == "failed" and m["errorCode"] == "COMMAND_EXPIRED"
                for m in batch_after["messages"]
            )

            # Verify MMS also reconciled to failed (COMMAND_EXPIRED)
            mms_batch_after = await admin.get_sms_batch(dev_id, mms_batch_id)
            assert mms_batch_after["batch"]["status"] == "failed"
            assert mms_batch_after["batch"]["failureCount"] == 1
            assert mms_batch_after["messages"][0]["id"] == mms_id
            assert mms_batch_after["messages"][0]["status"] == "failed"
            assert (
                mms_batch_after["messages"][0]["errorCode"]
                == "COMMAND_EXPIRED"
            )

            # Verify GET /devices/{id}/messages reflects failed status
            msgs_page = await admin.get_messages(dev_id, type="sent")
            assert len(msgs_page["data"]) == 3
            assert all(
                m["status"] == "failed" and m["errorCode"] == "COMMAND_EXPIRED"
                for m in msgs_page["data"]
            )

            # Verify GET /devices/{id}/commands/{cmdId} shows expired and leaks NO internal fields
            cmd_ids = await state.read(
                f"device:{dev_id}",
                lambda raw: [c["id"] for c in raw.get("commands", [])],
            )
            assert len(cmd_ids) == 3
            for cid in cmd_ids:
                cmd_wire = await admin.get_command(dev_id, cid)
                assert cmd_wire["status"] == "expired"
                assert cmd_wire["expiresAt"] == expected_expires_at
                assert "smsExpiredReconciled" not in cmd_wire

            # Exactly 3 message.failed webhooks queued (1 per expired SMS/MMS), never duplicated!
            notifs = await gw.sender.list_notifications(
                {"webhookSubscriptionId": wh_sub.id, "event": "message.failed"}
            )
            assert notifs.meta.total == 3
            assert {n.sms_id for n in notifs.data} == {
                sms_id_1,
                sms_id_2,
                mms_id,
            }
            assert len(sms_events) == 3
            assert all(
                ev == "message.failed" and code == "COMMAND_EXPIRED"
                for ev, _, code in sms_events
            )

            # Repeated reads perform ZERO further state transactions and enqueue ZERO extra webhooks
            tx_before_repeat = tx_count
            await admin.get_sms(dev_id, sms_id_1)
            await admin.get_sms_batch(dev_id, sms_batch_id)
            await admin.get_messages(dev_id)
            await phone.pending_commands(dev_id)
            assert tx_count == tx_before_repeat

            notifs_again = await gw.sender.list_notifications(
                {"webhookSubscriptionId": wh_sub.id, "event": "message.failed"}
            )
            assert notifs_again.meta.total == 3
    finally:
        gw.stop()
        await _stop_uvicorn(srv, srv_task, sock)


async def test_postgres_expired_sms_direct_simp_state_mutation_and_5s_background_sweep(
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
                FcmSingleResponse(success=True, message_id="pg-ok")
                for _ in msgs
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="pg-exp-secret",
            fcm=FcmConfig(project_id="pg-exp", transport=_ok_fcm),
        )
    )
    base_url, srv, srv_task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "pg-exp-tok"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/pg-expired",
                "signingSecret": "whsec_pg_expired_123",
                "events": ["message.failed"],
            }
        )

        async with (
            AsyncSimpClient(base_url, server_secret="pg-exp-secret") as admin,
            AsyncSimpClient(base_url, api_key=dev_key) as phone,
        ):
            # Case A: 2-recipient batch where 1 delivered and 1 expires in PostgreSQL `simp_state`
            sent_mix = await admin.send_sms(
                dev_id,
                ["+48600100001", "+48600100002"],
                "PG mixed expiry batch",
            )
            mix_batch_id = sent_mix["smsBatchId"]
            sms_delivered_id, sms_expired_id = sent_mix["smsIds"]

            await phone.update_sms_status(
                dev_id,
                sms_delivered_id,
                "delivered",
                sms_batch_id=mix_batch_id,
                delivered_at_in_millis=int(time.time() * 1000),
            )

            # Case B: Already-"sent" SMS whose command later expires MUST NOT become failed
            sent_already = await admin.send_sms(
                dev_id,
                ["+48600100003"],
                "PG already sent before command expiry",
            )
            sms_already_sent_id = sent_already["smsIds"][0]
            await phone.update_sms_status(
                dev_id,
                sms_already_sent_id,
                "sent",
                sent_at_in_millis=int(time.time() * 1000),
            )

            past_ms = int(time.time() * 1000) - 60_000

            async def _age_commands_in_pg(
                target_sms_ids: set[str], *, force_status: str | None = None
            ) -> None:
                async with pool.connection() as conn:
                    async with conn.transaction():
                        cur = await conn.execute(
                            "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                            (f"device:{dev_id}",),
                        )
                        row = await cur.fetchone()
                        assert row is not None
                        doc = copy.deepcopy(row[0])
                        for cmd in doc.get("commands", []):
                            if (
                                cmd.get("params", {}).get("smsId")
                                in target_sms_ids
                            ):
                                cmd["expiresAt"] = past_ms
                                if force_status is not None:
                                    cmd["status"] = force_status
                        await conn.execute(
                            "UPDATE simp_state SET data = %s::jsonb WHERE id = %s",
                            (json.dumps(doc), f"device:{dev_id}"),
                        )

            await _age_commands_in_pg({sms_expired_id, sms_already_sent_id})

            # Read batch over HTTP -> reconciles sms_expired_id immediately & rolls up mixed batch to "completed"
            mix_batch_wire = await admin.get_sms_batch(dev_id, mix_batch_id)
            assert mix_batch_wire["batch"]["status"] == "completed"
            assert mix_batch_wire["batch"]["successCount"] == 1
            assert mix_batch_wire["batch"]["failureCount"] == 1
            assert mix_batch_wire["batch"]["completedAt"] is not None

            by_id = {m["id"]: m for m in mix_batch_wire["messages"]}
            assert by_id[sms_delivered_id]["status"] == "delivered"
            assert by_id[sms_expired_id]["status"] == "failed"
            assert by_id[sms_expired_id]["errorCode"] == "COMMAND_EXPIRED"

            # Verify already-"sent" SMS was NOT overwritten with COMMAND_EXPIRED!
            already_sent_wire = await admin.get_sms(
                dev_id, sms_already_sent_id
            )
            assert already_sent_wire["status"] == "sent"
            assert already_sent_wire["errorCode"] is None

            # Only 1 message.failed webhook queued so far (for sms_expired_id)
            notifs_1 = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert [n.sms_id for n in notifs_1.data] == [sms_expired_id]

            # Case C: Direct PostgreSQL `simp_state` mutation (even when command status was already
            #         flipped to "expired" before reconciliation!) reconciled hands-free by the
            #         5.0s background sweep WITHOUT hitting any gateway GET endpoint!
            sent_bg = await admin.send_sms(
                dev_id,
                ["+48600100099"],
                "PG background sweep expiry",
            )
            bg_batch_id = sent_bg["smsBatchId"]
            bg_sms_id = sent_bg["smsIds"][0]

            await _age_commands_in_pg({bg_sms_id}, force_status="expired")

            # Poll PostgreSQL tables directly (no gateway HTTP/method reads!) until 5s sweep finishes
            deadline = time.monotonic() + 7.5
            reconciled_in_pg = False
            while time.monotonic() < deadline:
                async with pool.connection() as conn:
                    cur = await conn.execute(
                        "SELECT status, error_code, error_message FROM sms WHERE id = %s",
                        (bg_sms_id,),
                    )
                    s_row = await cur.fetchone()
                    st_cur = await conn.execute(
                        "SELECT data FROM simp_state WHERE id = %s",
                        (f"device:{dev_id}",),
                    )
                    st_row = await st_cur.fetchone()
                    bg_cmd_now = (
                        next(
                            (
                                c
                                for c in st_row[0].get("commands", [])
                                if c.get("params", {}).get("smsId") == bg_sms_id
                            ),
                            None,
                        )
                        if st_row is not None
                        else None
                    )
                    if (
                        s_row is not None
                        and s_row[0] == "failed"
                        and bg_cmd_now is not None
                        and bg_cmd_now.get("smsExpiredReconciled") is True
                    ):
                        assert s_row[1] == "COMMAND_EXPIRED"
                        assert (
                            s_row[2]
                            == "SMS command expired before device dispatch"
                        )
                        reconciled_in_pg = True
                        break
                await asyncio.sleep(0.1)

            assert reconciled_in_pg, (
                "5.0s background sweep did not reconcile expired SMS in PostgreSQL"
            )

            async with pool.connection() as conn:
                b_cur = await conn.execute(
                    "SELECT status, failure_count, completed_at FROM sms_batches WHERE id = %s",
                    (bg_batch_id,),
                )
                b_row = await b_cur.fetchone()
                assert b_row is not None
                assert b_row[0] == "failed"
                assert b_row[1] == 1
                assert b_row[2] is not None

                st_cur = await conn.execute(
                    "SELECT data FROM simp_state WHERE id = %s",
                    (f"device:{dev_id}",),
                )
                st_row = await st_cur.fetchone()
                assert st_row is not None
                bg_cmd = next(
                    c
                    for c in st_row[0]["commands"]
                    if c.get("params", {}).get("smsId") == bg_sms_id
                )
                assert bg_cmd["status"] == "expired"
                assert bg_cmd["smsExpiredReconciled"] is True

            notifs_2 = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert notifs_2.meta.total == 2
            assert {n.sms_id for n in notifs_2.data} == {
                sms_expired_id,
                bg_sms_id,
            }
    finally:
        gw.stop()
        await _stop_uvicorn(srv, srv_task, sock)
