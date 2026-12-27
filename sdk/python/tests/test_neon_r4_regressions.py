from __future__ import annotations

import asyncio
from datetime import datetime, timezone
import os
import socket
from typing import Any

import httpx
import pytest
import uvicorn

from simp import (
    ALL_SCOPES,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    HttpError,
    MemoryStateStore,
    MemoryStores,
    SenderConfig,
    Stores,
    UpdateDeviceInput,
    create_gateway,
    create_sender,
    revoke_device,
)
from simp.abstractions import DeviceStore, DeviceUpdate, NewDevice, StatsTotals
from simp.adapters.postgres import open_postgres_adapter
from simp.domain import Device


async def _start_asgi_server(
    app: Any,
) -> tuple[str, uvicorn.Server, asyncio.Task[None]]:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.listen(128)
    sock.setblocking(False)

    config = uvicorn.Config(
        app=app,
        host="127.0.0.1",
        port=port,
        log_level="critical",
        ws="websockets-sansio",
    )
    server = uvicorn.Server(config)
    task = asyncio.create_task(server.serve(sockets=[sock]))
    while not server.started:
        await asyncio.sleep(0.01)
    return f"http://127.0.0.1:{port}", server, task


async def _stop_asgi_server(
    server: uvicorn.Server, task: asyncio.Task[None]
) -> None:
    server.should_exit = True
    await asyncio.wait_for(task, timeout=5.0)


async def _ok_fcm(
    messages: list[dict[str, Any]], _dev_id: str | None = None
) -> FcmSendResponse:
    return FcmSendResponse(
        success_count=len(messages),
        failure_count=0,
        responses=[
            FcmSingleResponse(success=True, message_id="neon-r4-msg")
            for _ in messages
        ],
    )


class _CountingDeviceStore:
    """Delegating DeviceStore wrapper that records every `update` invocation."""

    def __init__(self, inner: DeviceStore) -> None:
        self._inner = inner
        self.update_calls: list[tuple[str, DeviceUpdate]] = []

    async def create(self, input: NewDevice) -> Device:
        return await self._inner.create(input)

    async def get_by_id(self, id: str) -> Device | None:
        return await self._inner.get_by_id(id)

    async def get_by_api_key_hash(self, api_key_hash: str) -> Device | None:
        return await self._inner.get_by_api_key_hash(api_key_hash)

    async def update(self, id: str, patch: DeviceUpdate) -> Device | None:
        self.update_calls.append((id, patch))
        return await self._inner.update(id, patch)

    async def list(self) -> list[Device]:
        return await self._inner.list()

    async def increment_sent_count(self, id: str, by: int) -> None:
        await self._inner.increment_sent_count(id, by)

    async def increment_received_count(self, id: str, by: int) -> None:
        await self._inner.increment_received_count(id, by)

    async def totals(self) -> StatsTotals:
        return await self._inner.totals()


