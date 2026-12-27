from __future__ import annotations

import asyncio
import base64
from collections.abc import AsyncIterator, Callable, Mapping, Sequence
import os
import socket
from typing import Any
import uuid

from cryptography.hazmat.primitives import serialization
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
    HttpError,
    IndeterminateDispatchError,
    MemoryStateStore,
    MemoryStores,
    ReceiveSmsInput,
    Sms,
    Stores,
    StateStore,
    create_gateway,
)
from simp.abstractions import (
    ListNotificationsOptions,
    ListSmsOptions,
    NewMedia,
    NewSms,
    NewSmsBatch,
    NewWebhookNotification,
    NewWebhookSubscription,
    SmsBatchUpdate,
    SmsStore,
    SmsUpdate,
    WebhookNotificationUpdate,
    WebhookStore,
    WebhookSubscriptionUpdate,
)
from simp.adapters.postgres import (
    PostgresSmsStore,
    PostgresStateStore,
    PostgresStores,
    open_postgres_adapter,
)
from simp.domain import (
    MmsAttachment,
    Paginated,
    SmsBatch,
    StoredMedia,
    WebhookNotification,
    WebhookSubscription,
    strict_json_loads,
)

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


@pytest.fixture(params=["memory", "postgres"])
async def backend_env(
    request: pytest.FixtureRequest,
) -> AsyncIterator[tuple[str, Stores, StateStore, Any]]:
    kind = str(request.param)
    if kind == "memory":
        yield "memory", MemoryStores(), MemoryStateStore(), None
        return

    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, state = await open_postgres_adapter(
        db_url, min_size=1, max_size=8
    )
    async with pool.connection() as conn:
        await conn.execute(
            """
            DROP TRIGGER IF EXISTS simp_test_fail_wh_notif ON webhook_notifications;
            DROP FUNCTION IF EXISTS simp_test_raise_wh_err();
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
        yield "postgres", stores, state, pool
    finally:
        async with pool.connection() as conn:
            await conn.execute(
                """
                DROP TRIGGER IF EXISTS simp_test_fail_wh_notif ON webhook_notifications;
                DROP FUNCTION IF EXISTS simp_test_raise_wh_err();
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
# 1. Lost-COMMIT Recovery on `submit_batch` + Evicted SMS Protection
# ──────────────────────────────────────────────────────────────────────────


async def test_outbound_lost_commit_recovery_and_evicted_sms_protection(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    _kind, stores, state, _pool = backend_env
    wakes_sent: list[dict[str, Any]] = []

    async def _track_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        wakes_sent.extend(messages)
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-wake-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="lost-commit-secret",
            fcm=FcmConfig(project_id="lost-commit-proj", transport=_track_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-lost-commit"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        api_key = reg.api_key

        await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/lost-commit",
                "signingSecret": "sec-lost-commit",
                "events": ["message.failed", "message.sent", "message.delivered"],
            }
        )

        # Simulate lost-COMMIT reply: state.transact commits the row in DB/memory,
        # then raises a connection drop error on the 1st device transact, AND
        # the 1st locked read-back attempt also hits a stale connection before
        # succeeding on its 2nd attempt!
        real_transact = state.transact
        fail_after_commit_once = True
        fail_first_readback_once = True

        async def _flaky_transact(
            key: str, mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            nonlocal fail_after_commit_once, fail_first_readback_once
            if key == f"device:{dev_id}" and fail_after_commit_once:
                fail_after_commit_once = False
                await real_transact(key, mutate)
                raise ConnectionError("Simulated TCP drop during COMMIT reply")
            if key == f"device:{dev_id}" and fail_first_readback_once:
                fail_first_readback_once = False
                raise ConnectionError("Simulated stale pooled connection")
            return await real_transact(key, mutate)

        state.transact = _flaky_transact  # type: ignore[method-assign]
        try:
            async with AsyncSimpClient(
                base_url, server_secret="lost-commit-secret"
            ) as admin_client:
                res = await admin_client.send_sms(
                    dev_id,
                    ["+48500100201", "+48500100202"],
                    "Recover after lost COMMIT",
                )
        finally:
            state.transact = real_transact  # type: ignore[method-assign]

        assert len(res["smsIds"]) == 2
        assert res["fcm"]["successCount"] == 2
        assert res["fcm"]["failureCount"] == 0
        # FCM wake must still be sent by recover_committed_sms_commands!
        assert len(wakes_sent) >= 1
        assert wakes_sent[-1]["data"] == {"simpWake": "1"}

        # 0 falsely failed SMS rows — both are pending and queued for the phone
        for sid in res["smsIds"]:
            row = await stores.sms.get_by_id(sid)
            assert row is not None
            assert row.status == "pending"
            assert row.failed_at is None
            assert row.error_code is None

        dev_after = await stores.devices.get_by_id(dev_id)
        assert dev_after is not None and dev_after.sent_sms_count == 2

        failed_notifs = await stores.webhooks.list_notifications(
            ListNotificationsOptions(event="message.failed")
        )
        assert failed_notifs.meta.total == 0

        # Phone pulls pending commands and sees exact 2 commands matching returned messageIds
        async with AsyncSimpClient(base_url, api_key=api_key) as phone_client:
            pending_deliveries = await phone_client.pending_commands(dev_id)
            assert len(pending_deliveries) == 2

        # Also test pre-commit failure (0 committed) -> automatic single retry succeeds
        fail_before_commit_once = True

        async def _pre_commit_fail_transact(
            key: str, mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            nonlocal fail_before_commit_once
            if (
                key == f"device:{dev_id}"
                and fail_before_commit_once
                and getattr(mutate, "__name__", "") != "_inspect_and_abort"
            ):
                fail_before_commit_once = False
                raise ConnectionError("Simulated error before COMMIT")
            return await real_transact(key, mutate)

        state.transact = _pre_commit_fail_transact  # type: ignore[method-assign]
        try:
            retry_ok = await gw.sender.send_sms(
                {
                    "deviceId": dev_id,
                    "recipients": ["+48500100203"],
                    "message": "Pre-commit retry ok",
                }
            )
            assert retry_ok.fcm.success_count == 1
        finally:
            state.transact = real_transact  # type: ignore[method-assign]

        # Test evicted SMS protection in submit_batch & recover_committed_sms_commands:
        # Complete first SMS command, then complete 105 non-SMS commands so first SMS
        # command is evicted from `commands` into `dispatchedSmsIds`.
        evict_sms_id = res["smsIds"][0]
        evict_cmd_id = res["fcm"]["responses"][0]["messageId"]
        await gw.control.complete(
            dev_id, {"commandId": evict_cmd_id, "status": "succeeded"}
        )
        for idx in range(105):
            non_sms = await gw.control.submit(
                dev_id,
                {
                    "type": "signals.status",
                    "params": {},
                    "idempotencyKey": f"evict-filler-{idx}",
                },
            )
            await gw.control.complete(
                dev_id, {"commandId": non_sms["id"], "status": "succeeded"}
            )

        # Confirm `evict_sms_id` was evicted into `dispatchedSmsIds`
        in_dispatched = await state.read(
            f"device:{dev_id}",
            lambda raw: evict_sms_id in (raw.get("dispatchedSmsIds") or []),
        )
        assert in_dispatched is True

        # Re-submitting `evict_sms_id` via `submit_batch` must recognize it as
        # already committed and NEVER re-insert it into `pending`!
        pending_before = len(await gw.control.pending(dev_id))
        replay_outcomes = await gw.control.submit_batch(
            dev_id,
            [
                {
                    "type": "sms.send",
                    "params": {
                        "smsId": evict_sms_id,
                        "smsBatchId": res["smsBatchId"],
                        "message": "Recover after lost COMMIT",
                        "recipients": ["+48500100201"],
                    },
                    "idempotencyKey": f"sms:{evict_sms_id}",
                    "ttlMs": 86400000,
                }
            ],
        )
        assert (
            replay_outcomes[0][0] is not None
            and replay_outcomes[0][1] is None
            and replay_outcomes[0][0]["status"] != "pending"
        )
        assert len(await gw.control.pending(dev_id)) == pending_before

        recovered_evicted = await gw.control.recover_committed_sms_commands(
            dev_id, [evict_sms_id]
        )
        assert evict_sms_id in recovered_evicted
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 2. Persistent DB Outage -> 500 `IndeterminateDispatchError` + Orphan Reconcile
# ──────────────────────────────────────────────────────────────────────────


async def test_persistent_outage_leaves_sms_pending_500_then_reconciles_orphan(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    _kind, stores, state, _pool = backend_env
    now_box = [1_700_000_000_000]

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="outage-secret",
            fcm=FcmConfig(project_id="outage-proj", transport=_ok_fcm),
        )
    )
    gw.control._now = lambda: now_box[0]  # type: ignore[assignment]
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-outage"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/outage",
                "signingSecret": "sec-outage",
                "events": ["message.failed"],
            }
        )

        # Simulate persistent StateStore outage during submit_batch + read-back
        real_transact = state.transact

        async def _down_transact(
            _key: str, _mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            raise ConnectionError("Database simp_state unreachable")

        state.transact = _down_transact  # type: ignore[method-assign]
        try:
            # Direct Sender call raises IndeterminateDispatchError
            with pytest.raises(IndeterminateDispatchError):
                await gw.sender.send_sms(
                    {
                        "deviceId": dev_id,
                        "recipients": ["+48600111222"],
                        "message": "Outage message 1",
                    }
                )

            # HTTP gateway route returns 500 Internal Server Error
            async with AsyncSimpClient(
                base_url, server_secret="outage-secret"
            ) as client:
                res_http = await client._client.post(
                    f"{base_url}/devices/{dev_id}/send-sms",
                    headers={"x-server-secret": "outage-secret"},
                    json={
                        "recipients": ["+48600111223"],
                        "message": "Outage message 2",
                    },
                )
                assert res_http.status_code == 500
        finally:
            state.transact = real_transact  # type: ignore[method-assign]

        # Both persisted Sms rows MUST still be `pending` (NEVER falsely `failed`!)
        page = await stores.sms.list_by_device(
            dev_id, ListSmsOptions(type="sent", page=1, limit=10)
        )
        assert page.meta.total == 2
        for row in page.data:
            assert row.status == "pending"
            assert row.error_code is None

        # Advance clock past the 2-second orphan grace window and query via gateway
        now_box[0] = int(
            max(r.created_at.timestamp() * 1000 for r in page.data) + 5_000
        )
        reconciled_page = await gw.sender.get_messages(
            dev_id, ListSmsOptions(type="sent", page=1, limit=10)
        )
        assert reconciled_page.meta.total == 2
        for row in reconciled_page.data:
            assert row.status == "failed"
            assert row.error_code == "DISPATCH_INTERRUPTED"
            assert row.sms_batch_id is not None
            batch = await stores.sms.get_batch_by_id(row.sms_batch_id)
            assert batch is not None and batch.status == "failed"

        notifs = await stores.webhooks.list_notifications(
            ListNotificationsOptions(event="message.failed")
        )
        assert notifs.meta.total == 2
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 3. Post-Queue `increment_sent_count` Failure Still Returns 200 OK
# ──────────────────────────────────────────────────────────────────────────


async def test_post_queue_increment_sent_count_failure_still_returns_200(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    _kind, stores, state, _pool = backend_env

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="inc-secret",
            fcm=FcmConfig(project_id="inc-proj", transport=_ok_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register({"fcmToken": "tok-inc"}, ["sms"])
        dev_id = reg.device.id
        real_inc = stores.devices.increment_sent_count

        # Case A: Fails once, succeeds on single retry -> 200 OK and count incremented
        attempts_a = 0

        async def _flaky_once_inc(id: str, by: int) -> None:
            nonlocal attempts_a
            attempts_a += 1
            if attempts_a == 1:
                raise ConnectionError("Transient counter update drop")
            await real_inc(id, by)

        stores.devices.increment_sent_count = _flaky_once_inc  # type: ignore[method-assign]
        try:
            async with AsyncSimpClient(
                base_url, server_secret="inc-secret"
            ) as client:
                sent_a = await client.send_sms(
                    dev_id, ["+48700111001"], "Retry counter ok"
                )
                assert len(sent_a["smsIds"]) == 1
        finally:
            stores.devices.increment_sent_count = real_inc  # type: ignore[method-assign]

        assert attempts_a == 2
        dev_a = await stores.devices.get_by_id(dev_id)
        assert dev_a is not None and dev_a.sent_sms_count == 1

        # Case B: Fails persistently on both attempts -> STILL returns 200 OK!
        attempts_b = 0

        async def _always_fail_inc(_id: str, _by: int) -> None:
            nonlocal attempts_b
            attempts_b += 1
            raise ConnectionError("Persistent counter update drop")

        stores.devices.increment_sent_count = _always_fail_inc  # type: ignore[method-assign]
        try:
            async with AsyncSimpClient(
                base_url, server_secret="inc-secret"
            ) as client:
                sent_b = await client.send_sms(
                    dev_id, ["+48700111002"], "Swallow counter failure ok"
                )
                assert len(sent_b["smsIds"]) == 1
        finally:
            stores.devices.increment_sent_count = real_inc  # type: ignore[method-assign]

        assert attempts_b == 2
        queued_cmds = await gw.control.pending(dev_id)
        assert len(queued_cmds) == 2
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 4. Atomic Inbound `receive_sms` + `update_sms_status` Webhooks & Retry Dedup
# ──────────────────────────────────────────────────────────────────────────


async def test_inbound_receive_sms_and_status_atomic_webhooks_and_deduplication(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    kind, stores, state, pool = backend_env
    observed_events: list[tuple[str, str]] = []

    def _on_sms_event(event: str, row: Sms) -> None:
        observed_events.append((event, row.id))

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="inbound-secret",
            fcm=FcmConfig(project_id="inbound-proj", transport=_ok_fcm),
            on_event=_on_sms_event,
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        if kind == "postgres":
            assert isinstance(stores.sms, PostgresSmsStore)
            assert stores.sms.can_enqueue_webhooks_with(stores.webhooks) is True

        reg1 = await gw.control.register({"fcmToken": "tok-in-1"}, ["sms"])
        dev1 = reg1.device.id
        key1 = reg1.api_key
        reg2 = await gw.control.register({"fcmToken": "tok-in-2"}, ["sms"])
        dev2 = reg2.device.id
        key2 = reg2.api_key

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/inbound",
                "signingSecret": "sec-inbound",
                "events": [
                    "message.received",
                    "message.sent",
                    "message.delivered",
                    "message.failed",
                ],
            }
        )

        async with AsyncSimpClient(base_url, api_key=key1) as phone1, AsyncSimpClient(
            base_url, api_key=key2
        ) as phone2:
            # 4a. Android SMSDTO extra fields (`sentAtInMillis: 0`) accepted; bad `smsId` rejected 400
            raw_dto = await phone1._client.post(
                f"{base_url}/devices/{dev1}/receive-sms",
                headers={"x-api-key": key1},
                json={
                    "sender": "+48800100001",
                    "message": "Android SMSDTO extra fields",
                    "receivedAtInMillis": 1700000100000,
                    "sentAtInMillis": 0,
                    "extraAndroidDtoField": "ignored",
                },
            )
            assert raw_dto.status_code == 200
            dto_id = raw_dto.json()["data"]["id"]

            for invalid_sid in ("not-a-uuid", None, 12345):
                bad_res = await phone1._client.post(
                    f"{base_url}/devices/{dev1}/receive-sms",
                    headers={"x-api-key": key1},
                    json={
                        "smsId": invalid_sid,
                        "sender": "+48800100001",
                        "message": "Bad smsId",
                    },
                )
                assert bad_res.status_code == 400
            with pytest.raises(HttpError) as bad_dc_err:
                await gw.sender.receive_sms(
                    ReceiveSmsInput(
                        device_id=dev1,
                        sender="+48800100001",
                        message="Bad dataclass sms_id",
                        sms_id="invalid-uuid",
                    )
                )
            assert bad_dc_err.value.status == 400

            # 4b. Timestamp retry deduplication (`receivedAtInMillis` without `smsId`, concurrent retries)
            ts_retries = await asyncio.gather(
                *(
                    phone1.receive_sms(
                        dev1,
                        "+48800100001",
                        "Android SMSDTO extra fields",
                        received_at_in_millis=1700000100000,
                    )
                    for _ in range(4)
                )
            )
            assert all(r["id"] == dto_id for r in ts_retries)

            # 4c. Explicit `smsId` retry deduplication (with MMS attachment) + 409 cross-device / SENT collision
            explicit_id = str(uuid.uuid4())
            b64_png = base64.b64encode(b"\x89PNG\r\n\x1a\n1234").decode("ascii")
            mms_r1 = await phone1.receive_sms(
                dev1,
                "+48800100002",
                "Idempotent MMS",
                sms_id=explicit_id,
                subject="MMS Subj",
                attachments=[
                    {
                        "contentType": "image/png",
                        "name": "dot.png",
                        "data": b64_png,
                    }
                ],
            )
            mms_r2 = await phone1.receive_sms(
                dev1,
                "+48800100002",
                "Idempotent MMS",
                sms_id=explicit_id.upper(),
                subject="MMS Subj",
                attachments=[
                    {
                        "contentType": "image/png",
                        "name": "dot.png",
                        "data": b64_png,
                    }
                ],
            )
            assert mms_r1["id"] == explicit_id
            assert mms_r2["id"] == explicit_id
            assert mms_r1["attachments"][0]["id"] == mms_r2["attachments"][0]["id"]

            # Cross-device collision with same smsId -> 409 Conflict
            cross_res = await phone2._client.post(
                f"{base_url}/devices/{dev2}/receive-sms",
                headers={"x-api-key": key2},
                json={
                    "smsId": explicit_id,
                    "sender": "+48800100002",
                    "message": "Wrong device reuse",
                },
            )
            assert cross_res.status_code == 409

            # Collision with an outbound SENT SMS id -> 409 Conflict
            outbound = await gw.sender.send_sms(
                {
                    "deviceId": dev1,
                    "recipients": ["+48800999000"],
                    "message": "Outbound row",
                }
            )
            outbound_sid = outbound.sms_ids[0]
            sent_collision = await phone1._client.post(
                f"{base_url}/devices/{dev1}/receive-sms",
                headers={"x-api-key": key1},
                json={
                    "smsId": outbound_sid,
                    "sender": "+48800100002",
                    "message": "Collide with SENT id",
                },
            )
            assert sent_collision.status_code == 409

            # 4d. Two normal bare `{sender, message}` calls (no smsId, no receivedAt) MUST create 2 distinct rows!
            bare_normal_1 = await phone1.receive_sms(
                dev1, "+48800100003", "Same bare text"
            )
            bare_normal_2 = await phone1.receive_sms(
                dev1, "+48800100003", "Same bare text"
            )
            assert bare_normal_1["id"] != bare_normal_2["id"]

            # 4e. Lost-COMMIT recovery on bare `{sender, message}` (no smsId, no receivedAt):
            # Subcase 1: receive_inbound commits then raises -> recovered in-flight via get_by_id!
            real_receive_inbound = getattr(stores.sms, "receive_inbound")
            lost_commit_in_flight = True

            async def _in_flight_lost_commit_receive(**kwargs: Any) -> Any:
                nonlocal lost_commit_in_flight
                res_tuple = await real_receive_inbound(**kwargs)
                if lost_commit_in_flight:
                    lost_commit_in_flight = False
                    raise ConnectionError("Lost COMMIT on receive_inbound")
                return res_tuple

            setattr(
                stores.sms, "receive_inbound", _in_flight_lost_commit_receive
            )
            try:
                bare_recovered = await phone1.receive_sms(
                    dev1, "+48800100004", "Bare lost commit in-flight"
                )
                assert bare_recovered["message"] == "Bare lost commit in-flight"
            finally:
                setattr(stores.sms, "receive_inbound", real_receive_inbound)

            # Subcase 2: receive_inbound commits & raises AND get_by_id is ALSO unreachable during outage
            # (call 1 returns 500), then phone retries bare `{sender, message}` -> reuses uncertain UUID!
            real_get_by_id = stores.sms.get_by_id
            committed_hidden_id: list[str] = []
            outage_active = True

            async def _outage_receive_inbound(**kwargs: Any) -> Any:
                if outage_active and not committed_hidden_id:
                    row_ok, _, _ = await real_receive_inbound(**kwargs)
                    committed_hidden_id.append(row_ok.id)
                    raise ConnectionError("Lost COMMIT followed by DB outage")
                if outage_active:
                    raise ConnectionError("DB still down on retry")
                return await real_receive_inbound(**kwargs)

            async def _outage_get_by_id(id: str) -> Sms | None:
                if outage_active:
                    raise ConnectionError("DB unreachable during probe")
                return await real_get_by_id(id)

            setattr(stores.sms, "receive_inbound", _outage_receive_inbound)
            stores.sms.get_by_id = _outage_get_by_id  # type: ignore[method-assign]
            try:
                r_500 = await phone1._client.post(
                    f"{base_url}/devices/{dev1}/receive-sms",
                    headers={"x-api-key": key1},
                    json={
                        "sender": "+48800100005",
                        "message": "Bare retry after 500",
                    },
                )
                assert r_500.status_code == 500
                assert len(committed_hidden_id) == 1
            finally:
                outage_active = False
                setattr(stores.sms, "receive_inbound", real_receive_inbound)
                stores.sms.get_by_id = real_get_by_id  # type: ignore[method-assign]

            # Phone retries identical bare `{sender, message}` once DB recovers:
            bare_after_500 = await phone1.receive_sms(
                dev1, "+48800100005", "Bare retry after 500"
            )
            assert bare_after_500["id"] == committed_hidden_id[0]

            # Check exact received counts and webhook notification counts for all 6 distinct inbound messages:
            # 1 (dto_id) + 1 (explicit_id) + 2 (bare_normal_1/2) + 1 (bare_recovered) + 1 (bare_after_500) = 6
            dev1_row = await stores.devices.get_by_id(dev1)
            assert dev1_row is not None and dev1_row.received_sms_count == 6
            recv_list = await stores.sms.list_by_device(
                dev1, ListSmsOptions(type="received", page=1, limit=20)
            )
            assert recv_list.meta.total == 6
            recv_notifs = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.received"
                )
            )
            assert recv_notifs.meta.total == 6
            assert (
                len([ev for ev in observed_events if ev[0] == "message.received"])
                == 6
            )

            # 4f. `update_sms_status` atomic webhook + `on_event` hook + duplicate no-op
            await phone1.update_sms_status(
                dev1, outbound_sid, "sent", sent_at_in_millis=1700000200000
            )
            await phone1.update_sms_status(
                dev1, outbound_sid, "sent", sent_at_in_millis=1700000200000
            )
            sent_notifs = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.sent"
                )
            )
            assert sent_notifs.meta.total == 1
            assert [
                ev for ev in observed_events if ev[0] == "message.sent"
            ] == [("message.sent", outbound_sid)]

            # 4g. Postgres-specific transactional rollback test: when `webhook_notifications`
            # insert fails inside the SQL transaction, BOTH `sms` and `devices` / `sms_batches` roll back!
            if kind == "postgres" and pool is not None:
                async with pool.connection() as conn:
                    await conn.execute(
                        """
                        CREATE OR REPLACE FUNCTION simp_test_raise_wh_err()
                        RETURNS trigger AS $$
                        BEGIN
                            RAISE EXCEPTION 'simulated webhook_notifications constraint error';
                        END;
                        $$ LANGUAGE plpgsql;
                        CREATE TRIGGER simp_test_fail_wh_notif
                        BEFORE INSERT ON webhook_notifications
                        FOR EACH ROW EXECUTE FUNCTION simp_test_raise_wh_err();
                        """
                    )
                try:
                    tx_fail_sid = str(uuid.uuid4())
                    r_tx_in = await phone1._client.post(
                        f"{base_url}/devices/{dev1}/receive-sms",
                        headers={"x-api-key": key1},
                        json={
                            "smsId": tx_fail_sid,
                            "sender": "+48800100999",
                            "message": "Must roll back atomically",
                        },
                    )
                    assert r_tx_in.status_code == 500
                    assert await stores.sms.get_by_id(tx_fail_sid) is None
                    dev1_unchanged = await stores.devices.get_by_id(dev1)
                    assert (
                        dev1_unchanged is not None
                        and dev1_unchanged.received_sms_count == 6
                    )

                    r_tx_st = await phone1._client.patch(
                        f"{base_url}/devices/{dev1}/sms-status",
                        headers={"x-api-key": key1},
                        json={
                            "smsId": outbound_sid,
                            "status": "delivered",
                            "deliveredAtInMillis": 1700000300000,
                        },
                    )
                    assert r_tx_st.status_code == 500
                    out_still_sent = await stores.sms.get_by_id(outbound_sid)
                    assert (
                        out_still_sent is not None
                        and out_still_sent.status == "sent"
                    )
                finally:
                    async with pool.connection() as conn:
                        await conn.execute(
                            """
                            DROP TRIGGER IF EXISTS simp_test_fail_wh_notif ON webhook_notifications;
                            DROP FUNCTION IF EXISTS simp_test_raise_wh_err();
                            """
                        )

                # Once trigger is removed, retries of both succeed cleanly!
                retried_in = await phone1.receive_sms(
                    dev1,
                    "+48800100999",
                    "Must roll back atomically",
                    sms_id=tx_fail_sid,
                )
                assert retried_in["id"] == tx_fail_sid
                await phone1.update_sms_status(
                    dev1,
                    outbound_sid,
                    "delivered",
                    delivered_at_in_millis=1700000300000,
                )
                deliv_notifs = await stores.webhooks.list_notifications(
                    ListNotificationsOptions(
                        webhook_subscription_id=wh_sub.id,
                        event="message.delivered",
                    )
                )
                assert deliv_notifs.meta.total == 1
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


