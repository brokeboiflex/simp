from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
import json
import os
import socket
from typing import Any
import uuid

import httpx
import pytest
import uvicorn
import websockets

from simp import (
    ALL_SCOPES,
    BulkMessageEntry,
    DeviceUpdate,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    HttpError,
    ListNotificationsOptions,
    ListSmsOptions,
    MemoryStateStore,
    MemoryStores,
    NewWebhookSubscription,
    RegisterDeviceInput,
    SendBulkSmsInput,
    SendSmsInput,
    UpdateDeviceInput,
    WebhookSubscriptionUpdate,
    create_gateway,
)
from simp.adapters.postgres import open_postgres_adapter


class _LiveGateway:
    def __init__(
        self,
        gateway: Gateway,
        base_url: str,
        server: uvicorn.Server,
        task: asyncio.Task[None],
    ) -> None:
        self.gateway = gateway
        self.base_url = base_url
        self._server = server
        self._task = task

    @property
    def ws_base(self) -> str:
        return self.base_url.replace("http://", "ws://", 1)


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
            FcmSingleResponse(success=True, message_id="neon-r2-msg")
            for _ in messages
        ],
    )


@pytest.fixture
async def live_mem_gw() -> AsyncIterator[_LiveGateway]:
    gw = create_gateway(
        GatewayConfig(
            stores=MemoryStores(),
            state=MemoryStateStore(),
            server_secret="neon-r2-secret",
            fcm=FcmConfig(project_id="neon-r2-mem", transport=_ok_fcm),
        )
    )
    base_url, server, task = await _start_asgi_server(gw)
    try:
        yield _LiveGateway(gw, base_url, server, task)
    finally:
        gw.stop()
        await _stop_asgi_server(server, task)


async def _post_raw_json(
    client: httpx.AsyncClient,
    method: str,
    path: str,
    raw_json: str,
    headers: dict[str, str],
) -> httpx.Response:
    return await client.request(
        method,
        path,
        content=raw_json.encode("utf-8"),
        headers={**headers, "content-type": "application/json"},
    )