async def test_sender_on_event_gated_on_real_transitions_unit() -> None:
    # 0 webhook subscriptions, and even with webhooks=None on Stores
    mem = MemoryStores()
    stores_no_wh = Stores(
        devices=mem.devices,
        sms=mem.sms,
        webhooks=None,  # type: ignore[arg-type]
    )
    observed: list[tuple[str, str, str | None]] = []

    sender = create_sender(
        SenderConfig(
            stores=stores_no_wh,
            server_secret="r4-unit-secret",
            fcm=FcmConfig(project_id="r4-unit", transport=_ok_fcm),
            on_event=lambda ev, row: observed.append((ev, row.id, row.status)),
        )
    )
    reg = await sender.register_device({"fcmToken": "tok-r4-unit"})
    dev_id = reg.device.id

    # 1. sent -> delivered, then duplicate delivered, late sent (no sentAt), conflicting failed
    send_res = await sender.send_sms(
        {
            "deviceId": dev_id,
            "recipients": ["+48500111001", "+48500111002", "+48500111003"],
            "message": "Transition gating test",
        }
    )
    sms_sent_deliv, sms_direct_deliv, sms_fail = send_res.sms_ids

    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_sent_deliv,
            "status": "sent",
            "sentAtInMillis": 1700000001000,
        }
    )
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_sent_deliv,
            "status": "delivered",
            "deliveredAtInMillis": 1700000002000,
        }
    )
    assert observed == [
        ("message.sent", sms_sent_deliv, "sent"),
        ("message.delivered", sms_sent_deliv, "delivered"),
    ]

    # Duplicate delivered -> no on_event
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_sent_deliv,
            "status": "delivered",
            "deliveredAtInMillis": 1700000003000,
        }
    )
    # Late sent without sentAt -> no on_event
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_sent_deliv,
            "status": "sent",
        }
    )
    # Conflicting failed after delivered -> no on_event
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_sent_deliv,
            "status": "failed",
            "failedAtInMillis": 1700000004000,
            "errorCode": "E_LATE",
        }
    )
    assert len(observed) == 2

    # 2. pending -> delivered directly, then late sent WITH sentAt backfill -> backfills sent_at without re-firing on_event
    observed.clear()
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_direct_deliv,
            "status": "delivered",
            "deliveredAtInMillis": 1700000010000,
        }
    )
    assert observed == [("message.delivered", sms_direct_deliv, "delivered")]

    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_direct_deliv,
            "status": "sent",
            "sentAtInMillis": 1700000009000,
        }
    )
    assert observed == [("message.delivered", sms_direct_deliv, "delivered")]
    row_direct = await sender.get_sms(dev_id, sms_direct_deliv)
    assert row_direct.status == "delivered"
    assert row_direct.sent_at == datetime.fromtimestamp(
        1700000009.0, tz=timezone.utc
    )

    # 3. pending -> failed, then duplicate failed, late sent, conflicting delivered -> only 1 on_event
    observed.clear()
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_fail,
            "status": "failed",
            "failedAtInMillis": 1700000020000,
            "errorCode": "NO_SIGNAL",
            "errorMessage": "Radio off",
        }
    )
    assert observed == [("message.failed", sms_fail, "failed")]

    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_fail,
            "status": "failed",
            "failedAtInMillis": 1700000021000,
        }
    )
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_fail,
            "status": "sent",
            "sentAtInMillis": 1700000019000,
        }
    )
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": sms_fail,
            "status": "delivered",
            "deliveredAtInMillis": 1700000022000,
        }
    )
    assert observed == [("message.failed", sms_fail, "failed")]


async def test_revoke_device_optional_patch_validation_and_immutability() -> None:
    stores = MemoryStores()
    counting = _CountingDeviceStore(stores.devices)
    sender = create_sender(
        SenderConfig(
            stores=Stores(devices=counting, sms=stores.sms, webhooks=stores.webhooks),
            server_secret="r4-rev-secret",
            fcm=FcmConfig(project_id="r4-rev", transport=_ok_fcm),
        )
    )
    reg = await sender.register_device(
        {
            "fcmToken": "tok-rev-1",
            "brand": "OldBrand",
            "model": "OldModel",
            "simCardCount": 1,
        }
    )
    dev_id = reg.device.id

    # Invalid patch fields are rejected before any DB write
    for bad_patch in (
        {"enabled": False, "brand": "bad\x00brand"},
        {"enabled": False, "brand": "bad\ud800surrogate"},
        {"enabled": False, "appVersionCode": 2**31},
        {"enabled": False, "simCardCount": -2**31 - 1},
        {"enabled": False, "fcmToken": ""},
    ):
        with pytest.raises(HttpError) as exc_info:
            await revoke_device(counting, dev_id, bad_patch)
        assert exc_info.value.status == 400
    assert len(counting.update_calls) == 0

    # Caller's DeviceUpdate is not mutated in place
    caller_patch = DeviceUpdate(enabled=True, brand="AtomicBrand", model=None)
    revoked = await sender.revoke_device(dev_id, caller_patch)
    assert caller_patch.enabled is True
    assert len(counting.update_calls) == 1
    assert revoked.enabled is False
    assert revoked.api_key_hash is None
    assert revoked.brand == "AtomicBrand"
    assert revoked.model is None

    # UpdateDeviceInput also works in a single update
    reg2 = await sender.register_device({"fcmToken": "tok-rev-2", "brand": "B2"})
    counting.update_calls.clear()
    revoked2 = await sender.revoke_device(
        reg2.device.id,
        UpdateDeviceInput(brand="B2-Revoked", sim_card_count=2),
    )
    assert len(counting.update_calls) == 1
    assert revoked2.enabled is False
    assert revoked2.api_key_hash is None
    assert revoked2.brand == "B2-Revoked"
    assert revoked2.sim_card_count == 2


