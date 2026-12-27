from __future__ import annotations

import asyncio
import base64
from collections.abc import AsyncIterator
import os
import uuid

import pytest

from simp import (
    ALL_SCOPES,
    ControlPlane,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    GatewayConfig,
    HttpError,
    create_gateway,
)
from simp.abstractions import (
    DeviceUpdate,
    ListNotificationsOptions,
    ListSmsOptions,
    NewDevice,
    NewMedia,
    NewWebhookSubscription,
    WebhookNotificationUpdate,
    WebhookSubscriptionUpdate,
)
from simp.adapters.postgres import (
    PostgresStateStore,
    PostgresStores,
    open_postgres_adapter,
)

DEFAULT_PG_URL = "postgresql://simp:simp@127.0.0.1:55439/simp_py_test"


@pytest.fixture
async def pg_env() -> AsyncIterator[tuple[PostgresStores, PostgresStateStore]]:
    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, state = await open_postgres_adapter(db_url, min_size=1, max_size=8)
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
        yield stores, state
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


async def test_postgres_stores_devices_sms_mms_media_and_webhooks(
    pg_env: tuple[PostgresStores, PostgresStateStore],
) -> None:
    stores, _state = pg_env

    # Non-UUID lookups return None without throwing PostgreSQL InvalidTextRepresentation
    assert await stores.devices.get_by_id("not-a-uuid") is None
    assert await stores.sms.get_by_id("not-a-uuid") is None
    assert await stores.webhooks.get_subscription("not-a-uuid") is None

    dev = await stores.devices.create(
        NewDevice(
            enabled=True,
            fcm_token="pg-fcm-1",
            api_key_hash="a" * 64,
            brand="Google",
            model="Pixel 9",
            sim_card_count=2,
        )
    )
    assert (await stores.devices.get_by_id(dev.id.upper())) == dev
    assert (await stores.devices.get_by_api_key_hash("a" * 64)) == dev

    # Partial update: UNSET leaves brand untouched, explicit None clears model and api_key_hash
    updated = await stores.devices.update(
        dev.id, DeviceUpdate(model=None, api_key_hash=None, enabled=False)
    )
    assert updated is not None
    assert updated.brand == "Google"
    assert updated.model is None
    assert updated.api_key_hash is None
    assert updated.enabled is False

    # Concurrent atomic counter increments
    await asyncio.gather(
        *(stores.devices.increment_sent_count(dev.id, 2) for _ in range(10)),
        *(stores.devices.increment_received_count(dev.id, 1) for _ in range(7)),
    )
    totals = await stores.devices.totals()
    assert totals.total_sent == 20
    assert totals.total_received == 7
    assert totals.total_devices == 1

    # Re-enable fresh device for full Sender + ControlPlane over Postgres
    async def _ok_fcm(
        messages: list[dict[str, object]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="pg-msg")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=_state,
            server_secret="pg-secret",
            fcm=FcmConfig(project_id="pg-test", transport=_ok_fcm),
        )
    )
    try:
        reg = await gw.control.register(
            {"fcmToken": "pg-fcm-2", "os": "Android", "osVersion": "14"},
            list(ALL_SCOPES),
        )
        active_id = reg.device.id

        # Webhook subscription matching array column `events` via `%s = ANY(events)`
        sub = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["message.received", "signals.status"],
                delivery_url="https://example.test/pg-hook",
                signing_secret="pg-hook-secret-1234",
            )
        )
        matching = await stores.webhooks.list_active_subscriptions_for_event(
            "signals.status"
        )
        assert [s.id for s in matching] == [sub.id]
        assert (
            await stores.webhooks.list_active_subscriptions_for_event("voice.call")
            == []
        )

        # MMS binary bytea media storage & retrieval
        raw_jpeg = bytes(range(256)) * 64
        b64_jpeg = base64.b64encode(raw_jpeg).decode("ascii")
        send_res = await gw.sender.send_sms(
            {
                "deviceId": active_id,
                "recipients": ["+48123123123", "+48456456456"],
                "message": "Postgres MMS",
                "subject": "PG Subject",
                "simNumber": 1,
                "attachments": [
                    {
                        "contentType": "image/jpeg",
                        "name": "sample.jpg",
                        "data": b64_jpeg,
                    }
                ],
            }
        )
        assert len(send_res.sms_ids) == 2

        # Verify durable mms.send commands were persisted in Postgres `simp_state`
        pend_cmds = await gw.control.pending(active_id)
        assert len(pend_cmds) == 2

        sms_row = await gw.sender.get_sms(active_id, send_res.sms_ids[0])
        assert sms_row.subject == "PG Subject"
        assert sms_row.metadata == {"simNumber": 1}
        assert sms_row.attachments is not None
        media_wire = await gw.sender.get_media(
            active_id, sms_row.attachments[0].id
        )
        assert base64.b64decode(media_wire.data) == raw_jpeg

        # Inbound SMS + pagination + due webhook notifications
        inbound = await gw.sender.receive_sms(
            {
                "deviceId": active_id,
                "sender": "+48999000111",
                "message": "Inbound PG",
                "receivedAtInMillis": 0,
            }
        )
        assert inbound.received_at is not None and inbound.received_at.year == 1970

        sent_page = await stores.sms.list_by_device(
            active_id, ListSmsOptions(type="sent", page=1, limit=10)
        )
        recv_page = await stores.sms.list_by_device(
            active_id, ListSmsOptions(type="received", page=1, limit=10)
        )
        assert sent_page.meta.total == 2
        assert recv_page.meta.total == 1

        # Device event stored in `simp_state` fans out to Postgres `webhook_notifications`
        await gw.control.event(
            active_id,
            {
                "id": str(uuid.uuid4()),
                "type": "signals.status",
                "data": {
                    "collectedAt": 12345,
                    "reason": "initial",
                    "battery": {"level": 99},
                    "network": {"connected": True},
                    "sims": [],
                },
            },
        )
        due = await stores.webhooks.list_due_notifications(10)
        assert len(due) == 2  # 1 message.received + 1 signals.status

        await stores.webhooks.increment_subscription_delivery_stats(sub.id, True)
        await stores.webhooks.increment_subscription_delivery_stats(sub.id, False)
        sub_after = await stores.webhooks.get_subscription(sub.id)
        assert sub_after is not None
        assert sub_after.delivery_attempt_count == 2
        assert sub_after.successful_delivery_count == 1
        assert sub_after.delivery_failure_count == 1

        await stores.webhooks.update_notification(
            due[0].id, WebhookNotificationUpdate(next_delivery_attempt_at=None)
        )
        notif_page = await stores.webhooks.list_notifications(
            ListNotificationsOptions(webhook_subscription_id=sub.id)
        )
        assert notif_page.meta.total == 2

        await stores.webhooks.update_subscription(
            sub.id, WebhookSubscriptionUpdate(is_active=False)
        )
        assert (
            await stores.webhooks.list_active_subscriptions_for_event(
                "signals.status"
            )
            == []
        )

        # Direct save_media check
        att = await stores.sms.save_media(
            NewMedia(
                device_id=active_id,
                content_type="application/pdf",
                name="doc.pdf",
                data=b"%PDF-1.7",
            )
        )
        stored_pdf = await stores.sms.get_media(att.id)
        assert stored_pdf is not None and stored_pdf.data == b"%PDF-1.7"
    finally:
        gw.stop()