async def _run_r2_suite_against_gateway(
    base_url: str,
    ws_base: str,
    gw: Gateway,
    secret: str,
) -> None:
    admin_headers = {"x-server-secret": secret}

    # Subscribe to all SMS webhook events so we can verify duplicate terminal events are NOT fired
    sub = await gw.sender.create_webhook(
        {
            "events": [
                "message.received",
                "message.sent",
                "message.delivered",
                "message.failed",
                "message.status",
            ],
            "deliveryUrl": "https://example.test/r2-hook",
            "signingSecret": "r2-hook-secret-1234",
        }
    )

    # Register a valid device with boundary int4 values
    async with httpx.AsyncClient(base_url=base_url) as client:
        r_bound = await client.post(
            "/devices",
            headers=admin_headers,
            json={
                "fcmToken": "tok-boundary",
                "appVersionCode": 2147483647,
                "simCardCount": 2,
                "brand": "Google",
            },
        )
        assert r_bound.status_code == 201, r_bound.text
        dev_id = r_bound.json()["data"]["id"]
        api_key = r_bound.json()["data"]["apiKey"]
        dev_headers = {"x-api-key": api_key}

        # Grant all scopes to this device
        r_grant = await client.patch(
            f"/devices/{dev_id}/capabilities",
            headers=admin_headers,
            json={"scopes": list(ALL_SCOPES)},
        )
        assert r_grant.status_code == 200, r_grant.text

        # ── 1A. Device registration & update: NUL, lone surrogate, int4 overflow -> 400 ──
        bad_device_str_fields = (
            "fcmToken",
            "brand",
            "manufacturer",
            "model",
            "serial",
            "buildId",
            "os",
            "osVersion",
            "appVersionName",
        )
        for field in bad_device_str_fields:
            # NUL byte in POST /devices
            payload = {"fcmToken": "ok-tok", field: "bad\x00val"}
            r = await client.post("/devices", headers=admin_headers, json=payload)
            assert r.status_code == 400, f"POST /devices NUL {field}: {r.status_code} {r.text}"

            # Lone UTF-16 surrogate JSON escape in POST /devices
            raw_surr = f'{{"fcmToken":"ok-tok","{field}":"bad\\ud800val"}}'
            r_s = await _post_raw_json(client, "POST", "/devices", raw_surr, admin_headers)
            assert r_s.status_code == 400, f"POST /devices surrogate {field}: {r_s.status_code} {r_s.text}"

            # NUL byte in PATCH /devices/{id}
            r_u = await client.patch(
                f"/devices/{dev_id}",
                headers=dev_headers,
                json={field: "bad\x00val"},
            )
            assert r_u.status_code == 400, f"PATCH /devices NUL {field}: {r_u.status_code} {r_u.text}"

            # Lone surrogate in PATCH /devices/{id}
            raw_u_surr = f'{{"{field}":"bad\\udfffval"}}'
            r_us = await _post_raw_json(
                client, "PATCH", f"/devices/{dev_id}", raw_u_surr, dev_headers
            )
            assert r_us.status_code == 400, f"PATCH /devices surrogate {field}: {r_us.status_code} {r_us.text}"

        # int4 overflow in appVersionCode and simCardCount
        for int_field in ("appVersionCode", "simCardCount"):
            for bad_int in (3_000_000_000, -3_000_000_000, 2_147_483_648, -2_147_483_649, True, False):
                r_c = await client.post(
                    "/devices",
                    headers=admin_headers,
                    json={"fcmToken": "tok-int-overflow", int_field: bad_int},
                )
                assert r_c.status_code == 400, (
                    f"POST /devices overflow {int_field}={bad_int!r}: {r_c.status_code} {r_c.text}"
                )
                r_p = await client.patch(
                    f"/devices/{dev_id}",
                    headers=dev_headers,
                    json={int_field: bad_int},
                )
                assert r_p.status_code == 400, (
                    f"PATCH /devices overflow {int_field}={bad_int!r}: {r_p.status_code} {r_p.text}"
                )

        # Direct Python dataclass validation for devices
        for bad_reg in (
            RegisterDeviceInput(fcm_token="bad\x00tok"),
            RegisterDeviceInput(fcm_token="bad\ud800tok"),
            RegisterDeviceInput(fcm_token="ok", brand="x\x00y"),
            RegisterDeviceInput(fcm_token="ok", model="x\udfffy"),
            RegisterDeviceInput(fcm_token="ok", app_version_code=3_000_000_000),
            RegisterDeviceInput(fcm_token="ok", sim_card_count=-2_147_483_649),
        ):
            with pytest.raises(HttpError) as exc_info:
                await gw.sender.register_device(bad_reg)
            assert exc_info.value.status == 400

        for bad_upd in (
            UpdateDeviceInput(fcm_token="bad\x00tok"),
            UpdateDeviceInput(os_version="14\ud800"),
            UpdateDeviceInput(app_version_code=2_147_483_648),
            DeviceUpdate(brand="nul\x00brand"),
            DeviceUpdate(sim_card_count=3_000_000_000),
        ):
            with pytest.raises(HttpError) as exc_info:
                await gw.sender.update_device(dev_id, bad_upd)
            assert exc_info.value.status == 400

        # ── 1B. Webhooks: NUL / lone surrogate in create, update, and notifications filter -> 400 ──
        bad_webhook_creates = [
            json.dumps({
                "deliveryUrl": "https://example.test/\x00hook",
                "signingSecret": "secret123",
                "events": ["message.received"],
            }),
            '{"deliveryUrl":"https://example.test/\\ud800","signingSecret":"secret123","events":["message.received"]}',
            json.dumps({
                "deliveryUrl": "https://example.test/ok",
                "signingSecret": "sec\x00ret",
                "events": ["message.received"],
            }),
            '{"deliveryUrl":"https://example.test/ok","signingSecret":"sec\\udfffret","events":["message.received"]}',
            json.dumps({
                "deliveryUrl": "https://example.test/ok",
                "signingSecret": "secret123",
                "events": ["message.\x00received"],
            }),
            '{"deliveryUrl":"https://example.test/ok","signingSecret":"secret123","events":["message.\\ud800"]}',
        ]
        for raw_wh in bad_webhook_creates:
            r_wh = await _post_raw_json(client, "POST", "/webhooks", raw_wh, admin_headers)
            assert r_wh.status_code == 400, f"POST /webhooks {raw_wh}: {r_wh.status_code} {r_wh.text}"

        bad_webhook_updates = [
            json.dumps({"deliveryUrl": "https://example.test/\x00u"}),
            '{"deliveryUrl":"https://example.test/\\ud800u"}',
            json.dumps({"signingSecret": "s\x00s"}),
            '{"signingSecret":"s\\udfffs"}',
            json.dumps({"events": ["ev\x001"]}),
            '{"events":["ev\\ud800"]}',
        ]
        for raw_whu in bad_webhook_updates:
            r_whu = await _post_raw_json(
                client, "PATCH", f"/webhooks/{sub.id}", raw_whu, admin_headers
            )
            assert r_whu.status_code == 400, f"PATCH /webhooks {raw_whu}: {r_whu.status_code} {r_whu.text}"

        # Direct Python dataclass validation for webhooks
        for bad_sub_dc in (
            NewWebhookSubscription(events=["a\x00b"], delivery_url="https://x.test", signing_secret="sec"),
            NewWebhookSubscription(events=["message.sent"], delivery_url="https://x.test/\ud800", signing_secret="sec"),
            NewWebhookSubscription(events=["message.sent"], delivery_url="https://x.test", signing_secret="s\x00c"),
        ):
            with pytest.raises(HttpError) as exc_info:
                await gw.sender.create_webhook(bad_sub_dc)
            assert exc_info.value.status == 400

        for bad_upd_wh in (
            WebhookSubscriptionUpdate(delivery_url="https://x.test/\x00"),
            WebhookSubscriptionUpdate(signing_secret="s\udfff"),
            WebhookSubscriptionUpdate(events=["bad\x00ev"]),
        ):
            with pytest.raises(HttpError) as exc_info:
                await gw.sender.update_webhook(sub.id, bad_upd_wh)
            assert exc_info.value.status == 400

        # GET /webhooks/notifications?event=a%00b -> 400 (never 500!)
        r_notif_nul = await client.get(
            "/webhooks/notifications?event=a%00b",
            headers=admin_headers,
        )
        assert r_notif_nul.status_code == 400, r_notif_nul.text

        with pytest.raises(HttpError) as exc_info:
            await gw.sender.list_notifications(ListNotificationsOptions(event="a\ud800b"))
        assert exc_info.value.status == 400

        # ── 1C. SMS & Bulk SMS: metadata NUL/surrogate/NaN/Inf & messageTemplate NUL/surrogate -> 400 ──
        bad_sms_raw_bodies = [
            json.dumps({
                "recipients": ["+48100000001"],
                "message": "hello",
                "metadata": {"nested": {"k": "bad\x00val"}},
            }),
            json.dumps({
                "recipients": ["+48100000001"],
                "message": "hello",
                "metadata": {"bad\x00key": 1},
            }),
            json.dumps({
                "recipients": ["+48100000001"],
                "message": "hello",
                "metadata": {"arr": ["ok", "nul\x00elem"]},
            }),
            '{"recipients":["+48100000001"],"message":"hello","metadata":{"s":"\\ud800"}}',
            '{"recipients":["+48100000001"],"message":"hello","metadata":{"\\udfff":1}}',
        ]
        for raw_sms in bad_sms_raw_bodies:
            r_sms = await _post_raw_json(
                client, "POST", f"/devices/{dev_id}/send-sms", raw_sms, admin_headers
            )
            assert r_sms.status_code == 400, f"send-sms {raw_sms}: {r_sms.status_code} {r_sms.text}"

        # Direct Python API with NaN / Infinity / -Infinity in metadata -> 400 (not ValueError / 500!)
        for bad_float in (float("nan"), float("inf"), float("-inf")):
            with pytest.raises(HttpError) as exc_info:
                await gw.sender.send_sms(
                    SendSmsInput(
                        device_id=dev_id,
                        recipients=["+48100000001"],
                        message="hi",
                        metadata={"nested": [bad_float]},
                    )
                )
            assert exc_info.value.status == 400

        # send-bulk-sms: messageTemplate with NUL / surrogate & per-item metadata with NUL / NaN
        bad_bulk_raw_bodies = [
            json.dumps({
                "messageTemplate": "tpl\x00bad",
                "messages": [{"recipients": ["+48100000001"], "message": "hi"}],
            }),
            '{"messageTemplate":"tpl\\ud800bad","messages":[{"recipients":["+48100000001"],"message":"hi"}]}',
            json.dumps({
                "messageTemplate": "ok",
                "messages": [
                    {
                        "recipients": ["+48100000001"],
                        "message": "hi",
                        "metadata": {"deep": {"x": "bad\x00"}},
                    }
                ],
            }),
        ]
        for raw_bulk in bad_bulk_raw_bodies:
            r_bulk = await _post_raw_json(
                client,
                "POST",
                f"/devices/{dev_id}/send-bulk-sms",
                raw_bulk,
                admin_headers,
            )
            assert r_bulk.status_code == 400, f"send-bulk-sms {raw_bulk}: {r_bulk.status_code} {r_bulk.text}"

        with pytest.raises(HttpError) as exc_info:
            await gw.sender.send_bulk_sms(
                SendBulkSmsInput(
                    device_id=dev_id,
                    message_template="bad\x00tpl",
                    messages=[BulkMessageEntry(recipients=["+48100000001"], message="ok")],
                )
            )
        assert exc_info.value.status == 400

        with pytest.raises(HttpError) as exc_info:
            await gw.sender.send_bulk_sms(
                SendBulkSmsInput(
                    device_id=dev_id,
                    message_template="ok",
                    messages=[
                        BulkMessageEntry(
                            recipients=["+48100000001"],
                            message="ok",
                            metadata={"n": float("nan")},
                        )
                    ],
                )
            )
        assert exc_info.value.status == 400

        # ── 1D. Control plane: commands, results, events, presence NUL/surrogate/NaN -> 400 / WS 1008 ──
        u1, u2, u3 = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
        bad_command_raw_bodies = [
            # idempotencyKey with NUL / surrogate
            json.dumps({
                "type": "ui.global",
                "params": {"action": "home"},
                "idempotencyKey": "idem\x001",
            }),
            '{"type":"ui.global","params":{"action":"home"},"idempotencyKey":"idem\\ud800"}',
            # sms.send NUL in message, recipient, or extra param
            json.dumps({
                "type": "sms.send",
                "params": {"smsId": u1, "smsBatchId": u2, "message": "hi\x00", "recipients": ["+481"]},
                "idempotencyKey": "sms-nul-1",
            }),
            json.dumps({
                "type": "sms.send",
                "params": {"smsId": u1, "smsBatchId": u2, "message": "hi", "recipients": ["+48\x001"]},
                "idempotencyKey": "sms-nul-2",
            }),
            json.dumps({
                "type": "sms.send",
                "params": {
                    "smsId": u1,
                    "smsBatchId": u2,
                    "message": "hi",
                    "recipients": ["+481"],
                    "extra": {"k": "v\x00"},
                },
                "idempotencyKey": "sms-nul-3",
            }),
            # mms.send NUL in message, subject, recipient
            json.dumps({
                "type": "mms.send",
                "params": {
                    "smsId": u1,
                    "smsBatchId": u2,
                    "message": "m\x00",
                    "recipients": ["+481"],
                    "attachments": [{"id": u3, "contentType": "image/jpeg", "name": "a.jpg", "size": 10}],
                },
                "idempotencyKey": "mms-nul-1",
            }),
            json.dumps({
                "type": "mms.send",
                "params": {
                    "smsId": u1,
                    "smsBatchId": u2,
                    "message": "ok",
                    "subject": "sub\x00",
                    "recipients": ["+481"],
                    "attachments": [{"id": u3, "contentType": "image/jpeg", "name": "a.jpg", "size": 10}],
                },
                "idempotencyKey": "mms-nul-2",
            }),
            json.dumps({
                "type": "mms.send",
                "params": {
                    "smsId": u1,
                    "smsBatchId": u2,
                    "message": "ok",
                    "recipients": ["+48\x001"],
                    "attachments": [{"id": u3, "contentType": "image/jpeg", "name": "a.jpg", "size": 10}],
                },
                "idempotencyKey": "mms-nul-3",
            }),
        ]
        for raw_cmd in bad_command_raw_bodies:
            r_cmd = await _post_raw_json(
                client,
                "POST",
                f"/devices/{dev_id}/commands",
                raw_cmd,
                admin_headers,
            )
            assert r_cmd.status_code == 400, f"POST commands {raw_cmd}: {r_cmd.status_code} {r_cmd.text}"

        # Create one valid pending command to test result validation
        r_good_cmd = await client.post(
            f"/devices/{dev_id}/commands",
            headers=admin_headers,
            json={
                "type": "ui.global",
                "params": {"action": "home"},
                "idempotencyKey": "r2-valid-cmd-1",
            },
        )
        assert r_good_cmd.status_code == 202, r_good_cmd.text
        cmd_id = r_good_cmd.json()["data"]["id"]

        # POST /devices/{id}/results with NUL / surrogate in result & error -> 400
        bad_result_raw_bodies = [
            json.dumps({
                "commandId": cmd_id,
                "status": "succeeded",
                "result": {"nested": {"text": "bad\x00res"}},
            }),
            json.dumps({
                "commandId": cmd_id,
                "status": "succeeded",
                "result": {"bad\x00key": True},
            }),
            f'{{"commandId":"{cmd_id}","status":"succeeded","result":{{"s":"\\ud800"}}}}',
            json.dumps({
                "commandId": cmd_id,
                "status": "failed",
                "error": "err\x00msg",
            }),
            f'{{"commandId":"{cmd_id}","status":"failed","error":"err\\udfffmsg"}}',
        ]
        for raw_res in bad_result_raw_bodies:
            r_res = await _post_raw_json(
                client, "POST", f"/devices/{dev_id}/results", raw_res, dev_headers
            )
            assert r_res.status_code == 400, f"POST results {raw_res}: {r_res.status_code} {r_res.text}"

        # Direct Python complete() with NaN
        with pytest.raises(HttpError) as exc_info:
            await gw.control.complete(
                dev_id,
                {"commandId": cmd_id, "status": "succeeded", "result": {"x": float("nan")}},
            )
        assert exc_info.value.status == 400

        # Command must still be pending!
        assert (await gw.control.command(dev_id, cmd_id))["status"] == "pending"

        # POST /devices/{id}/events with NUL / surrogate anywhere in data -> 400
        bad_event_raw_bodies = [
            json.dumps({
                "id": str(uuid.uuid4()),
                "type": "voice.health",
                "data": {"detail": "bad\x00health"},
            }),
            json.dumps({
                "id": str(uuid.uuid4()),
                "type": "voice.call",
                "data": {"callId": "c\x001", "state": "ringing", "mode": "raw"},
            }),
            json.dumps({
                "id": str(uuid.uuid4()),
                "type": "signals.status",
                "data": {
                    "collectedAt": 123,
                    "reason": "initial",
                    "battery": {"note\x00": "x"},
                    "network": {},
                    "sims": [],
                },
            }),
            json.dumps({
                "id": str(uuid.uuid4()),
                "type": "notifications.posted",
                "data": {
                    "key": "notif-1",
                    "packageName": "com.example.app",
                    "postTime": 12345,
                    "text": "hello\x00world",
                },
            }),
            f'{{"id":"{uuid.uuid4()}","type":"voice.health","data":{{"s":"\\ud800"}}}}',
        ]
        for raw_ev in bad_event_raw_bodies:
            r_ev = await _post_raw_json(
                client, "POST", f"/devices/{dev_id}/events", raw_ev, dev_headers
            )
            assert r_ev.status_code == 400, f"POST events {raw_ev}: {r_ev.status_code} {r_ev.text}"

        # Direct Python presence() & event() & enrollment() with NUL/surrogate/NaN -> 400
        for bad_health in (
            {"k": "v\x00"},
            {"k\x00": "v"},
            {"s": "\ud800"},
            {"f": float("inf")},
        ):
            with pytest.raises(HttpError) as exc_info:
                await gw.control.presence(dev_id, ["sms"], bad_health)
            assert exc_info.value.status == 400

        with pytest.raises(HttpError) as exc_info:
            await gw.control.event(
                dev_id,
                {"id": str(uuid.uuid4()), "type": "voice.health", "data": {"f": float("nan")}},
            )
        assert exc_info.value.status == 400

        with pytest.raises(HttpError) as exc_info:
            await gw.control.enrollment(["sms"], metadata={"bad": "x\x00y"})
        assert exc_info.value.status == 400

        # WebSocket control frames: hello/heartbeat/result/event with NUL or surrogate close with 1008
        bad_ws_frames = [
            json.dumps({"kind": "hello", "capabilities": ["sms"], "health": {"k": "v\x00"}}),
            json.dumps({"kind": "heartbeat", "health": {"nested": ["a\x00b"]}}),
            '{"kind":"heartbeat","health":{"s":"\\ud800"}}',
            json.dumps({"kind": "result", "commandId": cmd_id, "status": "succeeded", "result": {"a": "b\x00"}}),
            json.dumps({"kind": "result", "commandId": cmd_id, "status": "failed", "error": "e\x00"}),
            json.dumps({
                "kind": "event",
                "id": str(uuid.uuid4()),
                "type": "voice.health",
                "data": {"x": "y\x00"},
            }),
        ]
        for bad_frame in bad_ws_frames:
            async with websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers=dev_headers,
            ) as ws:
                await ws.send(bad_frame)
                with pytest.raises(websockets.exceptions.ConnectionClosed) as cc:
                    await ws.recv()
                assert cc.value.rcvd is not None
                assert cc.value.rcvd.code == 1008

        # ── 1E. Pagination int8 overflow & absurd page/limit/after -> 400 (never 500!) ──
        overflow_page = "999999999999999999999"
        huge_5000_digits = "9" * 5000
        for bad_url in (
            f"/devices/{dev_id}/messages?page={overflow_page}",
            f"/devices/{dev_id}/messages?page={huge_5000_digits}",
            f"/devices/{dev_id}/messages?page=0",
            f"/devices/{dev_id}/messages?page=-1",
            f"/devices/{dev_id}/messages?page=abc",
            f"/devices/{dev_id}/messages?limit={overflow_page}",
            f"/devices/{dev_id}/get-received-sms?page={overflow_page}",
            f"/webhooks/notifications?page={overflow_page}",
            f"/webhooks/notifications?page={huge_5000_digits}",
            f"/webhooks/notifications?limit={overflow_page}",
            f"/devices/{dev_id}/events?after={huge_5000_digits}",
        ):
            r_pg = await client.get(bad_url, headers=admin_headers)
            assert r_pg.status_code == 400, f"GET {bad_url}: {r_pg.status_code} {r_pg.text}"

        # Boundary valid int4 page returns 200 with empty data and accurate meta
        r_high_valid = await client.get(
            f"/devices/{dev_id}/messages?page=2147483647&limit=50",
            headers=admin_headers,
        )
        assert r_high_valid.status_code == 200, r_high_valid.text
        assert r_high_valid.json()["data"]["data"] == []

        # Direct store pagination immunity against int8 OFFSET overflow (even bypassing gateway)
        store_sms_page = await gw._config.stores.sms.list_by_device(
            dev_id, ListSmsOptions(page=999999999999999999999, limit=50)
        )
        assert store_sms_page.data == []
        store_notif_page = await gw._config.stores.webhooks.list_notifications(
            ListNotificationsOptions(page=999999999999999999999, limit=50)
        )
        assert store_notif_page.data == []

        # ── 2. Spec compliance: update_sms_status on RECEIVED SMS & repeated terminal reports ──
        inbound = await gw.sender.receive_sms(
            {"deviceId": dev_id, "sender": "+48900111222", "message": "Inbound R2"}
        )
        notifs_before_recv_attempt = (
            await gw.sender.list_notifications({"webhookSubscriptionId": sub.id})
        ).meta.total

        for attempted_status in ("sent", "delivered", "failed"):
            r_recv_upd = await client.patch(
                f"/devices/{dev_id}/sms-status",
                headers=dev_headers,
                json={"smsId": inbound.id, "status": attempted_status},
            )
            assert r_recv_upd.status_code == 400, (
                f"Expected 400 for RECEIVED SMS status={attempted_status}: "
                f"{r_recv_upd.status_code} {r_recv_upd.text}"
            )
        reloaded_inbound = await gw.sender.get_sms(dev_id, inbound.id)
        assert reloaded_inbound.status == "received"
        assert (
            await gw.sender.list_notifications({"webhookSubscriptionId": sub.id})
        ).meta.total == notifs_before_recv_attempt

        # Repeated terminal "delivered" -> acknowledged without overwriting delivered_at or firing duplicate webhook
        sent_deliv = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48500111001"],
                "message": "Delivered repeat test",
            }
        )
        deliv_id = sent_deliv.sms_ids[0]
        r_d1 = await client.patch(
            f"/devices/{dev_id}/sms-status",
            headers=dev_headers,
            json={
                "smsId": deliv_id,
                "status": "delivered",
                "deliveredAtInMillis": 1700000001000,
            },
        )
        assert r_d1.status_code == 200
        notifs_after_d1 = (
            await gw.sender.list_notifications(
                {"webhookSubscriptionId": sub.id, "event": "message.delivered"}
            )
        ).meta.total
        assert notifs_after_d1 == 1

        r_d2 = await client.patch(
            f"/devices/{dev_id}/sms-status",
            headers=dev_headers,
            json={
                "smsId": deliv_id,
                "status": "delivered",
                "deliveredAtInMillis": 1700000099000,
            },
        )
        assert r_d2.status_code == 200
        assert r_d2.json()["data"]["success"] is True
        deliv_row = await gw.sender.get_sms(dev_id, deliv_id)
        assert deliv_row.status == "delivered"
        assert deliv_row.delivered_at is not None
        assert int(deliv_row.delivered_at.timestamp() * 1000) == 1700000001000
        notifs_after_d2 = (
            await gw.sender.list_notifications(
                {"webhookSubscriptionId": sub.id, "event": "message.delivered"}
            )
        ).meta.total
        assert notifs_after_d2 == 1

        # Repeated terminal "failed" -> acknowledged without overwriting failed_at/error or firing duplicate webhook
        sent_fail = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48500111002"],
                "message": "Failed repeat test",
            }
        )
        fail_id = sent_fail.sms_ids[0]
        r_f1 = await client.patch(
            f"/devices/{dev_id}/sms-status",
            headers=dev_headers,
            json={
                "smsId": fail_id,
                "status": "failed",
                "failedAtInMillis": 1700000002000,
                "errorCode": "E_FIRST",
                "errorMessage": "First failure",
            },
        )
        assert r_f1.status_code == 200
        notifs_after_f1 = (
            await gw.sender.list_notifications(
                {"webhookSubscriptionId": sub.id, "event": "message.failed"}
            )
        ).meta.total
        assert notifs_after_f1 == 1

        r_f2 = await client.patch(
            f"/devices/{dev_id}/sms-status",
            headers=dev_headers,
            json={
                "smsId": fail_id,
                "status": "failed",
                "failedAtInMillis": 1700000088000,
                "errorCode": "E_SECOND",
                "errorMessage": "Second failure",
            },
        )
        assert r_f2.status_code == 200
        assert r_f2.json()["data"]["success"] is True
        fail_row = await gw.sender.get_sms(dev_id, fail_id)
        assert fail_row.status == "failed"
        assert fail_row.failed_at is not None
        assert int(fail_row.failed_at.timestamp() * 1000) == 1700000002000
        assert fail_row.error_code == "E_FIRST"
        assert fail_row.error_message == "First failure"
        notifs_after_f2 = (
            await gw.sender.list_notifications(
                {"webhookSubscriptionId": sub.id, "event": "message.failed"}
            )
        ).meta.total
        assert notifs_after_f2 == 1