async def _run_r4_gateway_suite(
    base_url: str,
    gw: Gateway,
    counting_devices: _CountingDeviceStore,
    secret: str,
    observed_events: list[tuple[str, str]],
) -> None:
    admin_headers = {"x-server-secret": secret}

    # Spy on _on_grants_changed to verify single teardown on admin disable
    teardown_calls: list[tuple[str, list[str]]] = []
    orig_grants_changed = gw._on_grants_changed

    def _spy_grants_changed(device_id: str, grants: list[str]) -> None:
        teardown_calls.append((device_id, list(grants)))
        orig_grants_changed(device_id, grants)

    gw._on_grants_changed = _spy_grants_changed  # type: ignore[method-assign]

    async with httpx.AsyncClient(base_url=base_url) as client:
        # ── 1. on_event gating over HTTP with 0 webhook subscriptions ──
        r_dev = await client.post(
            "/devices",
            headers=admin_headers,
            json={
                "fcmToken": "tok-r4-gw",
                "brand": "InitialBrand",
                "model": "InitialModel",
                "simCardCount": 1,
            },
        )
        assert r_dev.status_code == 201, r_dev.text
        dev_id = r_dev.json()["data"]["id"]
        api_key = r_dev.json()["data"]["apiKey"]
        dev_headers = {"x-api-key": api_key}

        r_grant = await client.patch(
            f"/devices/{dev_id}/capabilities",
            headers=admin_headers,
            json={"scopes": list(ALL_SCOPES)},
        )
        assert r_grant.status_code == 200, r_grant.text

        sent = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48500222001", "+48500222002"],
                "message": "Gateway R4 event gating",
            }
        )
        sms_ok, sms_err = sent.sms_ids
        observed_events.clear()

        # sent -> delivered
        for payload in (
            {"smsId": sms_ok, "status": "sent", "sentAtInMillis": 1700001001000},
            {
                "smsId": sms_ok,
                "status": "delivered",
                "deliveredAtInMillis": 1700001002000,
            },
        ):
            r = await client.patch(
                f"/devices/{dev_id}/sms-status",
                headers=dev_headers,
                json=payload,
            )
            assert r.status_code == 200, r.text
        assert observed_events == [
            ("message.sent", sms_ok),
            ("message.delivered", sms_ok),
        ]

        # duplicate delivered, late sent, conflicting failed -> no new on_event
        for payload in (
            {
                "smsId": sms_ok,
                "status": "delivered",
                "deliveredAtInMillis": 1700001003000,
            },
            {"smsId": sms_ok, "status": "sent", "sentAtInMillis": 1700001000500},
            {
                "smsId": sms_ok,
                "status": "failed",
                "failedAtInMillis": 1700001004000,
            },
        ):
            r = await client.patch(
                f"/devices/{dev_id}/sms-status",
                headers=dev_headers,
                json=payload,
            )
            assert r.status_code == 200, r.text
        assert observed_events == [
            ("message.sent", sms_ok),
            ("message.delivered", sms_ok),
        ]

        # pending -> failed once, duplicate failed suppressed
        observed_events.clear()
        for payload in (
            {
                "smsId": sms_err,
                "status": "failed",
                "failedAtInMillis": 1700001010000,
                "errorCode": "ERR_NET",
            },
            {
                "smsId": sms_err,
                "status": "failed",
                "failedAtInMillis": 1700001011000,
            },
        ):
            r = await client.patch(
                f"/devices/{dev_id}/sms-status",
                headers=dev_headers,
                json=payload,
            )
            assert r.status_code == 200, r.text
        assert observed_events == [("message.failed", sms_err)]

        # ── 2. Invalid admin disable PATCH fails 400 with 0 writes & 0 teardowns ──
        counting_devices.update_calls.clear()
        teardown_calls.clear()
        r_bad = await client.patch(
            f"/devices/{dev_id}",
            headers=admin_headers,
            json={"enabled": False, "brand": "Bad\x00Brand"},
        )
        assert r_bad.status_code == 400, r_bad.text
        assert len(counting_devices.update_calls) == 0
        assert len(teardown_calls) == 0

        # ── 3. Atomic single-write admin disable with extra fields ──
        r_disable = await client.patch(
            f"/devices/{dev_id}",
            headers=admin_headers,
            json={
                "enabled": False,
                "brand": "NewBrand",
                "model": None,
                "simCardCount": 2,
            },
        )
        assert r_disable.status_code == 200, r_disable.text
        body_data = r_disable.json()["data"]
        assert body_data["enabled"] is False
        assert body_data["brand"] == "NewBrand"
        assert body_data["model"] is None
        assert body_data["simCardCount"] == 2

        # Exactly 1 DeviceStore.update and 1 _on_grants_changed teardown
        assert len(counting_devices.update_calls) == 1
        upd_id, upd_patch = counting_devices.update_calls[0]
        assert upd_id == dev_id
        assert upd_patch.enabled is False
        assert upd_patch.api_key_hash is None
        assert upd_patch.brand == "NewBrand"
        assert upd_patch.model is None
        assert upd_patch.sim_card_count == 2
        assert teardown_calls == [(dev_id, [])]

        # Persisted state verified in store: api_key_hash is None and brand updated
        stored = await counting_devices.get_by_id(dev_id)
        assert stored is not None
        assert stored.enabled is False
        assert stored.api_key_hash is None
        assert stored.brand == "NewBrand"
        assert stored.model is None
        assert stored.sim_card_count == 2

        # Revoked API key is rejected immediately, and admin re-enable returns 409
        r_revoked_get = await client.get(
            f"/devices/{dev_id}",
            headers=dev_headers,
        )
        assert r_revoked_get.status_code in (401, 403)
        r_reenable = await client.patch(
            f"/devices/{dev_id}",
            headers=admin_headers,
            json={"enabled": True},
        )
        assert r_reenable.status_code == 409

        # ── 4. Self-disable by device keeps api_key_hash intact (1 write, 1 teardown) ──
        r_dev2 = await client.post(
            "/devices",
            headers=admin_headers,
            json={"fcmToken": "tok-r4-self", "brand": "SelfInit"},
        )
        assert r_dev2.status_code == 201, r_dev2.text
        dev2_id = r_dev2.json()["data"]["id"]
        dev2_key = r_dev2.json()["data"]["apiKey"]
        counting_devices.update_calls.clear()
        teardown_calls.clear()

        r_self_pause = await client.patch(
            f"/devices/{dev2_id}",
            headers={"x-api-key": dev2_key},
            json={"enabled": False, "brand": "SelfPaused"},
        )
        assert r_self_pause.status_code == 200, r_self_pause.text
        assert len(counting_devices.update_calls) == 1
        assert teardown_calls == [(dev2_id, [])]
        stored2 = await counting_devices.get_by_id(dev2_id)
        assert stored2 is not None
        assert stored2.enabled is False
        assert stored2.brand == "SelfPaused"
        assert stored2.api_key_hash is not None