async def test_postgres_state_store_row_locking_concurrency_and_rollback(
    pg_env: tuple[PostgresStores, PostgresStateStore],
) -> None:
    stores, state = pg_env

    # 20 concurrent transactions on the same row key must serialize losslessly via SELECT ... FOR UPDATE
    def _inc(s: dict[str, int]) -> int:
        nxt = s.get("counter", 0) + 1
        s["counter"] = nxt
        return nxt

    results = await asyncio.gather(
        *(state.transact("lock-test-key", _inc) for _ in range(20))
    )
    assert sorted(results) == list(range(1, 21))
    assert await state.read("lock-test-key", lambda s: s.get("counter")) == 20

    # Exception inside mutate rolls back cleanly without persisting partial mutation
    def _boom(s: dict[str, int]) -> None:
        s["counter"] = 9999
        raise HttpError(409, "Abort mutation")

    with pytest.raises(HttpError):
        await state.transact("lock-test-key", _boom)

    assert await state.read("lock-test-key", lambda s: s.get("counter")) == 20

    # Concurrent idempotent command submissions against Postgres ControlPlane create exactly 1 command
    cp = ControlPlane(stores.devices, state)
    reg = await cp.register({"fcmToken": "pg-idem"}, ["ui"])
    dev_id = reg.device.id
    submissions = await asyncio.gather(
        *(
            cp.submit(
                dev_id,
                {
                    "type": "ui.global",
                    "params": {"action": "home"},
                    "idempotencyKey": "pg-concurrent-once",
                },
            )
            for _ in range(12)
        )
    )
    assert len({c["id"] for c in submissions}) == 1
    assert len(await cp.pending(dev_id)) == 1


async def test_postgres_gateway_rejects_nonstandard_json_nan_infinity_400(
    pg_env: tuple[PostgresStores, PostgresStateStore],
) -> None:
    stores, state = pg_env

    async def _ok_fcm(
        messages: list[dict[str, object]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="pg-msg")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="pg-secret",
            fcm=FcmConfig(project_id="pg-test", transport=_ok_fcm),
        )
    )
    try:
        reg = await gw.control.register({"fcmToken": "pg-nan"}, ["ui"])
        dev_id = reg.device.id
        api_key = reg.api_key
        cmd = await gw.control.submit(
            dev_id,
            {"type": "ui.tree", "params": {}, "idempotencyKey": "pg-nan-cmd"},
        )

        for bad_literal in ("NaN", "Infinity", "-Infinity"):
            raw_body = (
                f'{{"commandId":"{cmd["id"]}","status":"succeeded","result":{{"x":{bad_literal}}}}}'
            ).encode("utf-8")
            sent_messages: list[dict[str, object]] = []
            req_delivered = False

            async def _receive() -> dict[str, object]:
                nonlocal req_delivered
                if not req_delivered:
                    req_delivered = True
                    return {
                        "type": "http.request",
                        "body": raw_body,
                        "more_body": False,
                    }
                return {"type": "http.disconnect"}

            async def _send(msg: dict[str, object]) -> None:
                sent_messages.append(msg)

            scope = {
                "type": "http",
                "asgi": {"version": "3.0"},
                "http_version": "1.1",
                "method": "POST",
                "path": f"/devices/{dev_id}/results",
                "query_string": b"",
                "headers": [
                    (b"x-api-key", api_key.encode("ascii")),
                    (b"content-type", b"application/json"),
                    (b"content-length", str(len(raw_body)).encode("ascii")),
                ],
            }
            await gw(scope, _receive, _send)
            assert sent_messages[0]["status"] == 400

        # Command in Postgres simp_state remains pending and healthy
        still_pending = await gw.control.command(dev_id, cmd["id"])
        assert still_pending["status"] == "pending"
    finally:
        gw.stop()