async def test_neon_r2_regressions_memory_gateway(
    live_mem_gw: _LiveGateway,
) -> None:
    await _run_r2_suite_against_gateway(
        live_mem_gw.base_url,
        live_mem_gw.ws_base,
        live_mem_gw.gateway,
        "neon-r2-secret",
    )


async def test_neon_r2_regressions_live_postgres_gateway() -> None:
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("SIMP_TEST_DATABASE_URL is not set")

    pool, stores, state = await open_postgres_adapter(dsn, min_size=1, max_size=6)
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )

        gw = create_gateway(
            GatewayConfig(
                stores=stores,
                state=state,
                server_secret="pg-r2-secret",
                fcm=FcmConfig(project_id="pg-r2-test", transport=_ok_fcm),
            )
        )
        base_url, srv, task = await _start_asgi_server(gw)
        ws_base = base_url.replace("http://", "ws://", 1)
        try:
            await _run_r2_suite_against_gateway(
                base_url, ws_base, gw, "pg-r2-secret"
            )

            # Direct Postgres adapter safety checks for NUL event filter & huge limit
            empty_notif = await stores.webhooks.list_notifications(
                ListNotificationsOptions(event="a\x00b")
            )
            assert empty_notif.data == []
            assert empty_notif.meta.total == 0
            assert await stores.webhooks.list_active_subscriptions_for_event("a\x00b") == []
            assert isinstance(
                await stores.webhooks.list_due_notifications(999999999999999999999),
                list,
            )
        finally:
            gw.stop()
            await _stop_asgi_server(srv, task)
    finally:
        await pool.close()