async def test_custom_wrapped_webhook_store_errors_are_not_swallowed_and_recover_on_retry(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    _kind, base_stores, state, _pool = backend_env
    fail_webhook_writes = True

    class _FlakyWebhookWrapper(WebhookStore):
        def __init__(self, inner: WebhookStore) -> None:
            self._inner = inner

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
            return await self._inner.list_active_subscriptions_for_event(event)

        async def increment_subscription_delivery_stats(
            self, id: str, ok: bool
        ) -> None:
            await self._inner.increment_subscription_delivery_stats(id, ok)

        async def create_notification(
            self, input: NewWebhookNotification
        ) -> WebhookNotification:
            if fail_webhook_writes:
                raise RuntimeError("Custom WebhookStore write failure")
            return await self._inner.create_notification(input)

        async def list_notifications(
            self, opts: ListNotificationsOptions | None = None
        ) -> Paginated[WebhookNotification]:
            return await self._inner.list_notifications(opts)

        async def list_due_notifications(
            self, limit: int
        ) -> list[WebhookNotification]:
            return await self._inner.list_due_notifications(limit)

        async def update_notification(
            self, id: str, patch: WebhookNotificationUpdate
        ) -> None:
            await self._inner.update_notification(id, patch)

    wrapped_webhooks = _FlakyWebhookWrapper(base_stores.webhooks)
    if isinstance(base_stores.sms, PostgresSmsStore):
        assert (
            base_stores.sms.can_enqueue_webhooks_with(wrapped_webhooks)
            is False
        )

    stores = Stores(
        devices=base_stores.devices,
        sms=base_stores.sms,
        webhooks=wrapped_webhooks,
    )

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="wrap-secret",
            fcm=FcmConfig(project_id="wrap-proj", transport=_ok_fcm),
        )
    )
    try:
        reg = await gw.control.register({"fcmToken": "tok-wrap"}, ["sms"])
        dev_id = reg.device.id
        sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/wrap",
                "signingSecret": "sec-wrap",
                "events": ["message.received", "message.sent"],
            }
        )
        sent = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48900111222"],
                "message": "Status webhook error test",
            }
        )
        sid = sent.sms_ids[0]

        # Neither `receive_sms` nor `update_sms_status` may swallow webhook errors!
        with pytest.raises(RuntimeError, match="Custom WebhookStore"):
            await gw.sender.receive_sms(
                {
                    "deviceId": dev_id,
                    "sender": "+48900333444",
                    "message": "Bare inbound with failing custom webhook",
                }
            )
        with pytest.raises(RuntimeError, match="Custom WebhookStore"):
            await gw.sender.update_sms_status(
                {"deviceId": dev_id, "smsId": sid, "status": "sent"}
            )

        # Once custom WebhookStore recovers, retrying both succeeds with 1 row & 1 webhook each!
        fail_webhook_writes = False
        in_ok = await gw.sender.receive_sms(
            {
                "deviceId": dev_id,
                "sender": "+48900333444",
                "message": "Bare inbound with failing custom webhook",
            }
        )
        await gw.sender.update_sms_status(
            {"deviceId": dev_id, "smsId": sid, "status": "sent"}
        )

        recv_page = await stores.sms.list_by_device(
            dev_id, ListSmsOptions(type="received", page=1, limit=10)
        )
        assert recv_page.meta.total == 1
        assert recv_page.data[0].id == in_ok.id

        notifs = await stores.webhooks.list_notifications(
            ListNotificationsOptions(webhook_subscription_id=sub.id)
        )
        assert notifs.meta.total == 2
        assert {n.event for n in notifs.data} == {
            "message.received",
            "message.sent",
        }
    finally:
        gw.stop()