async def test_neon_r4_regressions_memory_gateway() -> None:
    mem = MemoryStores()
    counting_devices = _CountingDeviceStore(mem.devices)
    stores = Stores(devices=counting_devices, sms=mem.sms, webhooks=mem.webhooks)
    observed: list[tuple[str, str]] = []
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=MemoryStateStore(),
            server_secret="neon-r4-secret",
            fcm=FcmConfig(project_id="neon-r4-mem", transport=_ok_fcm),
            on_event=lambda ev, row: observed.append((ev, row.id)),
        )
    )
    base_url, server, task = await _start_asgi_server(gw)
    try:
        await _run_r4_gateway_suite(
            base_url, gw, counting_devices, "neon-r4-secret", observed
        )
    finally:
        gw.stop()
        await _stop_asgi_server(server, task)


async def test_neon_r4_regressions_live_postgres_gateway() -> None:
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("SIMP_TEST_DATABASE_URL is not set")

    pool, pg_stores, state = await open_postgres_adapter(dsn, min_size=1, max_size=6)
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )

        counting_devices = _CountingDeviceStore(pg_stores.devices)
        stores = Stores(
            devices=counting_devices,
            sms=pg_stores.sms,
            webhooks=pg_stores.webhooks,
        )
        observed: list[tuple[str, str]] = []
        gw = create_gateway(
            GatewayConfig(
                stores=stores,
                state=state,
                server_secret="pg-r4-secret",
                fcm=FcmConfig(project_id="pg-r4-test", transport=_ok_fcm),
                on_event=lambda ev, row: observed.append((ev, row.id)),
            )
        )
        base_url, srv, task = await _start_asgi_server(gw)
        try:
            await _run_r4_gateway_suite(
                base_url, gw, counting_devices, "pg-r4-secret", observed
            )
        finally:
            gw.stop()
            await _stop_asgi_server(srv, task)
    finally:
        await pool.close()
