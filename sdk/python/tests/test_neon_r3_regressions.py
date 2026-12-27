from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import os
import socket
from typing import Any

import httpx
import pytest
import uvicorn
import websockets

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
    compact_json_dumps,
    create_gateway,
    strict_json_loads,
    verify_command_delivery,
)
from simp.adapters.postgres import open_postgres_adapter
from simp.control import _canonical_json, _compact_json_bytes
from simp.sender import _status_event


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
            FcmSingleResponse(success=True, message_id="neon-r3-msg")
            for _ in messages
        ],
    )


def _make_deep_list(depth: int) -> list[Any]:
    root: list[Any] = []
    cur = root
    for _ in range(depth):
        nxt: list[Any] = []
        cur.append(nxt)
        cur = nxt
    return root


def _make_signed_delivery(raw_json: str, api_key_hash: str) -> dict[str, str]:
    payload = (
        base64.urlsafe_b64encode(raw_json.encode("utf-8"))
        .rstrip(b"=")
        .decode("ascii")
    )
    signature = hmac.new(
        api_key_hash.encode("utf-8"),
        payload.encode("ascii"),
        hashlib.sha256,
    ).hexdigest()
    return {
        "kind": "command",
        "payload": payload,
        "signature": signature,
    }


def test_deeply_nested_json_unit_helpers() -> None:
    deep_array_json = "[" * 10000 + "]" * 10000
    deep_object_json = '{"fcmToken":"t","a":' + deep_array_json + "}"

    for raw in (deep_array_json, deep_object_json):
        with pytest.raises(ValueError, match="nesting too deep"):
            strict_json_loads(raw)
        with pytest.raises(ValueError, match="nesting too deep"):
            strict_json_loads(raw.encode("utf-8"))

        delivery = _make_signed_delivery(raw, "a" * 64)
        with pytest.raises(ValueError):
            verify_command_delivery(delivery, "a" * 64)

    deep_py = _make_deep_list(10000)
    with pytest.raises(ValueError, match="nesting too deep"):
        compact_json_dumps(deep_py)
    with pytest.raises(ValueError, match="nesting too deep"):
        _canonical_json(deep_py)
    with pytest.raises(HttpError) as exc_info:
        _compact_json_bytes(deep_py)
    assert exc_info.value.status == 400


def test_status_event_strips_whitespace() -> None:
    assert _status_event(" delivered ") == "message.delivered"
    assert _status_event("\tSENT\n") == "message.sent"
    assert _status_event(" Failed ") == "message.failed"
    assert _status_event("   ") == "message.status"
    assert _status_event(None) == "message.status"