async def test_lost_commit_live_websocket_delivery_and_fallback_sms_store_dedup() -> None:
    _ = serialization
    stores = MemoryStores()
    state = MemoryStateStore()

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="ws-lost-sec",
            fcm=FcmConfig(project_id="ws-lost-proj", transport=_ok_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-ws-lost"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        api_key = reg.api_key
        ws_url = base_url.replace("http://", "ws://") + f"/devices/{dev_id}/socket"

        async with websockets.connect(
            ws_url, additional_headers={"x-api-key": api_key}
        ) as ws:
            await ws.send('{"kind":"hello","capabilities":["sms"],"health":{}}')
            ready_raw = await asyncio.wait_for(ws.recv(), timeout=3.0)
            ready_msg = strict_json_loads(ready_raw)
            assert ready_msg["kind"] == "ready"

            # Simulate lost-COMMIT on submit_batch while WebSocket is online:
            # recover_committed_sms_commands must push the signed command over live WS!
            real_transact = state.transact
            drop_once = True

            async def _drop_after_commit(key: str, mutate: Any) -> Any:
                nonlocal drop_once
                if key == f"device:{dev_id}" and drop_once:
                    drop_once = False
                    await real_transact(key, mutate)
                    raise ConnectionError("Lost COMMIT with active WS")
                return await real_transact(key, mutate)

            state.transact = _drop_after_commit  # type: ignore[method-assign]
            try:
                sent_res = await gw.sender.send_sms(
                    {
                        "deviceId": dev_id,
                        "recipients": ["+48512345678"],
                        "message": "Pushed over WS after lost COMMIT",
                    }
                )
                assert sent_res.fcm.success_count == 1
            finally:
                state.transact = real_transact  # type: ignore[method-assign]

            pushed_raw = await asyncio.wait_for(ws.recv(), timeout=3.0)
            pushed_msg = strict_json_loads(pushed_raw)
            assert pushed_msg["kind"] == "command"

        # Test fallback SmsStore (without `receive_inbound` or `transition_status`)
        class _MinimalFallbackSmsStore(SmsStore):
            def __init__(self, inner: SmsStore) -> None:
                self._inner = inner

            async def create_batch(self, input: NewSmsBatch) -> SmsBatch:
                return await self._inner.create_batch(input)

            async def get_batch_by_id(self, id: str) -> SmsBatch | None:
                return await self._inner.get_batch_by_id(id)

            async def update_batch(
                self, id: str, patch: SmsBatchUpdate
            ) -> SmsBatch | None:
                return await self._inner.update_batch(id, patch)

            async def create(self, input: NewSms) -> Sms:
                return await self._inner.create(input)

            async def get_by_id(self, id: str) -> Sms | None:
                return await self._inner.get_by_id(id)

            async def update(self, id: str, patch: SmsUpdate) -> Sms | None:
                return await self._inner.update(id, patch)

            async def list_by_device(
                self, device_id: str, opts: ListSmsOptions | None = None
            ) -> Paginated[Sms]:
                return await self._inner.list_by_device(device_id, opts)

            async def list_for_batch(self, batch_id: str) -> list[Sms]:
                return await self._inner.list_for_batch(batch_id)

            async def save_media(self, input: NewMedia) -> MmsAttachment:
                return await self._inner.save_media(input)

            async def get_media(self, id: str) -> StoredMedia | None:
                return await self._inner.get_media(id)

        fb_mem = MemoryStores()
        fb_stores = Stores(
            devices=fb_mem.devices,
            sms=_MinimalFallbackSmsStore(fb_mem.sms),
            webhooks=fb_mem.webhooks,
        )
        gw_fb = create_gateway(
            GatewayConfig(
                stores=fb_stores,
                state=MemoryStateStore(),
                server_secret="fb-sec",
                fcm=FcmConfig(project_id="fb-proj", transport=_ok_fcm),
            )
        )
        try:
            reg_fb = await gw_fb.control.register(
                {"fcmToken": "tok-fb"}, ["sms"]
            )
            fb_dev = reg_fb.device.id
            await gw_fb.sender.create_webhook(
                {
                    "deliveryUrl": "https://hooks.example.test/fb",
                    "signingSecret": "sec-fb",
                    "events": ["message.received"],
                }
            )
            fb_sid = str(uuid.uuid4())
            fb_1 = await gw_fb.sender.receive_sms(
                {
                    "deviceId": fb_dev,
                    "smsId": fb_sid,
                    "sender": "+48111222333",
                    "message": "Fallback explicit id",
                }
            )
            fb_2 = await gw_fb.sender.receive_sms(
                {
                    "deviceId": fb_dev,
                    "smsId": fb_sid,
                    "sender": "+48111222333",
                    "message": "Fallback explicit id",
                }
            )
            assert fb_1.id == fb_sid and fb_2.id == fb_sid

            fb_ts_1 = await gw_fb.sender.receive_sms(
                {
                    "deviceId": fb_dev,
                    "sender": "+48111222333",
                    "message": "Fallback timestamp dedup",
                    "receivedAtInMillis": 1700000555000,
                }
            )
            fb_ts_2 = await gw_fb.sender.receive_sms(
                {
                    "deviceId": fb_dev,
                    "sender": "+48111222333",
                    "message": "Fallback timestamp dedup",
                    "receivedAtInMillis": 1700000555000,
                }
            )
            assert fb_ts_1.id == fb_ts_2.id

            fb_notifs = await fb_stores.webhooks.list_notifications(
                ListNotificationsOptions(event="message.received")
            )
            assert fb_notifs.meta.total == 2
        finally:
            gw_fb.stop()
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 5. Keyset Cursor Orphan Sweep Past 500+ Queued Commands + 500 Storage Errors
# ──────────────────────────────────────────────────────────────────────────


async def test_orphan_sweep_past_500_queued_commands_and_storage_500_errors(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    from datetime import datetime
    import json
    import time
    import psycopg

    _kind, stores, state, _pool = backend_env
    now_box = [int(time.time() * 1000)]

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="sweep-500-secret",
            fcm=FcmConfig(project_id="sweep-500-proj", transport=_ok_fcm),
        )
    )
    gw.control._now = lambda: now_box[0]  # type: ignore[assignment]
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-sweep-500"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/sweep-500",
                "signingSecret": "sec-sweep-500",
                "events": ["message.failed"],
            }
        )

        # 1. Queue 500 valid `sms.send` commands (rows #1..#500) on offline device
        queued_send = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": [f"+48600{i:06d}" for i in range(1, 501)],
                "message": "Queued command-backed SMS",
            }
        )
        assert len(queued_send.sms_ids) == 500
        assert queued_send.fcm.success_count == 500
        assert len(await gw.control.pending(dev_id)) == 500

        # 2. Simulate an interrupted send leaving 30 orphaned pending SENT rows (#501..#530)
        real_transact = state.transact

        async def _interrupted_transact(
            _key: str, _mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            raise ConnectionError("Database simp_state unreachable during send")

        state.transact = _interrupted_transact  # type: ignore[method-assign]
        try:
            with pytest.raises(IndeterminateDispatchError):
                await gw.sender.send_sms(
                    {
                        "deviceId": dev_id,
                        "recipients": [f"+48700{i:06d}" for i in range(1, 31)],
                        "message": "Interrupted orphan SMS",
                    }
                )
        finally:
            state.transact = real_transact  # type: ignore[method-assign]

        # Identify the 30 orphan rows (#501..#530) and confirm all 530 rows start `pending`
        queued_id_set = set(queued_send.sms_ids)
        all_sent_before: list[Sms] = []
        for p_idx in range(1, 4):
            page = await stores.sms.list_by_device(
                dev_id, ListSmsOptions(type="sent", page=p_idx, limit=200)
            )
            all_sent_before.extend(page.data)
        assert len(all_sent_before) == 530
        assert all(m.status == "pending" for m in all_sent_before)

        orphan_rows_before = [
            m for m in all_sent_before if m.id not in queued_id_set
        ]
        assert len(orphan_rows_before) == 30
        orphan_id_set = {m.id for m in orphan_rows_before}
        orphan_batch_id = orphan_rows_before[0].sms_batch_id
        assert orphan_batch_id is not None

        # Verify 3-arg backward-compatible direct call on list_stale_pending_sent
        stale_fn = getattr(stores.sms, "list_stale_pending_sent")
        max_created_ts = max(m.created_at for m in all_sent_before)
        three_arg_sample = await stale_fn(dev_id, max_created_ts, 10)
        assert len(three_arg_sample) == 10

        # 3. Advance clock past 2-second grace window and run ONE reconciliation pass!
        now_box[0] = int(max_created_ts.timestamp() * 1000) + 5_000
        reconciled_any = await gw._reconcile_expired_sms(dev_id)
        assert reconciled_any is True

        # Verify ALL 30 orphans (#501..#530) transitioned to `failed` (`DISPATCH_INTERRUPTED`)
        orphan_batch_after = await stores.sms.get_batch_by_id(orphan_batch_id)
        assert orphan_batch_after is not None
        assert orphan_batch_after.status == "failed"
        assert orphan_batch_after.failure_count == 30
        assert orphan_batch_after.success_count == 0
        assert orphan_batch_after.completed_at is not None

        orphan_msgs_after = await stores.sms.list_for_batch(orphan_batch_id)
        assert len(orphan_msgs_after) == 30
        for m in orphan_msgs_after:
            assert m.status == "failed"
            assert m.error_code == "DISPATCH_INTERRUPTED"
            assert m.failed_at is not None

        # Verify ALL 500 command-backed rows (#1..#500) remain `pending`!
        queued_batch_after = await stores.sms.get_batch_by_id(
            queued_send.sms_batch_id
        )
        assert queued_batch_after is not None
        assert queued_batch_after.status == "pending"
        assert queued_batch_after.failure_count == 0
        queued_msgs_after = await stores.sms.list_for_batch(
            queued_send.sms_batch_id
        )
        assert len(queued_msgs_after) == 500
        assert all(
            m.status == "pending" and m.error_code is None and m.failed_at is None
            for m in queued_msgs_after
        )
        assert len(await gw.control.pending(dev_id)) == 500

        # Verify exact 30 `message.failed` webhook notifications were enqueued
        notifs = await stores.webhooks.list_notifications(
            ListNotificationsOptions(
                webhook_subscription_id=wh_sub.id,
                event="message.failed",
                page=1,
                limit=200,
            )
        )
        assert notifs.meta.total == 30
        assert {n.sms_id for n in notifs.data} == orphan_id_set

        # 4. Verify custom 3-arg `list_stale_pending_sent` user implementation works without TypeError
        class _LegacyThreeArgSmsWrapper:
            def __init__(self, inner: SmsStore) -> None:
                self._inner = inner

            async def list_stale_pending_sent(
                self, device_id: str, older_than: datetime, limit: int = 200
            ) -> list[Sms]:
                fn = getattr(self._inner, "list_stale_pending_sent")
                return await fn(device_id, older_than, limit)

            def __getattr__(self, name: str) -> Any:
                return getattr(self._inner, name)

        gw_legacy = create_gateway(
            GatewayConfig(
                stores=Stores(
                    devices=stores.devices,
                    sms=_LegacyThreeArgSmsWrapper(stores.sms),  # type: ignore[arg-type]
                    webhooks=stores.webhooks,
                ),
                state=state,
                server_secret="legacy-3arg-secret",
                fcm=FcmConfig(project_id="legacy-proj", transport=_ok_fcm),
            )
        )
        gw_legacy.control._now = lambda: now_box[0]  # type: ignore[assignment]
        try:
            assert await gw_legacy._reconcile_expired_sms(dev_id) is False
        finally:
            gw_legacy.stop()

        # 5. Verify `list_by_device` fallback (`list_stale_pending_sent` omitted) sweeps past >5 pages
        deep_orphan = await stores.sms.create(
            NewSms(
                device_id=dev_id,
                message="Deep orphan behind >1000 newer rows",
                type="SENT",
                recipient="+48799000001",
                status="pending",
            )
        )
        create_batch_fn = getattr(stores.sms, "create_batch_with_messages")
        _, newer_rows = await create_batch_fn(
            NewSmsBatch(
                device_id=dev_id,
                message="Completed history",
                recipient_count=1020,
                recipient_preview="+48788000001 (+1019)",
                status="completed",
            ),
            [
                NewSms(
                    device_id=dev_id,
                    message="Completed history",
                    type="SENT",
                    recipient=f"+48788{i:06d}",
                    status="delivered",
                )
                for i in range(1, 1021)
            ],
        )

        class _NoStaleFnSmsWrapper:
            def __init__(self, inner: SmsStore) -> None:
                self._inner = inner

            def __getattr__(self, name: str) -> Any:
                if name == "list_stale_pending_sent":
                    raise AttributeError(name)
                return getattr(self._inner, name)

        gw_fallback = create_gateway(
            GatewayConfig(
                stores=Stores(
                    devices=stores.devices,
                    sms=_NoStaleFnSmsWrapper(stores.sms),  # type: ignore[arg-type]
                    webhooks=stores.webhooks,
                ),
                state=state,
                server_secret="fallback-40p-secret",
                fcm=FcmConfig(project_id="fb-40p-proj", transport=_ok_fcm),
            )
        )
        now_box[0] = (
            int(max(r.created_at for r in newer_rows).timestamp() * 1000)
            + 5_000
        )
        gw_fallback.control._now = lambda: now_box[0]  # type: ignore[assignment]
        try:
            assert await gw_fallback._reconcile_expired_sms(dev_id) is True
            deep_after = await stores.sms.get_by_id(deep_orphan.id)
            assert (
                deep_after is not None
                and deep_after.status == "failed"
                and deep_after.error_code == "DISPATCH_INTERRUPTED"
            )
            assert len(await gw.control.pending(dev_id)) == 500
        finally:
            gw_fallback.stop()

        # 6. Confirm Gateway._handle_http ALWAYS maps storage/DB exceptions
        # (`psycopg.OperationalError`, `EOFError`, `json.JSONDecodeError` outside `_read_json_body`)
        # to 500 Internal server error and NEVER 400 Invalid JSON.
        real_get_by_id = stores.devices.get_by_id
        for storage_exc in (
            psycopg.OperationalError("simulated pg connection drop"),
            EOFError("simulated unexpected EOF from DB socket"),
            json.JSONDecodeError("corrupt stored json", "{bad", 1),
        ):
            async def _raise_storage_exc(
                _id: str, _exc: Exception = storage_exc
            ) -> Any:
                raise _exc

            stores.devices.get_by_id = _raise_storage_exc  # type: ignore[method-assign]
            try:
                async with AsyncSimpClient(
                    base_url, server_secret="sweep-500-secret"
                ) as client:
                    resp = await client._client.post(
                        f"{base_url}/devices/{dev_id}/commands",
                        headers={"x-server-secret": "sweep-500-secret"},
                        json={
                            "type": "signals.status",
                            "params": {},
                            "idempotencyKey": "err-check-1",
                        },
                    )
                    assert resp.status_code == 500
                    assert resp.json() == {
                        "success": False,
                        "error": "Internal server error",
                    }
            finally:
                stores.devices.get_by_id = real_get_by_id  # type: ignore[method-assign]
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 6. Command Idempotency After Lost COMMIT Reply + Ring Eviction
# ──────────────────────────────────────────────────────────────────────────


async def test_command_idempotency_after_lost_commit_and_ring_eviction(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    from simp.domain import public_data

    _kind, stores, state, _pool = backend_env
    wakes_sent: list[dict[str, Any]] = []

    async def _track_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        wakes_sent.extend(messages)
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-cmd-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="cmd-idem-secret",
            fcm=FcmConfig(project_id="cmd-idem-proj", transport=_track_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-cmd-idem"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        api_key = reg.api_key
        real_transact = state.transact

        async with AsyncSimpClient(
            base_url, server_secret="cmd-idem-secret"
        ) as admin, AsyncSimpClient(base_url, api_key=api_key) as phone:
            # Test BOTH `voice.dial` (Mode A: in-flight locked read-back recovers 202)
            # AND `sms.send` (Mode B: lost COMMIT + DB stays down during read-back -> 500,
            # keeping idempotency:<dev>:<hash> intact across 120-command eviction!).
            command_cases: list[tuple[str, dict[str, Any], dict[str, Any], str]] = [
                (
                    "voice.dial",
                    {"number": "+48500200301", "mode": "raw"},
                    {"number": "+48500200999", "mode": "raw"},
                    "recover_in_flight",
                ),
                (
                    "sms.send",
                    {
                        "smsId": str(uuid.uuid4()),
                        "smsBatchId": str(uuid.uuid4()),
                        "message": "Idempotent SMS command",
                        "recipients": ["+48500200302"],
                    },
                    {
                        "smsId": str(uuid.uuid4()),
                        "smsBatchId": str(uuid.uuid4()),
                        "message": "Different SMS command",
                        "recipients": ["+48500200302"],
                    },
                    "outage_500_then_evict_retry",
                ),
            ]

            for idx, (cmd_type, params_ok, params_conflict, mode) in enumerate(
                command_cases
            ):
                idem_key = f"idem-lost-commit-{cmd_type}-{idx}"

                if mode == "recover_in_flight":
                    # Simulate lost COMMIT on device:<id> AND 1st probe stale connection:
                    # 2nd probe attempt succeeds under lock and recovers 202 Accepted!
                    drop_commit_once = True
                    drop_probe_once = True

                    async def _flaky_recover_tx(
                        key: str, mutate: Callable[[dict[str, Any]], Any]
                    ) -> Any:
                        nonlocal drop_commit_once, drop_probe_once
                        if key == f"device:{dev_id}" and drop_commit_once:
                            drop_commit_once = False
                            await real_transact(key, mutate)
                            raise ConnectionError(
                                "Simulated lost COMMIT reply on device tx"
                            )
                        if key == f"device:{dev_id}" and drop_probe_once:
                            drop_probe_once = False
                            raise ConnectionError(
                                "Simulated stale pooled connection on probe 1"
                            )
                        return await real_transact(key, mutate)

                    wakes_before = len(wakes_sent)
                    state.transact = _flaky_recover_tx  # type: ignore[method-assign]
                    try:
                        r_initial = await admin._client.post(
                            f"{base_url}/devices/{dev_id}/commands",
                            headers={"x-server-secret": "cmd-idem-secret"},
                            json={
                                "type": cmd_type,
                                "params": params_ok,
                                "idempotencyKey": idem_key,
                            },
                        )
                    finally:
                        state.transact = real_transact  # type: ignore[method-assign]

                    assert r_initial.status_code == 202
                    cmd_a = r_initial.json()["data"]
                    cmd_a_id = cmd_a["id"]
                    assert cmd_a["status"] == "pending"
                    assert len(wakes_sent) > wakes_before
                else:
                    # Simulate lost COMMIT on device:<id> followed by DB outage across
                    # BOTH probe attempts -> HTTP 500, while keeping idempotency key intact!
                    committed_once = False
                    outage_on = True

                    async def _flaky_outage_tx(
                        key: str, mutate: Callable[[dict[str, Any]], Any]
                    ) -> Any:
                        nonlocal committed_once
                        if key == f"device:{dev_id}" and outage_on:
                            if not committed_once:
                                committed_once = True
                                await real_transact(key, mutate)
                                raise ConnectionError(
                                    "Lost COMMIT followed by DB outage"
                                )
                            raise ConnectionError("DB still down during probe")
                        return await real_transact(key, mutate)

                    state.transact = _flaky_outage_tx  # type: ignore[method-assign]
                    try:
                        r_500 = await admin._client.post(
                            f"{base_url}/devices/{dev_id}/commands",
                            headers={"x-server-secret": "cmd-idem-secret"},
                            json={
                                "type": cmd_type,
                                "params": params_ok,
                                "idempotencyKey": idem_key,
                            },
                        )
                        assert r_500.status_code == 500
                    finally:
                        outage_on = False
                        state.transact = real_transact  # type: ignore[method-assign]

                    pending_now = await phone.pending_commands(dev_id)
                    assert len(pending_now) == 1
                    raw_cmds = await state.read(
                        f"device:{dev_id}",
                        lambda raw: [
                            c["id"]
                            for c in (raw.get("commands") or [])
                            if c.get("idempotencyKey") == idem_key
                        ],
                    )
                    assert len(raw_cmds) == 1
                    cmd_a_id = raw_cmds[0]

                # Phone pulls and completes Command A
                deliveries = await phone.pending_commands(dev_id)
                assert len(deliveries) == 1
                completed_a = await phone._client.post(
                    f"{base_url}/devices/{dev_id}/results",
                    headers={"x-api-key": api_key},
                    json={"commandId": cmd_a_id, "status": "succeeded"},
                )
                assert completed_a.status_code == 200
                assert completed_a.json()["data"]["status"] == "succeeded"

                # Execute 120 subsequent completed commands to evict Command A from s["commands"]
                for filler_i in range(120):
                    filler_res = await admin._client.post(
                        f"{base_url}/devices/{dev_id}/commands",
                        headers={"x-server-secret": "cmd-idem-secret"},
                        json={
                            "type": "signals.status",
                            "params": {},
                            "idempotencyKey": f"filler-{idx}-{filler_i}",
                        },
                    )
                    assert filler_res.status_code == 202
                    filler_id = filler_res.json()["data"]["id"]
                    done_res = await phone._client.post(
                        f"{base_url}/devices/{dev_id}/results",
                        headers={"x-api-key": api_key},
                        json={"commandId": filler_id, "status": "succeeded"},
                    )
                    assert done_res.status_code == 200

                # Confirm Command A was evicted from raw["commands"] into raw["evictedCommands"]
                in_active, in_evicted = await state.read(
                    f"device:{dev_id}",
                    lambda raw: (
                        any(
                            c.get("id") == cmd_a_id
                            for c in (raw.get("commands") or [])
                        ),
                        any(
                            e.get("id") == cmd_a_id
                            and e.get("idempotencyKey") == idem_key
                            for e in (raw.get("evictedCommands") or [])
                        ),
                    ),
                )
                assert in_active is False
                assert in_evicted is True

                # Retry POST /devices/{id}/commands with the SAME idempotencyKey & params:
                # MUST return Command A's original ID with status == "succeeded" and queue 0 duplicates!
                r_retry = await admin._client.post(
                    f"{base_url}/devices/{dev_id}/commands",
                    headers={"x-server-secret": "cmd-idem-secret"},
                    json={
                        "type": cmd_type,
                        "params": params_ok,
                        "idempotencyKey": idem_key,
                    },
                )
                assert r_retry.status_code == 202
                retried_data = r_retry.json()["data"]
                assert retried_data["id"] == cmd_a_id
                assert retried_data["status"] == "succeeded"
                assert "finishedAt" in retried_data
                assert "evictedCommands" not in retried_data
                assert await phone.pending_commands(dev_id) == []

                # Retry with same idempotencyKey and DIFFERENT params -> 409 Conflict!
                r_409_params = await admin._client.post(
                    f"{base_url}/devices/{dev_id}/commands",
                    headers={"x-server-secret": "cmd-idem-secret"},
                    json={
                        "type": cmd_type,
                        "params": params_conflict,
                        "idempotencyKey": idem_key,
                    },
                )
                assert r_409_params.status_code == 409

                # Retry with same idempotencyKey and DIFFERENT command type -> 409 Conflict!
                r_409_type = await admin._client.post(
                    f"{base_url}/devices/{dev_id}/commands",
                    headers={"x-server-secret": "cmd-idem-secret"},
                    json={
                        "type": "signals.status",
                        "params": {},
                        "idempotencyKey": idem_key,
                    },
                )
                assert r_409_type.status_code == 409
                assert await phone.pending_commands(dev_id) == []

            # Also verify pre-commit failure (where device:<id> genuinely rolled back):
            # locked read-back proves rollback and cleans up idempotency:<dev>:<hash>!
            fail_pre_commit = True

            async def _pre_commit_err_tx(
                key: str, mutate: Callable[[dict[str, Any]], Any]
            ) -> Any:
                nonlocal fail_pre_commit
                if key == f"device:{dev_id}" and fail_pre_commit:
                    fail_pre_commit = False
                    raise ConnectionError("Failed before committing device tx")
                return await real_transact(key, mutate)

            state.transact = _pre_commit_err_tx  # type: ignore[method-assign]
            try:
                r_pre_500 = await admin._client.post(
                    f"{base_url}/devices/{dev_id}/commands",
                    headers={"x-server-secret": "cmd-idem-secret"},
                    json={
                        "type": "voice.dial",
                        "params": {"number": "+48500200401", "mode": "raw"},
                        "idempotencyKey": "idem-pre-commit-rollback",
                    },
                )
                assert r_pre_500.status_code == 500
            finally:
                state.transact = real_transact  # type: ignore[method-assign]

            # Because it genuinely rolled back, reusing "idem-pre-commit-rollback" with corrected params succeeds!
            r_after_rb = await admin._client.post(
                f"{base_url}/devices/{dev_id}/commands",
                headers={"x-server-secret": "cmd-idem-secret"},
                json={
                    "type": "voice.dial",
                    "params": {"number": "+48500200402", "mode": "raw"},
                    "idempotencyKey": "idem-pre-commit-rollback",
                },
            )
            assert r_after_rb.status_code == 202

            # Confirm `evictedCommands` never leaks in capabilities or public_data
            caps_resp = await admin._client.get(
                f"{base_url}/devices/{dev_id}/capabilities",
                headers={"x-server-secret": "cmd-idem-secret"},
            )
            assert caps_resp.status_code == 200
            assert "evictedCommands" not in caps_resp.json()["data"]
            raw_snapshot = await state.read(
                f"device:{dev_id}", lambda raw: dict(raw)
            )
            assert "evictedCommands" in raw_snapshot
            assert "evictedCommands" not in public_data(raw_snapshot)
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 7. Durable Atomic & Replay-Safe Device-Event Webhooks (HTTP + WebSocket)
# ──────────────────────────────────────────────────────────────────────────


async def test_device_event_webhooks_atomic_lost_commit_replay_and_leak_safety(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    import psycopg
    from simp.domain import public_data

    kind, stores, state, pool = backend_env
    fired_device_events: list[tuple[str, dict[str, Any]]] = []

    def _on_dev_event(dev_id: str, ev: dict[str, Any]) -> None:
        assert "webhooksEnqueued" not in ev
        assert "evictedCommands" not in ev
        fired_device_events.append((dev_id, dict(ev)))

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-ev-ok")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="dev-ev-secret",
            fcm=FcmConfig(project_id="dev-ev-proj", transport=_ok_fcm),
            on_device_event=_on_dev_event,
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    ws_url_base = base_url.replace("http://", "ws://")
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-dev-ev"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        api_key = reg.api_key

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/device-events",
                "signingSecret": "sec-device-events",
                "events": [
                    "notifications.posted",
                    "signals.status",
                    "voice.call",
                ],
            }
        )

        def _notif_event_payload(ev_id: str, idx: int) -> dict[str, Any]:
            return {
                "id": ev_id,
                "type": "notifications.posted",
                "data": {
                    "key": f"0|com.example.app|{idx}|null|10001",
                    "packageName": "com.example.app",
                    "postTime": 1700000000000 + idx,
                    "title": f"Alert {idx}",
                },
            }

        async def _count_notifs_for_event_id(
            target_ev_id: str, sub_id: str | None = None
        ) -> int:
            page = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=sub_id or wh_sub.id,
                    event="notifications.posted",
                    limit=200,
                )
            )
            return sum(
                1
                for n in page.data
                if n.payload.get("eventId") == target_ev_id
            )

        async with AsyncSimpClient(
            base_url, server_secret="dev-ev-secret"
        ) as admin, AsyncSimpClient(base_url, api_key=api_key) as phone:
            # ── 7a. Lost COMMIT reply on `device:<id>` over HTTP POST /events & WS {kind:"event"} ──
            # Test atomic `transact_with_device_event_webhook` lost COMMIT on Postgres,
            # and `state.transact` lost COMMIT on both Memory and Postgres!
            if kind == "postgres" and isinstance(state, PostgresStateStore):
                real_tx_wh = state.transact_with_device_event_webhook
                ev_pg_http = str(uuid.uuid4())
                drop_pg_http = True

                async def _lost_commit_pg_http(
                    key: str, webhooks_arg: Any, mutate: Any
                ) -> Any:
                    nonlocal drop_pg_http
                    res = await real_tx_wh(key, webhooks_arg, mutate)
                    if key == f"device:{dev_id}" and drop_pg_http:
                        drop_pg_http = False
                        raise psycopg.OperationalError(
                            "Simulated lost COMMIT reply after atomic pg commit"
                        )
                    return res

                state.transact_with_device_event_webhook = _lost_commit_pg_http  # type: ignore[method-assign]
                try:
                    r_500 = await phone._client.post(
                        f"{base_url}/devices/{dev_id}/events",
                        headers={"x-api-key": api_key},
                        json=_notif_event_payload(ev_pg_http, 1),
                    )
                    assert r_500.status_code == 500
                finally:
                    state.transact_with_device_event_webhook = real_tx_wh  # type: ignore[method-assign]

                r_200 = await phone._client.post(
                    f"{base_url}/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json=_notif_event_payload(ev_pg_http, 1),
                )
                assert r_200.status_code == 200
                assert "webhooksEnqueued" not in r_200.json()["data"]
                assert await _count_notifs_for_event_id(ev_pg_http) == 1

                # Also verify connection drop BEFORE commit aborts outer tx too (0 event rows, 0 webhooks)
                ev_pg_abort = str(uuid.uuid4())
                abort_once = True

                async def _conn_drop_mid_tx(
                    key: str, webhooks_arg: Any, mutate: Any
                ) -> Any:
                    nonlocal abort_once
                    if key == f"device:{dev_id}" and abort_once:
                        abort_once = False
                        assert pool is not None
                        async with pool.connection() as conn:
                            async with conn.transaction():
                                raise psycopg.OperationalError(
                                    "Simulated pg_terminate_backend mid-tx"
                                )
                    return await real_tx_wh(key, webhooks_arg, mutate)

                state.transact_with_device_event_webhook = _conn_drop_mid_tx  # type: ignore[method-assign]
                try:
                    r_drop = await phone._client.post(
                        f"{base_url}/devices/{dev_id}/events",
                        headers={"x-api-key": api_key},
                        json=_notif_event_payload(ev_pg_abort, 2),
                    )
                    assert r_drop.status_code == 500
                finally:
                    state.transact_with_device_event_webhook = real_tx_wh  # type: ignore[method-assign]

                assert await _count_notifs_for_event_id(ev_pg_abort) == 0
                r_abort_retry = await phone._client.post(
                    f"{base_url}/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json=_notif_event_payload(ev_pg_abort, 2),
                )
                assert r_abort_retry.status_code == 200
                assert await _count_notifs_for_event_id(ev_pg_abort) == 1

            # Lost COMMIT via `state.transact` on BOTH Memory and Postgres (HTTP + WebSocket):
            real_transact = state.transact
            ev_http_lc = str(uuid.uuid4())
            drop_http_lc = True

            async def _lost_commit_http_tx(key: str, mutate: Any) -> Any:
                nonlocal drop_http_lc
                res = await real_transact(key, mutate)
                if key == f"device:{dev_id}" and drop_http_lc:
                    drop_http_lc = False
                    raise ConnectionError("Simulated lost COMMIT on HTTP event")
                return res

            state.transact = _lost_commit_http_tx  # type: ignore[method-assign]
            try:
                r_lc_1 = await phone._client.post(
                    f"{base_url}/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json=_notif_event_payload(ev_http_lc, 10),
                )
                assert r_lc_1.status_code == 500
            finally:
                state.transact = real_transact  # type: ignore[method-assign]

            r_lc_2 = await phone._client.post(
                f"{base_url}/devices/{dev_id}/events",
                headers={"x-api-key": api_key},
                json=_notif_event_payload(ev_http_lc, 10),
            )
            assert r_lc_2.status_code == 200
            assert "webhooksEnqueued" not in r_lc_2.json()["data"]
            assert await _count_notifs_for_event_id(ev_http_lc) == 1

            # WebSocket `{kind:"event"}` lost COMMIT -> reconnect & replay -> 1 webhook row!
            ev_ws_lc = str(uuid.uuid4())
            drop_ws_lc = True

            async def _lost_commit_ws_tx(key: str, mutate: Any) -> Any:
                nonlocal drop_ws_lc
                res = await real_transact(key, mutate)
                if key == f"device:{dev_id}" and drop_ws_lc:
                    drop_ws_lc = False
                    raise ConnectionError("Simulated lost COMMIT on WS event")
                return res

            async with websockets.connect(
                f"{ws_url_base}/devices/{dev_id}/socket",
                additional_headers={"x-api-key": api_key},
            ) as ws1:
                await ws1.send(
                    '{"kind":"hello","capabilities":["notifications"],"health":{}}'
                )
                ready1 = strict_json_loads(
                    await asyncio.wait_for(ws1.recv(), timeout=3.0)
                )
                assert ready1["kind"] == "ready"

                state.transact = _lost_commit_ws_tx  # type: ignore[method-assign]
                try:
                    ws_frame = {
                        "kind": "event",
                        **_notif_event_payload(ev_ws_lc, 11),
                    }
                    await ws1.send(strict_json_dumps_for_test(ws_frame))
                    with pytest.raises(websockets.ConnectionClosed):
                        await asyncio.wait_for(ws1.recv(), timeout=3.0)
                finally:
                    state.transact = real_transact  # type: ignore[method-assign]

            async with websockets.connect(
                f"{ws_url_base}/devices/{dev_id}/socket",
                additional_headers={"x-api-key": api_key},
            ) as ws2:
                await ws2.send(
                    '{"kind":"hello","capabilities":["notifications"],"health":{}}'
                )
                ready2 = strict_json_loads(
                    await asyncio.wait_for(ws2.recv(), timeout=3.0)
                )
                assert ready2["kind"] == "ready"
                ws_frame = {
                    "kind": "event",
                    **_notif_event_payload(ev_ws_lc, 11),
                }
                await ws2.send(strict_json_dumps_for_test(ws_frame))
                ack_msg = strict_json_loads(
                    await asyncio.wait_for(ws2.recv(), timeout=3.0)
                )
                assert ack_msg == {"kind": "event.ack", "id": ev_ws_lc}

            assert await _count_notifs_for_event_id(ev_ws_lc) == 1

            # ── 7b. Postgres SAVEPOINT test: failed `webhook_notifications` SQL insert on Attempt 1
            # returns 200 (never rolls back event, fires on_device_event once), and Attempt 2 backfills 1 row!
            if kind == "postgres" and pool is not None:
                ev_pg_trig_http = str(uuid.uuid4())
                ev_pg_trig_ws = str(uuid.uuid4())
                async with pool.connection() as conn:
                    await conn.execute(
                        """
                        CREATE OR REPLACE FUNCTION simp_test_raise_wh_err()
                        RETURNS trigger AS $$
                        BEGIN
                            RAISE EXCEPTION 'simulated webhook_notifications trigger failure';
                        END;
                        $$ LANGUAGE plpgsql;
                        CREATE TRIGGER simp_test_fail_wh_notif
                        BEFORE INSERT ON webhook_notifications
                        FOR EACH ROW EXECUTE FUNCTION simp_test_raise_wh_err();
                        """
                    )
                try:
                    r_t1 = await phone._client.post(
                        f"{base_url}/devices/{dev_id}/events",
                        headers={"x-api-key": api_key},
                        json=_notif_event_payload(ev_pg_trig_http, 20),
                    )
                    assert r_t1.status_code == 200
                    assert await _count_notifs_for_event_id(ev_pg_trig_http) == 0

                    async with websockets.connect(
                        f"{ws_url_base}/devices/{dev_id}/socket",
                        additional_headers={"x-api-key": api_key},
                    ) as ws_trig:
                        await ws_trig.send(
                            '{"kind":"hello","capabilities":["notifications"],"health":{}}'
                        )
                        _ = await asyncio.wait_for(ws_trig.recv(), timeout=3.0)
                        await ws_trig.send(
                            strict_json_dumps_for_test(
                                {
                                    "kind": "event",
                                    **_notif_event_payload(ev_pg_trig_ws, 21),
                                }
                            )
                        )
                        ack_trig_1 = strict_json_loads(
                            await asyncio.wait_for(ws_trig.recv(), timeout=3.0)
                        )
                        assert ack_trig_1 == {
                            "kind": "event.ack",
                            "id": ev_pg_trig_ws,
                        }
                    assert await _count_notifs_for_event_id(ev_pg_trig_ws) == 0
                finally:
                    async with pool.connection() as conn:
                        await conn.execute(
                            """
                            DROP TRIGGER IF EXISTS simp_test_fail_wh_notif ON webhook_notifications;
                            DROP FUNCTION IF EXISTS simp_test_raise_wh_err();
                            """
                        )

                # Both events MUST already be durably stored & visible in GET /events!
                listed_during = await admin._client.get(
                    f"{base_url}/devices/{dev_id}/events",
                    headers={"x-server-secret": "dev-ev-secret"},
                )
                assert listed_during.status_code == 200
                listed_ids = {e["id"] for e in listed_during.json()["data"]}
                assert ev_pg_trig_http in listed_ids
                assert ev_pg_trig_ws in listed_ids

                # Replay Attempt 2 (HTTP & WS) after trigger removal -> backfills 1 row each, on_device_event still 1!
                r_t2 = await phone._client.post(
                    f"{base_url}/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json=_notif_event_payload(ev_pg_trig_http, 20),
                )
                assert r_t2.status_code == 200
                r_t3 = await phone._client.post(
                    f"{base_url}/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json=_notif_event_payload(ev_pg_trig_http, 20),
                )
                assert r_t3.status_code == 200

                async with websockets.connect(
                    f"{ws_url_base}/devices/{dev_id}/socket",
                    additional_headers={"x-api-key": api_key},
                ) as ws_trig2:
                    await ws_trig2.send(
                        '{"kind":"hello","capabilities":["notifications"],"health":{}}'
                    )
                    _ = await asyncio.wait_for(ws_trig2.recv(), timeout=3.0)
                    await ws_trig2.send(
                        strict_json_dumps_for_test(
                            {
                                "kind": "event",
                                **_notif_event_payload(ev_pg_trig_ws, 21),
                            }
                        )
                    )
                    ack_trig_2 = strict_json_loads(
                        await asyncio.wait_for(ws_trig2.recv(), timeout=3.0)
                    )
                    assert ack_trig_2 == {
                        "kind": "event.ack",
                        "id": ev_pg_trig_ws,
                    }

                assert await _count_notifs_for_event_id(ev_pg_trig_http) == 1
                assert await _count_notifs_for_event_id(ev_pg_trig_ws) == 1
                assert (
                    sum(
                        1
                        for _, ev in fired_device_events
                        if ev["id"] == ev_pg_trig_http
                    )
                    == 1
                )
                assert (
                    sum(
                        1
                        for _, ev in fired_device_events
                        if ev["id"] == ev_pg_trig_ws
                    )
                    == 1
                )

            # ── 7c. Flaky custom `WebhookStore` (on BOTH Memory and Postgres) with 2 subscriptions:
            # sub 1 succeeds on Attempt 1 while sub 2 raises; event still commits (200 / event.ack),
            # on_device_event fires once, and Attempt 2 backfills sub 2 without duplicating sub 1!
            wh_sub_2 = await gw.sender.create_webhook(
                {
                    "deliveryUrl": "https://hooks.example.test/device-events-2",
                    "signingSecret": "sec-device-events-2",
                    "events": ["notifications.posted"],
                }
            )
            fail_second_sub = True

            class _PartialFlakyWebhookStore(WebhookStore):
                def __init__(self, inner: WebhookStore) -> None:
                    self._inner = inner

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
                    await self._inner.increment_subscription_delivery_stats(
                        id, ok
                    )

                async def create_notification(
                    self, input: NewWebhookNotification
                ) -> WebhookNotification:
                    if (
                        fail_second_sub
                        and input.webhook_subscription_id == wh_sub_2.id
                    ):
                        raise RuntimeError("Flaky sub 2 write error")
                    return await self._inner.create_notification(input)

                async def list_notifications(
                    self, opts: ListNotificationsOptions | None = None
                ) -> Paginated[WebhookNotification]:
                    return await self._inner.list_notifications(opts)

                async def list_due_notifications(
                    self, limit: int
                ) -> list[WebhookNotification]:
                    return await self._inner.list_due_notifications(limit)

                async def update_notification(
                    self, id: str, patch: WebhookNotificationUpdate
                ) -> None:
                    await self._inner.update_notification(id, patch)

            flaky_events_hook: list[dict[str, Any]] = []
            flaky_stores = Stores(
                devices=stores.devices,
                sms=stores.sms,
                webhooks=_PartialFlakyWebhookStore(stores.webhooks),
            )
            gw_flaky = create_gateway(
                GatewayConfig(
                    stores=flaky_stores,
                    state=state,
                    server_secret="flaky-ev-sec",
                    fcm=FcmConfig(project_id="flaky-ev-proj", transport=_ok_fcm),
                    on_device_event=lambda _d, e: flaky_events_hook.append(
                        dict(e)
                    ),
                )
            )
            flaky_url, f_srv, f_task, f_sock = await _start_uvicorn(gw_flaky)
            try:
                ev_flaky_http = str(uuid.uuid4())
                ev_flaky_ws = str(uuid.uuid4())

                # Attempt 1 (HTTP & WS): sub 1 succeeds, sub 2 fails -> still 200 / event.ack & on_device_event fires!
                rf_1 = await phone._client.post(
                    f"{flaky_url}/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json=_notif_event_payload(ev_flaky_http, 30),
                )
                assert rf_1.status_code == 200
                assert "webhooksEnqueued" not in rf_1.json()["data"]

                flaky_ws_base = flaky_url.replace("http://", "ws://")
                async with websockets.connect(
                    f"{flaky_ws_base}/devices/{dev_id}/socket",
                    additional_headers={"x-api-key": api_key},
                ) as ws_f:
                    await ws_f.send(
                        '{"kind":"hello","capabilities":["notifications"],"health":{}}'
                    )
                    _ = await asyncio.wait_for(ws_f.recv(), timeout=3.0)
                    await ws_f.send(
                        strict_json_dumps_for_test(
                            {
                                "kind": "event",
                                **_notif_event_payload(ev_flaky_ws, 31),
                            }
                        )
                    )
                    ack_f1 = strict_json_loads(
                        await asyncio.wait_for(ws_f.recv(), timeout=3.0)
                    )
                    assert ack_f1 == {"kind": "event.ack", "id": ev_flaky_ws}

                    assert (
                        await _count_notifs_for_event_id(
                            ev_flaky_http, wh_sub.id
                        )
                        == 1
                    )
                    assert (
                        await _count_notifs_for_event_id(
                            ev_flaky_http, wh_sub_2.id
                        )
                        == 0
                    )
                    assert (
                        await _count_notifs_for_event_id(ev_flaky_ws, wh_sub.id)
                        == 1
                    )
                    assert (
                        await _count_notifs_for_event_id(
                            ev_flaky_ws, wh_sub_2.id
                        )
                        == 0
                    )
                    assert len(flaky_events_hook) == 2

                    # Attempt 2: sub 2 recovers -> replay over HTTP & WS backfills sub 2 with 0 duplicates on sub 1!
                    fail_second_sub = False
                    rf_2 = await phone._client.post(
                        f"{flaky_url}/devices/{dev_id}/events",
                        headers={"x-api-key": api_key},
                        json=_notif_event_payload(ev_flaky_http, 30),
                    )
                    assert rf_2.status_code == 200
                    await ws_f.send(
                        strict_json_dumps_for_test(
                            {
                                "kind": "event",
                                **_notif_event_payload(ev_flaky_ws, 31),
                            }
                        )
                    )
                    ack_f2 = strict_json_loads(
                        await asyncio.wait_for(ws_f.recv(), timeout=3.0)
                    )
                    assert ack_f2 == {"kind": "event.ack", "id": ev_flaky_ws}

                assert (
                    await _count_notifs_for_event_id(ev_flaky_http, wh_sub.id)
                    == 1
                )
                assert (
                    await _count_notifs_for_event_id(ev_flaky_http, wh_sub_2.id)
                    == 1
                )
                assert (
                    await _count_notifs_for_event_id(ev_flaky_ws, wh_sub.id)
                    == 1
                )
                assert (
                    await _count_notifs_for_event_id(ev_flaky_ws, wh_sub_2.id)
                    == 1
                )
                # on_device_event MUST NOT re-fire on replay!
                assert len(flaky_events_hook) == 2

                # Verify GET /events never leaks `webhooksEnqueued` or `evictedCommands`
                ev_list_resp = await admin._client.get(
                    f"{flaky_url}/devices/{dev_id}/events",
                    headers={"x-server-secret": "flaky-ev-sec"},
                )
                assert ev_list_resp.status_code == 200
                ev_rows = ev_list_resp.json()["data"]
                assert len(ev_rows) >= 4
                for row in ev_rows:
                    assert "webhooksEnqueued" not in row
                    assert "evictedCommands" not in row
                for hook_ev in flaky_events_hook:
                    assert "webhooksEnqueued" not in hook_ev
                    assert "evictedCommands" not in hook_ev

                raw_state = await state.read(
                    f"device:{dev_id}", lambda raw: dict(raw)
                )
                assert any(
                    e.get("webhooksEnqueued") is True
                    for e in (raw_state.get("events") or [])
                )
                cleaned_state = public_data(raw_state)
                assert all(
                    "webhooksEnqueued" not in e
                    for e in (cleaned_state.get("events") or [])
                )
            finally:
                await _stop_uvicorn(f_srv, f_task, f_sock)
                gw_flaky.stop()
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


def strict_json_dumps_for_test(obj: Any) -> str:
    from simp.domain import compact_json_dumps

    return compact_json_dumps(obj)


# ──────────────────────────────────────────────────────────────────────────
# Multi-Gateway Cross-Process DISPATCH_INTERRUPTED Guard & RFC 9110 Bearer
# ──────────────────────────────────────────────────────────────────────────


async def test_multi_gateway_postgres_dispatch_guard_and_case_insensitive_bearer_auth() -> None:
    import time
    import httpx
    import psycopg
    from simp import has_active_sms_dispatch, verify_server_secret
    from simp.domain import utc_now

    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool1, stores1, state1 = await open_postgres_adapter(
        db_url, min_size=1, max_size=6
    )
    pool2, stores2, state2 = await open_postgres_adapter(
        db_url, min_size=1, max_size=6
    )
    assert stores1.sms is not stores2.sms
    assert state1 is not state2
    assert isinstance(stores1.sms, PostgresSmsStore)
    assert isinstance(stores2.sms, PostgresSmsStore)

    async with pool1.connection() as conn:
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

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-multi-gw-ok")
                for _ in messages
            ],
        )

    secret = "multi-gw-rolling-secret"
    sms_events_gw1: list[tuple[str, str, str | None]] = []
    sms_events_gw2: list[tuple[str, str, str | None]] = []

    gw1 = create_gateway(
        GatewayConfig(
            stores=stores1,
            state=state1,
            server_secret=secret,
            fcm=FcmConfig(project_id="multi-gw-proj", transport=_ok_fcm),
            on_event=lambda ev, row: sms_events_gw1.append(
                (ev, row.id, row.error_code)
            ),
        )
    )
    gw2 = create_gateway(
        GatewayConfig(
            stores=stores2,
            state=state2,
            server_secret=secret,
            fcm=FcmConfig(project_id="multi-gw-proj", transport=_ok_fcm),
            on_event=lambda ev, row: sms_events_gw2.append(
                (ev, row.id, row.error_code)
            ),
        )
    )

    url1, srv1, task1, sock1 = await _start_uvicorn(gw1)
    url2, srv2, task2, sock2 = await _start_uvicorn(gw2)
    try:
        # 1. Verify RFC 9110 §11.1 case-insensitive Bearer scheme in unit + live HTTP
        assert verify_server_secret({"Authorization": f"bearer {secret}"}, secret) is True
        assert verify_server_secret({"Authorization": f"BEARER {secret}"}, secret) is True
        assert verify_server_secret({"Authorization": f"BeArEr {secret}"}, secret) is True
        assert verify_server_secret({"Authorization": "bearer "}, secret) is False
        assert verify_server_secret({"Authorization": "bearer"}, secret) is False
        assert verify_server_secret({"Authorization": f"basic {secret}"}, secret) is False

        reg = await gw1.control.register(
            {"fcmToken": "tok-multi-gw-1"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        reg_other = await gw1.control.register(
            {"fcmToken": "tok-multi-gw-2"}, list(ALL_SCOPES)
        )
        other_dev_id = reg_other.device.id

        wh_sub = await gw1.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/multi-gw",
                "signingSecret": "whsec_multi_gw",
                "events": ["message.failed", "message.sent", "message.delivered"],
            }
        )

        async with httpx.AsyncClient(timeout=15.0) as http:
            for scheme in ("bearer", "BEARER", "BeArEr", "Bearer"):
                r_stats = await http.get(
                    f"{url2}/stats",
                    headers={"Authorization": f"{scheme} {secret}"},
                )
                assert r_stats.status_code == 200

            r_bad_scheme = await http.get(
                f"{url2}/stats",
                headers={"Authorization": f"basic {secret}"},
            )
            assert r_bad_scheme.status_code == 401

            r_bare_bearer = await http.get(
                f"{url2}/stats",
                headers={"Authorization": "bearer"},
            )
            assert r_bare_bearer.status_code == 401

            r_wrong_bearer = await http.get(
                f"{url2}/stats",
                headers={"Authorization": "bearer wrong-secret"},
            )
            assert r_wrong_bearer.status_code == 401

            # Verify zero idle advisory-lock connections before dispatch
            assert stores1.sms._guard_conn is None
            assert stores1.sms._total_active_dispatches == 0
            assert await stores2.sms.has_active_dispatch(dev_id) is False

            # 2. Hold `SELECT data FROM simp_state WHERE id = %s FOR UPDATE` on
            # `device:<dev_id>` AND `device:<other_dev_id>` for 4.5s while gw1 sends
            # SMS (multiplexing 2 devices over at most 1 guard connection!) and gw2
            # repeatedly sweeps `reconcile_expired_sms` + `GET /devices/{id}/messages`.
            async with await psycopg.AsyncConnection.connect(
                db_url, autocommit=False
            ) as lock_conn:
                async with lock_conn.transaction():
                    await lock_conn.execute(
                        "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                        (f"device:{dev_id}",),
                    )
                    await lock_conn.execute(
                        "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                        (f"device:{other_dev_id}",),
                    )

                    send_task_1 = asyncio.create_task(
                        http.post(
                            f"{url1}/devices/{dev_id}/send-sms",
                            headers={"Authorization": f"bearer {secret}"},
                            json={
                                "recipients": ["+48500888001"],
                                "message": "In-flight during 4.5s stall",
                            },
                        )
                    )
                    send_task_2 = asyncio.create_task(
                        http.post(
                            f"{url1}/devices/{other_dev_id}/send-sms",
                            headers={"Authorization": f"BEARER {secret}"},
                            json={
                                "recipients": ["+48500888002"],
                                "message": "Second device multiplexed guard",
                            },
                        )
                    )

                    # Wait until both pending Sms rows are committed in `sms` table
                    stalled_sms_id: str | None = None
                    for _ in range(100):
                        page1 = await stores2.sms.list_by_device(
                            dev_id, ListSmsOptions(type="sent", page=1, limit=10)
                        )
                        page2 = await stores2.sms.list_by_device(
                            other_dev_id,
                            ListSmsOptions(type="sent", page=1, limit=10),
                        )
                        if page1.data and page2.data:
                            stalled_sms_id = page1.data[0].id
                            break
                        await asyncio.sleep(0.02)

                    assert stalled_sms_id is not None
                    # gw2's store has ZERO in-memory record of gw1's active dispatch,
                    # proving cross-process protection relies on PostgreSQL locks!
                    assert has_active_sms_dispatch(dev_id, stores2.sms) is False
                    assert await stores2.sms.has_active_dispatch(dev_id) is True
                    assert (
                        await stores2.sms.has_active_dispatch(other_dev_id)
                        is True
                    )
                    # Multiplexed advisory-lock manager holds at most 1 connection across both devices
                    assert stores1.sms._guard_conn is not None
                    assert stores1.sms._total_active_dispatches == 2
                    assert len(stores1.sms._locked_on_conn) == 2

                    stall_deadline = time.monotonic() + 4.5
                    sweep_iterations = 0
                    while time.monotonic() < stall_deadline:
                        assert not send_task_1.done()
                        await gw2.reconcile_expired_sms(dev_id)
                        msg_resp = await http.get(
                            f"{url2}/devices/{dev_id}/messages?type=sent",
                            headers={"Authorization": f"bearer {secret}"},
                        )
                        assert msg_resp.status_code == 200
                        rows_json = msg_resp.json()["data"]["data"]
                        assert len(rows_json) == 1
                        assert rows_json[0]["id"] == stalled_sms_id
                        assert rows_json[0]["status"] == "pending"
                        assert rows_json[0].get("errorCode") is None
                        sweep_iterations += 1
                        await asyncio.sleep(0.35)

                    assert sweep_iterations >= 8

                # Exiting `lock_conn.transaction()` releases the `simp_state` FOR UPDATE locks
                resp1, resp2 = await asyncio.gather(send_task_1, send_task_2)

            assert resp1.status_code == 200
            assert resp2.status_code == 200
            body1 = resp1.json()["data"]
            assert body1["smsIds"] == [stalled_sms_id]
            assert body1["fcm"]["successCount"] == 1
            assert body1["fcm"]["failureCount"] == 0

            # Guard connection MUST be immediately returned to pool1 when active dispatches hit 0
            assert stores1.sms._total_active_dispatches == 0
            assert stores1.sms._device_ref_counts == {}
            assert stores1.sms._locked_on_conn == set()
            assert stores1.sms._guard_conn is None
            assert await stores2.sms.has_active_dispatch(dev_id) is False
            assert await stores2.sms.has_active_dispatch(other_dev_id) is False

            # Zero false DISPATCH_INTERRUPTED transitions or message.failed webhooks!
            live_sms = await stores2.sms.get_by_id(stalled_sms_id)
            assert live_sms is not None
            assert live_sms.status == "pending"
            assert live_sms.error_code is None
            assert sms_events_gw1 == []
            assert sms_events_gw2 == []

            failed_wh_before = await stores2.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert failed_wh_before.meta.total == 0

            queued_deliveries = await gw2.control.pending(dev_id)
            assert len(queued_deliveries) == 1

            # 3. Immediately after an active dispatch finishes, gw2's 2s post-active
            # reconnect grace still shields in-flight reconnects; once the 2s post-active
            # grace window elapses with no live dispatch guard held, a genuinely orphaned
            # `pending` `SENT` row aged > 2s immediately reconciles to `DISPATCH_INTERRUPTED`.
            orphan_batch, orphan_rows = (
                await stores1.sms.create_batch_with_messages(
                    NewSmsBatch(
                        device_id=dev_id,
                        message="Genuine orphan after crash",
                        recipient_count=1,
                        recipient_preview="+48500888999",
                    ),
                    [
                        NewSms(
                            device_id=dev_id,
                            message="Genuine orphan after crash",
                            type="SENT",
                            recipient="+48500888999",
                            status="pending",
                            requested_at=utc_now(),
                        )
                    ],
                )
            )
            orphan_id = orphan_rows[0].id
            async with pool1.connection() as conn:
                await conn.execute(
                    """
                    UPDATE sms
                    SET created_at = NOW() - INTERVAL '3.5 seconds',
                        requested_at = NOW() - INTERVAL '3.5 seconds'
                    WHERE id = %s
                    """,
                    (orphan_id,),
                )

            await asyncio.sleep(2.05)

            r_after_orphan = await http.get(
                f"{url2}/devices/{dev_id}/messages?type=sent",
                headers={"Authorization": f"bearer {secret}"},
            )
            assert r_after_orphan.status_code == 200
            by_id = {
                m["id"]: m for m in r_after_orphan.json()["data"]["data"]
            }
            assert by_id[orphan_id]["status"] == "failed"
            assert by_id[orphan_id]["errorCode"] == "DISPATCH_INTERRUPTED"
            # Meanwhile gw1's command-backed SMS row remains `pending`!
            assert by_id[stalled_sms_id]["status"] == "pending"

            orphan_batch_after = await stores2.sms.get_batch_by_id(
                orphan_batch.id
            )
            assert (
                orphan_batch_after is not None
                and orphan_batch_after.status == "failed"
                and orphan_batch_after.failure_count == 1
            )
            failed_wh_after = await stores2.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert failed_wh_after.meta.total == 1
            assert failed_wh_after.data[0].sms_id == orphan_id

            # 4. Same-device refcount (0 -> 1 -> 2 -> 1 -> 0) + idempotent release
            rel_a = await stores1.sms.acquire_dispatch_guard(dev_id)
            first_guard_conn = stores1.sms._guard_conn
            assert first_guard_conn is not None
            assert await stores2.sms.has_active_dispatch(dev_id) is True

            rel_b = await stores1.sms.acquire_dispatch_guard(dev_id)
            assert stores1.sms._guard_conn is first_guard_conn
            assert stores1.sms._device_ref_counts[dev_id] == 2

            await rel_a()
            await rel_a()  # idempotent double-release
            assert stores1.sms._device_ref_counts[dev_id] == 1
            assert await stores2.sms.has_active_dispatch(dev_id) is True

            await rel_b()
            assert stores1.sms._guard_conn is None
            assert stores1.sms._total_active_dispatches == 0
            assert await stores2.sms.has_active_dispatch(dev_id) is False

            # 5. Locked re-verification in `filter_orphan_sms_ids`: an unlocked `read`
            # before a concurrent `simp_state` commit sees `prelim != []`, then blocks on
            # `SELECT ... FOR UPDATE` and observes the committed command (`confirmed == []`).
            late_sms_id = str(uuid.uuid4())
            async with await psycopg.AsyncConnection.connect(
                db_url, autocommit=False
            ) as tx_conn:
                async with tx_conn.transaction():
                    cur = await tx_conn.execute(
                        "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                        (f"device:{dev_id}",),
                    )
                    row = await cur.fetchone()
                    assert row is not None
                    mutated = dict(row[0])
                    cmds = list(mutated.get("commands") or [])
                    cmds.append(
                        {
                            "version": 1,
                            "id": str(uuid.uuid4()),
                            "deviceId": dev_id,
                            "type": "sms.send",
                            "scope": "sms",
                            "params": {
                                "smsId": late_sms_id,
                                "smsBatchId": body1["smsBatchId"],
                                "message": "Late commit",
                                "recipients": ["+48500888777"],
                            },
                            "idempotencyKey": f"sms:{late_sms_id}",
                            "createdAt": 1700000000000,
                            "expiresAt": 1700086400000,
                            "status": "pending",
                        }
                    )
                    mutated["commands"] = cmds
                    from psycopg.types.json import Jsonb

                    await tx_conn.execute(
                        "UPDATE simp_state SET data = %s WHERE id = %s",
                        (Jsonb(mutated), f"device:{dev_id}"),
                    )

                    filter_task = asyncio.create_task(
                        gw2.control.filter_orphan_sms_ids(
                            dev_id, [late_sms_id]
                        )
                    )
                    await asyncio.sleep(0.08)
                    assert not filter_task.done()

                # Exiting `tx_conn.transaction()` commits the command; `filter_task` unblocks
                assert await asyncio.wait_for(filter_task, timeout=3.0) == []
    finally:
        await _stop_uvicorn(srv1, task1, sock1)
        await _stop_uvicorn(srv2, task2, sock2)
        gw1.stop()
        gw2.stop()
        async with pool1.connection() as conn:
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
        await pool1.close()
        await pool2.close()