async def _run_r3_suite_against_gateway(
    base_url: str,
    ws_base: str,
    gw: Gateway,
    secret: str,
    observed_events: list[tuple[str, str]],
) -> None:
    admin_headers = {"x-server-secret": secret}

    sub = await gw.sender.create_webhook(
        {
            "events": [
                "message.sent",
                "message.delivered",
                "message.failed",
                "message.status",
            ],
            "deliveryUrl": "https://example.test/r3-hook",
            "signingSecret": "r3-hook-secret-1234",
        }
    )

    async with httpx.AsyncClient(base_url=base_url) as client:
        r_dev = await client.post(
            "/devices",
            headers=admin_headers,
            json={"fcmToken": "tok-r3"},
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

        # ── 1. Deeply nested 20 KiB JSON bodies return 400 (never 500) ──
        deep_array = "[" * 10000 + "]" * 10000
        deep_obj = '{"fcmToken":"t","a":' + deep_array + "}"
        deep_payloads = (deep_array, deep_obj)

        endpoints = (
            "/devices",
            f"/devices/{dev_id}/commands",
            f"/devices/{dev_id}/send-sms",
            "/webhooks",
        )
        for path in endpoints:
            for raw_body in deep_payloads:
                resp = await client.post(
                    path,
                    content=raw_body.encode("utf-8"),
                    headers={
                        **admin_headers,
                        "content-type": "application/json",
                    },
                )
                assert resp.status_code == 400, (
                    f"POST {path} deep JSON returned {resp.status_code}: {resp.text}"
                )

        # Deeply nested JSON over WebSocket control frame closes cleanly with 1008
        for raw_frame in deep_payloads:
            async with websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers=dev_headers,
            ) as ws:
                await ws.send(raw_frame)
                with pytest.raises(websockets.exceptions.ConnectionClosed) as cc:
                    await ws.recv()
                assert cc.value.rcvd is not None
                assert cc.value.rcvd.code == 1008

        # ── 2. Whitespace-padded SMS status (" delivered ") after "sent" ──
        sent = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48500111333"],
                "message": "Whitespace status test",
            }
        )
        sms_id = sent.sms_ids[0]

        r_sent = await client.patch(
            f"/devices/{dev_id}/sms-status",
            headers=dev_headers,
            json={
                "smsId": sms_id,
                "status": "sent",
                "sentAtInMillis": 1700000001000,
            },
        )
        assert r_sent.status_code == 200, r_sent.text

        r_delivered = await client.patch(
            f"/devices/{dev_id}/sms-status",
            headers=dev_headers,
            json={
                "smsId": sms_id,
                "status": " delivered ",
                "deliveredAtInMillis": 1700000005000,
            },
        )
        assert r_delivered.status_code == 200, r_delivered.text
        assert r_delivered.json()["data"]["success"] is True

        sms_resp = await client.get(
            f"/devices/{dev_id}/sms/{sms_id}",
            headers=admin_headers,
        )
        assert sms_resp.status_code == 200, sms_resp.text
        sms_wire = sms_resp.json()["data"]
        assert sms_wire["status"] == "delivered"
        assert sms_wire["deliveredAt"] is not None

        sms_row = await gw.sender.get_sms(dev_id, sms_id)
        assert sms_row.status == "delivered"
        assert sms_row.delivered_at is not None
        assert int(sms_row.delivered_at.timestamp() * 1000) == 1700000005000

        delivered_notifs = await gw.sender.list_notifications(
            {"webhookSubscriptionId": sub.id, "event": "message.delivered"}
        )
        assert delivered_notifs.meta.total == 1
        assert delivered_notifs.data[0].sms_id == sms_id

        assert ("message.delivered", sms_id) in observed_events


async def test_neon_r3_regressions_memory_gateway() -> None:
    observed: list[tuple[str, str]] = []
    gw = create_gateway(
        GatewayConfig(
            stores=MemoryStores(),
            state=MemoryStateStore(),
            server_secret="neon-r3-secret",
            fcm=FcmConfig(project_id="neon-r3-mem", transport=_ok_fcm),
            on_event=lambda ev, row: observed.append((ev, row.id)),
        )
    )
    base_url, server, task = await _start_asgi_server(gw)
    ws_base = base_url.replace("http://", "ws://", 1)
    try:
        await _run_r3_suite_against_gateway(
            base_url, ws_base, gw, "neon-r3-secret", observed
        )
    finally:
        gw.stop()
        await _stop_asgi_server(server, task)


async def test_neon_r3_regressions_live_postgres_gateway() -> None:
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("SIMP_TEST_DATABASE_URL is not set")

    pool, stores, state = await open_postgres_adapter(dsn, min_size=1, max_size=6)
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )

        observed: list[tuple[str, str]] = []
        gw = create_gateway(
            GatewayConfig(
                stores=stores,
                state=state,
                server_secret="pg-r3-secret",
                fcm=FcmConfig(project_id="pg-r3-test", transport=_ok_fcm),
                on_event=lambda ev, row: observed.append((ev, row.id)),
            )
        )
        base_url, srv, task = await _start_asgi_server(gw)
        ws_base = base_url.replace("http://", "ws://", 1)
        try:
            await _run_r3_suite_against_gateway(
                base_url, ws_base, gw, "pg-r3-secret", observed
            )
        finally:
            gw.stop()
            await _stop_asgi_server(srv, task)
    finally:
        await pool.close()