# ──────────────────────────────────────────────────────────────────────────
# Two-Phase Spillover Pages `sms_dispatched:<deviceId>:<page>` & Compaction
# ──────────────────────────────────────────────────────────────────────────


async def test_dispatched_sms_spillover_pages_and_compaction_priority(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    import time
    from simp.control import (
        DISPATCHED_L1_SPILL_THRESHOLD,
        DISPATCHED_PAGE_TTL_MS,
    )
    from simp.domain import public_data, utc_now

    _kind, stores, state, _pool = backend_env
    clock_offset_ms = [0]

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-spill-ok")
                for _ in messages
            ],
        )

    secret = "spillover-pages-secret"
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=secret,
            fcm=FcmConfig(project_id="spillover-proj", transport=_ok_fcm),
        )
    )
    gw.control._now = lambda: int(time.time() * 1000) + clock_offset_ms[0]  # type: ignore[assignment]
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-spillover"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        api_key = reg.api_key

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/spillover",
                "signingSecret": "whsec_spillover",
                "events": ["message.failed", "message.sent"],
            }
        )

        # 1. Publish 50 initial device events
        expected_event_ids: list[str] = []
        for idx in range(50):
            ev_id = str(uuid.uuid4())
            expected_event_ids.append(ev_id)
            await gw.control.event(
                dev_id,
                {
                    "id": ev_id,
                    "type": "notifications.posted",
                    "data": {
                        "key": f"notif-pre-{idx}",
                        "packageName": "com.example.spill",
                        "postTime": 1_700_000_000_000 + idx,
                    },
                },
            )

        # 2. Send 5 SMS whose commands complete (`succeeded`) while carrier `sms-status` is delayed
        initial_send = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": [f"+4851100000{i}" for i in range(5)],
                "message": "Delayed carrier callback SMS",
            }
        )
        initial_5_sms_ids = list(initial_send.sms_ids)
        assert len(initial_5_sms_ids) == 5
        assert initial_send.fcm.success_count == 5

        # Immediate atomic L1 recording: all 5 smsIds are already in `dispatchedSmsIds` before completion
        l1_after_submit = await state.read(
            f"device:{dev_id}",
            lambda raw: list(raw.get("dispatchedSmsIds") or []),
        )
        assert set(initial_5_sms_ids).issubset(set(l1_after_submit))

        for resp_item in initial_send.fcm.responses:
            assert resp_item.message_id is not None
            await gw.control.complete(
                dev_id,
                {"commandId": resp_item.message_id, "status": "succeeded"},
            )

        # 3. Send & complete 2,300 additional SMS in bulk batches of up to 250 (9 x 250 + 1 x 50).
        # Also inject a one-time transient error on the first `sms_dispatched:` page write
        # to verify a spill glitch never fails an already-committed send and recovers cleanly!
        real_transact = state.transact
        fail_spill_write_once = True

        async def _glitch_once_spill_tx(
            key: str, mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            nonlocal fail_spill_write_once
            if key.startswith(f"sms_dispatched:{dev_id}:") and fail_spill_write_once:
                fail_spill_write_once = False
                raise ConnectionError("Transient spill page write glitch")
            return await real_transact(key, mutate)

        state.transact = _glitch_once_spill_tx  # type: ignore[method-assign]
        try:
            batch_sizes = [250] * 9 + [50]
            assert sum(batch_sizes) == 2300
            for b_idx, b_size in enumerate(batch_sizes):
                bulk_res = await gw.sender.send_sms(
                    {
                        "deviceId": dev_id,
                        "recipients": [
                            f"+4862{b_idx:02d}{i:04d}" for i in range(b_size)
                        ],
                        "message": f"High-volume batch {b_idx}",
                    }
                )
                assert bulk_res.fcm.success_count == b_size
                for resp_item in bulk_res.fcm.responses:
                    assert resp_item.message_id is not None
                    await gw.control.complete(
                        dev_id,
                        {
                            "commandId": resp_item.message_id,
                            "status": "succeeded",
                        },
                    )
        finally:
            state.transact = real_transact  # type: ignore[method-assign]

        assert fail_spill_write_once is False

        # 4. Publish 20 more device events (50 + 20 = 70 total)
        for idx in range(50, 70):
            ev_id = str(uuid.uuid4())
            expected_event_ids.append(ev_id)
            await gw.control.event(
                dev_id,
                {
                    "id": ev_id,
                    "type": "notifications.posted",
                    "data": {
                        "key": f"notif-post-{idx}",
                        "packageName": "com.example.spill",
                        "postTime": 1_700_000_000_000 + idx,
                    },
                },
            )

        # 5. Submit & complete 10 `data.apps.list` commands
        apps_cmd_ids: list[str] = []
        for idx in range(10):
            cmd = await gw.control.submit(
                dev_id,
                {
                    "type": "data.apps.list",
                    "params": {"includeSystem": False, "limit": 20},
                    "idempotencyKey": f"apps-list-after-2300-{idx}",
                },
            )
            apps_cmd_ids.append(cmd["id"])
            await gw.control.complete(
                dev_id,
                {
                    "commandId": cmd["id"],
                    "status": "succeeded",
                    "result": {
                        "apps": [
                            {
                                "packageName": f"com.example.app{idx}",
                                "label": f"App {idx}",
                            }
                        ]
                    },
                },
            )

        # Verify spillover page invariants & private field hygiene on `device:<dev_id>`
        raw_device_state = await state.read(
            f"device:{dev_id}", lambda raw: dict(raw)
        )
        l1_ids = list(raw_device_state.get("dispatchedSmsIds") or [])
        pages_meta = list(raw_device_state.get("dispatchedSmsPages") or [])
        evicted_cmds = list(raw_device_state.get("evictedCommands") or [])
        assert len(l1_ids) < DISPATCHED_L1_SPILL_THRESHOLD
        assert len(pages_meta) == 15  # 2,305 total -> 15 pages x 150 = 2,250 spilled + 55 in L1
        assert len(l1_ids) == 55
        assert len(evicted_cmds) <= 300
        # Initial 5 SMS IDs must have spilled out of L1 into page 1
        assert set(initial_5_sms_ids).isdisjoint(set(l1_ids))
        page_1_ids = await state.read(
            f"sms_dispatched:{dev_id}:{pages_meta[0]['page']}",
            lambda p: list(p.get("ids") or []),
        )
        assert len(page_1_ids) == 150
        assert set(initial_5_sms_ids).issubset(set(page_1_ids))

        sanitized = public_data(raw_device_state)
        assert "dispatchedSmsIds" not in sanitized
        assert "dispatchedSmsPages" not in sanitized
        assert "dispatchedSmsNextPage" not in sanitized
        assert "evictedCommands" not in sanitized

        # `recover_committed_sms_commands` must also find spilled IDs in `dispatchedSmsPages`
        recovered_spilled = await gw.control.recover_committed_sms_commands(
            dev_id, initial_5_sms_ids
        )
        assert set(recovered_spilled.keys()) == set(initial_5_sms_ids)

        # 6. Insert 1 genuinely uncommitted `pending` `SENT` orphan row
        orphan_batch = await stores.sms.create_batch(
            NewSmsBatch(
                device_id=dev_id,
                message="Uncommitted orphan SMS",
                recipient_count=1,
                recipient_preview="+48599999999",
            )
        )
        orphan_row = await stores.sms.create(
            NewSms(
                device_id=dev_id,
                sms_batch_id=orphan_batch.id,
                message="Uncommitted orphan SMS",
                type="SENT",
                recipient="+48599999999",
                status="pending",
                requested_at=utc_now(),
            )
        )
        orphan_id = orphan_row.id

        # Advance logical clock by 25 hours (well past 2s orphan grace AND matching the 25h
        # phone status-retry horizon within the 72h spillover page TTL!)
        clock_offset_ms[0] = 25 * 3600 * 1000
        assert clock_offset_ms[0] < DISPATCHED_PAGE_TTL_MS

        # 7. Trigger `reconcile_expired_sms` AND `GET /devices/{id}/messages`
        await gw.reconcile_expired_sms(dev_id)

        async with AsyncSimpClient(
            base_url, server_secret=secret
        ) as admin, AsyncSimpClient(base_url, api_key=api_key) as phone:
            msg_resp = await admin._client.get(
                f"{base_url}/devices/{dev_id}/messages?type=sent&page=1&limit=20",
                headers={"x-server-secret": secret},
            )
            assert msg_resp.status_code == 200

            # Assert the genuine uncommitted orphan aged > 2s IS marked `failed / DISPATCH_INTERRUPTED`
            orphan_after = await stores.sms.get_by_id(orphan_id)
            assert orphan_after is not None
            assert orphan_after.status == "failed"
            assert orphan_after.error_code == "DISPATCH_INTERRUPTED"
            orphan_batch_after = await stores.sms.get_batch_by_id(
                orphan_batch.id
            )
            assert (
                orphan_batch_after is not None
                and orphan_batch_after.status == "failed"
            )

            # Assert 0 of 5 initial sent SMS are marked `failed / DISPATCH_INTERRUPTED`
            for sid in initial_5_sms_ids:
                row = await stores.sms.get_by_id(sid)
                assert row is not None
                assert row.status == "pending", (
                    f"Initial SMS {sid} was falsely marked {row.status} ({row.error_code})"
                )
                assert row.error_code is None

            failed_notifs = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.failed"
                )
            )
            assert failed_notifs.meta.total == 1
            assert failed_notifs.data[0].sms_id == orphan_id

            # Later `PATCH /devices/{id}/sms-status` (`status: "SENT"`) transitions all 5 to `sent`!
            sent_ts_ms = gw.control._now()
            for sid in initial_5_sms_ids:
                patch_res = await phone._client.patch(
                    f"{base_url}/devices/{dev_id}/sms-status",
                    headers={"x-api-key": api_key},
                    json={
                        "smsId": sid,
                        "smsBatchId": initial_send.sms_batch_id,
                        "status": "SENT",
                        "sentAtInMillis": sent_ts_ms,
                    },
                )
                assert patch_res.status_code == 200

            for sid in initial_5_sms_ids:
                row = await stores.sms.get_by_id(sid)
                assert row is not None
                assert row.status == "sent"
                assert row.sent_at is not None
                assert row.error_code is None

            initial_batch_after = await stores.sms.get_batch_by_id(
                initial_send.sms_batch_id
            )
            assert (
                initial_batch_after is not None
                and initial_batch_after.status != "failed"
                and initial_batch_after.failure_count == 0
            )
            sent_notifs = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id, event="message.sent"
                )
            )
            assert sent_notifs.meta.total == 5

            # Assert ALL 70 device events (50 + 20) remain readable!
            events_resp = await admin._client.get(
                f"{base_url}/devices/{dev_id}/events?after=0",
                headers={"x-server-secret": secret},
            )
            assert events_resp.status_code == 200
            events_data = events_resp.json()["data"]
            assert len(events_data) == 70
            assert [e["id"] for e in events_data] == expected_event_ids
            assert [e["sequence"] for e in events_data] == list(range(1, 71))

            # Assert ALL 10 completed `data.apps.list` commands remain readable!
            for idx, cid in enumerate(apps_cmd_ids):
                cmd_resp = await admin._client.get(
                    f"{base_url}/devices/{dev_id}/commands/{cid}",
                    headers={"x-server-secret": secret},
                )
                assert cmd_resp.status_code == 200
                cmd_body = cmd_resp.json()["data"]
                assert cmd_body["id"] == cid
                assert cmd_body["type"] == "data.apps.list"
                assert cmd_body["status"] == "succeeded"
                assert (
                    cmd_body["result"]["apps"][0]["packageName"]
                    == f"com.example.app{idx}"
                )

            # Also verify expired `evictedCommands` (`expiresAt <= now_ms`) were pruned on tx
            # after the +25h clock advance, >700 KB trims metadata (`evictedCommands` -> 100,
            # `dispatchedSmsPages` -> 500, `expiredSmsBacklog` -> 500) BEFORE commands/events,
            # and ALL seeded `dispatchedSmsIds` spill durably with 0 IDs lost:
            seeded_dispatched_ids = [str(uuid.uuid4()) for _ in range(1500)]
            await state.transact(
                f"device:{dev_id}",
                lambda raw: raw.update(
                    {
                        "evictedCommands": [
                            {
                                "id": str(uuid.uuid4()),
                                "idempotencyKey": f"bloated-ev-{i}",
                                "type": "signals.status",
                                "scope": "signals",
                                "paramsHash": "a" * 64,
                                "createdAt": sent_ts_ms,
                                "expiresAt": (
                                    sent_ts_ms - 1000
                                    if i < 50
                                    else sent_ts_ms + 300_000
                                ),
                                "status": "succeeded",
                            }
                            for i in range(300)
                        ],
                        "dispatchedSmsPages": [
                            {"page": 1000 + i, "createdAt": sent_ts_ms}
                            for i in range(700)
                        ],
                        "expiredSmsBacklog": [
                            {
                                "commandId": str(uuid.uuid4()),
                                "smsId": str(uuid.uuid4()),
                                "expiresAt": sent_ts_ms + 60_000,
                                "reason": "COMMAND_EXPIRED",
                                "errorMessage": "SMS command expired before device dispatch",
                            }
                            for _ in range(700)
                        ],
                        "dispatchedSmsIds": list(seeded_dispatched_ids),
                    }
                ),
            )
            # Queue 15 x 28KB pending commands (~425 KB) so total with bloated metadata > 700 KB,
            # while metadata trimming (`evictedCommands` -> 100, `dispatchedSmsPages` -> 500,
            # `expiredSmsBacklog` -> 500) brings state back <= 700 KB without dropping ANY of the
            # 70 events, ANY of the 10 `data.apps.list` completed commands, or ANY unspilled
            # `dispatchedSmsIds` (which then spill to `sms_dispatched:<dev_id>:<page>`)!
            big_pending_inputs = [
                {
                    "type": "sms.send",
                    "params": {
                        "smsId": str(uuid.uuid4()),
                        "smsBatchId": str(uuid.uuid4()),
                        "message": "m" * 28_000,
                        "recipients": [f"+4869900{i:04d}"],
                    },
                    "idempotencyKey": f"meta-first-700k-{i}",
                    "ttlMs": 86400000,
                }
                for i in range(15)
            ]
            meta_trim_outcomes = await gw.control.submit_batch(
                dev_id, big_pending_inputs
            )
            assert all(
                rec is not None and err is None
                for rec, err in meta_trim_outcomes
            )
            assert len(await gw.control.events(dev_id)) == 70
            for cid in apps_cmd_ids:
                still_cmd = await gw.control.command(dev_id, cid)
                assert still_cmd["status"] == "succeeded"
            after_700k_meta = await state.read(
                f"device:{dev_id}",
                lambda raw: {
                    "evicted": list(raw.get("evictedCommands") or []),
                    "backlog": list(raw.get("expiredSmsBacklog") or []),
                    "dispatched": list(raw.get("dispatchedSmsIds") or []),
                },
            )
            assert len(after_700k_meta["evicted"]) == 100
            assert all(
                e["expiresAt"] > gw.control._now()
                for e in after_700k_meta["evicted"]
            )
            assert len(after_700k_meta["backlog"]) == 500
            assert (
                len(after_700k_meta["dispatched"])
                < DISPATCHED_L1_SPILL_THRESHOLD
            )
            assert (
                await gw.control.filter_orphan_sms_ids(
                    dev_id, seeded_dispatched_ids
                )
                == []
            )
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# Critic R11 Reproduction: >700 KB Event State + 12 x 60 SMS + Idle Pool Check
# ──────────────────────────────────────────────────────────────────────────


async def test_r11_heavy_event_state_720_sms_zero_false_dispatch_interrupted_and_pool_check(
    backend_env: tuple[str, Stores, StateStore, Any],
) -> None:
    import time
    import psycopg
    from simp.control import DISPATCHED_L1_SPILL_THRESHOLD, verify_command_delivery
    from simp.domain import compact_json_dumps, utc_now
    from simp.auth import hash_api_key

    kind, stores, state, pool = backend_env
    clock_offset_ms = [0]

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-r11-ok")
                for _ in messages
            ],
        )

    secret = "r11-heavy-events-secret"
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=secret,
            fcm=FcmConfig(project_id="r11-proj", transport=_ok_fcm),
        )
    )
    gw.control._now = lambda: int(time.time() * 1000) + clock_offset_ms[0]  # type: ignore[assignment]
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        import httpx

        async with AsyncSimpClient(
            base_url, server_secret=secret
        ) as admin, httpx.AsyncClient(timeout=15.0) as anon_http:
            # 1. Enroll a device with ["sms", "notifications"] via enrollment token + POST /devices
            enroll_resp = await admin._client.post(
                f"{base_url}/enrollments",
                headers={"x-server-secret": secret},
                json={"scopes": ["sms", "notifications"]},
            )
            assert enroll_resp.status_code == 200
            enrollment_token = enroll_resp.json()["data"]["token"]

            reg_resp = await anon_http.post(
                f"{base_url}/devices",
                headers={"x-enrollment-token": enrollment_token},
                json={
                    "name": "R11 Notification Heavy Phone",
                    "fcmToken": "tok-r11-heavy",
                },
            )
            assert reg_resp.status_code == 201
            reg_body = reg_resp.json()["data"]
            dev_id = reg_body["id"]
            api_key = reg_body["apiKey"]
            api_key_hash = hash_api_key(api_key)

            wh_sub = await gw.sender.create_webhook(
                {
                    "deliveryUrl": "https://hooks.example.test/r11",
                    "signingSecret": "whsec_r11",
                    "events": ["message.failed", "message.sent"],
                }
            )

            async with AsyncSimpClient(base_url, api_key=api_key) as phone:
                # 2. Publish 500 `notifications.posted` events with 500-char `text` and 500-char `bigText`
                # plus standard notification metadata (~1.45 KB/event -> ~725 KB uncompacted > 700 KB soft limit!)
                text_500 = "T" * 500
                big_text_500 = "B" * 500
                for idx in range(500):
                    ev_resp = await phone._client.post(
                        f"{base_url}/devices/{dev_id}/events",
                        headers={"x-api-key": api_key},
                        json={
                            "id": str(uuid.uuid4()),
                            "type": "notifications.posted",
                            "data": {
                                "key": f"0|com.example.chat|{idx}|tag|10123",
                                "packageName": "com.example.chat",
                                "postTime": 1_700_000_000_000 + idx,
                                "channelId": "messages_high_importance",
                                "category": "msg",
                                "ongoing": False,
                                "clearable": True,
                                "title": f"Incoming Chat Message #{idx}",
                                "text": text_500,
                                "bigText": big_text_500,
                                "actions": [
                                    {"index": 0, "title": "Reply", "remoteInput": True},
                                    {"index": 1, "title": "Mark read", "remoteInput": False},
                                ],
                            },
                        },
                    )
                    assert ev_resp.status_code == 200

                state_bytes_after_events, events_kept = await state.read(
                    f"device:{dev_id}",
                    lambda raw: (
                        len(compact_json_dumps(raw).encode("utf-8")),
                        len(raw.get("events") or []),
                    ),
                )
                # Proves 500 events exceeded 700,000 bytes and triggered >700 KB compaction!
                assert 695_000 < state_bytes_after_events <= 700_000
                assert events_kept < 500

                # 3. Send 12 `POST /devices/{id}/send-sms` calls of 60 recipients each (720 SMS total),
                # completing all 720 commands as `succeeded` while withholding carrier `PATCH /sms-status`.
                all_720_sms_ids: list[str] = []
                sms_batch_by_id: dict[str, str] = {}
                for b_idx in range(12):
                    recipients = [
                        f"+4857{b_idx:02d}{r_idx:05d}" for r_idx in range(60)
                    ]
                    send_resp = await admin._client.post(
                        f"{base_url}/devices/{dev_id}/send-sms",
                        headers={"x-server-secret": secret},
                        json={
                            "recipients": recipients,
                            "message": f"R11 batch {b_idx} message",
                        },
                    )
                    assert send_resp.status_code == 200
                    send_data = send_resp.json()["data"]
                    batch_id = send_data["smsBatchId"]
                    batch_sms_ids = list(send_data["smsIds"])
                    assert len(batch_sms_ids) == 60
                    assert send_data["fcm"]["successCount"] == 60
                    for sid in batch_sms_ids:
                        all_720_sms_ids.append(sid)
                        sms_batch_by_id[sid] = batch_id

                    deliveries = await phone.pending_commands(dev_id)
                    assert len(deliveries) == 60
                    for d in deliveries:
                        env = verify_command_delivery(d, api_key_hash)
                        res_resp = await phone._client.post(
                            f"{base_url}/devices/{dev_id}/results",
                            headers={"x-api-key": api_key},
                            json={
                                "commandId": env["id"],
                                "status": "succeeded",
                            },
                        )
                        assert res_resp.status_code == 200

                assert len(all_720_sms_ids) == 720
                assert len(set(all_720_sms_ids)) == 720

                # Confirm spillover pages absorbed earlier batches and 0 of 720 IDs are considered orphans
                l1_len, page_count = await state.read(
                    f"device:{dev_id}",
                    lambda raw: (
                        len(raw.get("dispatchedSmsIds") or []),
                        len(raw.get("dispatchedSmsPages") or []),
                    ),
                )
                assert l1_len < DISPATCHED_L1_SPILL_THRESHOLD
                assert page_count == 4  # 4 x 150 = 600 spilled + 120 in L1 = 720
                assert (
                    await gw.control.filter_orphan_sms_ids(
                        dev_id, all_720_sms_ids
                    )
                    == []
                )

                # 4. Insert 1 genuinely uncommitted `pending` `SENT` orphan row and age all 721 rows > 2s
                orphan_batch = await stores.sms.create_batch(
                    NewSmsBatch(
                        device_id=dev_id,
                        message="R11 genuine uncommitted orphan",
                        recipient_count=1,
                        recipient_preview="+48599888777",
                    )
                )
                orphan_row = await stores.sms.create(
                    NewSms(
                        device_id=dev_id,
                        sms_batch_id=orphan_batch.id,
                        message="R11 genuine uncommitted orphan",
                        type="SENT",
                        recipient="+48599888777",
                        status="pending",
                        requested_at=utc_now(),
                    )
                )
                orphan_id = orphan_row.id

                clock_offset_ms[0] = 15_000
                await gw.reconcile_expired_sms(dev_id)

                # On PostgreSQL, also terminate ALL idle pooled connections via `pg_terminate_backend`
                # right before `GET /devices/{id}/messages` to verify `check=AsyncConnectionPool.check_connection`
                # transparently replaces killed idle connections without returning HTTP 500!
                if kind == "postgres" and pool is not None:
                    db_url = os.environ.get(
                        "SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL
                    )
                    async with await psycopg.AsyncConnection.connect(
                        db_url, autocommit=True
                    ) as killer_conn:
                        cur = await killer_conn.execute(
                            """
                            SELECT pg_terminate_backend(pid)
                            FROM pg_stat_activity
                            WHERE datname = current_database()
                              AND pid <> pg_backend_pid()
                              AND state = 'idle'
                            """
                        )
                        terminated_rows = await cur.fetchall()
                        assert len(terminated_rows) >= 1

                msgs_resp = await admin._client.get(
                    f"{base_url}/devices/{dev_id}/messages?type=sent&page=1&limit=100",
                    headers={"x-server-secret": secret},
                )
                assert msgs_resp.status_code == 200

                # 5. Assert 0 of 720 executed SMS are marked `failed`, while the 1 genuine orphan IS `DISPATCH_INTERRUPTED`!
                orphan_after = await stores.sms.get_by_id(orphan_id)
                assert orphan_after is not None
                assert orphan_after.status == "failed"
                assert orphan_after.error_code == "DISPATCH_INTERRUPTED"

                failed_executed: list[tuple[str, str, str | None]] = []
                for sid in all_720_sms_ids:
                    row = await stores.sms.get_by_id(sid)
                    assert row is not None
                    if row.status != "pending" or row.error_code is not None:
                        failed_executed.append(
                            (sid, row.status, row.error_code)
                        )
                assert failed_executed == [], (
                    f"Expected 0 of 720 executed SMS to fail, got {len(failed_executed)}: {failed_executed[:5]}"
                )

                failed_notifs = await stores.webhooks.list_notifications(
                    ListNotificationsOptions(
                        webhook_subscription_id=wh_sub.id,
                        event="message.failed",
                    )
                )
                assert failed_notifs.meta.total == 1
                assert failed_notifs.data[0].sms_id == orphan_id

                # Delayed carrier `PATCH /devices/{id}/sms-status` transitions all 720 to `sent`!
                sent_at_ms = gw.control._now()
                for chunk_start in range(0, len(all_720_sms_ids), 30):
                    chunk_ids = all_720_sms_ids[chunk_start : chunk_start + 30]
                    patch_resps = await asyncio.gather(
                        *(
                            phone._client.patch(
                                f"{base_url}/devices/{dev_id}/sms-status",
                                headers={"x-api-key": api_key},
                                json={
                                    "smsId": sid,
                                    "smsBatchId": sms_batch_by_id[sid],
                                    "status": "SENT",
                                    "sentAtInMillis": sent_at_ms,
                                },
                            )
                            for sid in chunk_ids
                        )
                    )
                    assert all(r.status_code == 200 for r in patch_resps)

                for sid in all_720_sms_ids:
                    row = await stores.sms.get_by_id(sid)
                    assert row is not None
                    assert row.status == "sent"
                    assert row.error_code is None

                # 6. Also verify `event_with_status` AND `mark_expired_sms_reconciled` drain an L1 backlog >= 200
                extra_event_spill_ids = [str(uuid.uuid4()) for _ in range(260)]
                await state.transact(
                    f"device:{dev_id}",
                    lambda raw: raw.update(
                        {
                            "dispatchedSmsIds": [
                                *(raw.get("dispatchedSmsIds") or []),
                                *extra_event_spill_ids,
                            ],
                        }
                    ),
                )
                ev_drain_resp = await phone._client.post(
                    f"{base_url}/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json={
                        "id": str(uuid.uuid4()),
                        "type": "notifications.posted",
                        "data": {
                            "key": "0|com.example.chat|9999|tag|10123",
                            "packageName": "com.example.chat",
                            "postTime": 1_700_000_099_999,
                            "text": text_500,
                            "bigText": big_text_500,
                        },
                    },
                )
                assert ev_drain_resp.status_code == 200
                assert (
                    await state.read(
                        f"device:{dev_id}",
                        lambda raw: len(raw.get("dispatchedSmsIds") or []),
                    )
                    < DISPATCHED_L1_SPILL_THRESHOLD
                )
                assert (
                    await gw.control.filter_orphan_sms_ids(
                        dev_id, extra_event_spill_ids
                    )
                    == []
                )

                extra_reconcile_spill_ids = [
                    str(uuid.uuid4()) for _ in range(260)
                ]
                dummy_reconcile_cmd_id = str(uuid.uuid4())
                await state.transact(
                    f"device:{dev_id}",
                    lambda raw: raw.update(
                        {
                            "dispatchedSmsIds": [
                                *(raw.get("dispatchedSmsIds") or []),
                                *extra_reconcile_spill_ids,
                            ],
                            "expiredSmsBacklog": [
                                {
                                    "commandId": dummy_reconcile_cmd_id,
                                    "smsId": str(uuid.uuid4()),
                                    "expiresAt": 1,
                                    "reason": "COMMAND_EXPIRED",
                                    "errorMessage": "expired",
                                }
                            ],
                        }
                    ),
                )
                await gw.control.mark_expired_sms_reconciled(
                    dev_id, [dummy_reconcile_cmd_id]
                )
                assert (
                    await state.read(
                        f"device:{dev_id}",
                        lambda raw: len(raw.get("dispatchedSmsIds") or []),
                    )
                    < DISPATCHED_L1_SPILL_THRESHOLD
                )
                assert (
                    await gw.control.filter_orphan_sms_ids(
                        dev_id, extra_reconcile_spill_ids
                    )
                    == []
                )
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()
