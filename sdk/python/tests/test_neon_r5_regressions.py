from __future__ import annotations

import asyncio
import base64
import json
import os
import socket
from typing import Any

import httpx
import pytest
import uvicorn

from simp import (
    API_KEY_RE,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    HttpError,
    MemoryStateStore,
    MemoryStores,
    Stores,
    create_gateway,
    decode_attachments,
    hash_api_key,
    is_attachment_metadata,
    parse_sim_number,
    register_device,
    resolve_device_by_api_key,
)
from simp.abstractions import NewDevice
from simp.adapters.postgres import open_postgres_adapter


_SAMPLE_PNG_B64 = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"\x00" * 8).decode("ascii")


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
            FcmSingleResponse(success=True, message_id="neon-r5-msg")
            for _ in messages
        ],
    )


async def _asgi_http_call(
    app: Any,
    method: str,
    path: str,
    headers: list[tuple[Any, Any]],
    body: bytes = b"",
    query_string: bytes = b"",
) -> tuple[int, dict[str, Any]]:
    sent_body = False

    async def receive() -> dict[str, Any]:
        nonlocal sent_body
        if not sent_body:
            sent_body = True
            return {"type": "http.request", "body": body, "more_body": False}
        return {"type": "http.disconnect"}

    status_code = 0
    chunks: list[bytes] = []

    async def send(msg: dict[str, Any]) -> None:
        nonlocal status_code
        if msg["type"] == "http.response.start":
            status_code = int(msg["status"])
        elif msg["type"] == "http.response.body":
            chunks.append(msg.get("body", b""))

    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": method,
        "scheme": "http",
        "path": path,
        "raw_path": path.encode("ascii"),
        "query_string": query_string,
        "headers": headers,
        "client": ("127.0.0.1", 12345),
        "server": ("127.0.0.1", 80),
    }
    await app(scope, receive, send)
    raw = b"".join(chunks)
    payload = json.loads(raw.decode("utf-8")) if raw else {}
    return status_code, payload


# ──────────────────────────────────────────────────────────────────────────
# 1. Unit regressions: API key trailing newline, MMS regexes, parse_sim_number
# ──────────────────────────────────────────────────────────────────────────


async def test_api_key_rejects_trailing_newline_in_register_and_resolve() -> None:
    stores = MemoryStores()
    valid_key = "sk_" + "A" * 32
    trailing_nl_key = valid_key + "\n"

    # Public regex constant itself must reject trailing newline under both match and fullmatch
    assert API_KEY_RE.match(trailing_nl_key) is None
    assert API_KEY_RE.fullmatch(trailing_nl_key) is None
    assert API_KEY_RE.fullmatch(valid_key) is not None

    # register_device must reject trailing-newline API keys
    with pytest.raises(ValueError, match="device key"):
        await register_device(
            stores.devices,
            {"fcmToken": "tok-nl"},
            api_key=trailing_nl_key,
        )

    # Register a valid key and confirm trailing-newline variant does not resolve
    reg = await register_device(
        stores.devices,
        {"fcmToken": "tok-ok"},
        api_key=valid_key,
    )
    assert await resolve_device_by_api_key(stores.devices, valid_key) == reg.device.id
    assert await resolve_device_by_api_key(stores.devices, trailing_nl_key) is None

    # Even if a malformed trailing-newline key hash were stored directly in DeviceStore,
    # resolve_device_by_api_key must still reject the trailing-newline key.
    await stores.devices.create(
        NewDevice(
            enabled=True,
            fcm_token="tok-poison",
            api_key_hash=hash_api_key(trailing_nl_key),
        )
    )
    assert await resolve_device_by_api_key(stores.devices, trailing_nl_key) is None


def test_mms_unit_validators_reject_trailing_newline() -> None:
    with pytest.raises(HttpError) as err_smil:
        decode_attachments(
            [{"contentType": "application/smil\n", "data": _SAMPLE_PNG_B64}],
            1,
        )
    assert err_smil.value.status == 400

    with pytest.raises(HttpError) as err_ct:
        decode_attachments(
            [{"contentType": "image/jpeg\n", "data": _SAMPLE_PNG_B64}],
            1,
        )
    assert err_ct.value.status == 400

    with pytest.raises(HttpError) as err_name:
        decode_attachments(
            [
                {
                    "contentType": "image/png",
                    "name": "evil.smil\n",
                    "data": _SAMPLE_PNG_B64,
                }
            ],
            1,
        )
    assert err_name.value.status == 400

    assert not is_attachment_metadata(
        {
            "id": "11111111-1111-4111-8111-111111111111",
            "contentType": "application/smil\n",
            "name": "a.png",
            "size": 16,
        }
    )
    assert not is_attachment_metadata(
        {
            "id": "11111111-1111-4111-8111-111111111111",
            "contentType": "image/png",
            "name": "evil.smil\n",
            "size": 16,
        }
    )


def test_parse_sim_number_rejects_non_ascii_unicode_digits() -> None:
    assert parse_sim_number("2") == 2
    assert parse_sim_number(2) == 2
    assert parse_sim_number("٢") is None  # Arabic-Indic U+0662
    assert parse_sim_number("２") is None  # Fullwidth U+FF12
    assert parse_sim_number("२") is None  # Devanagari U+0968


# ──────────────────────────────────────────────────────────────────────────
# 2. Shared gateway suite (executed against BOTH MemoryStores and live PG)
# ──────────────────────────────────────────────────────────────────────────


async def _run_r5_gateway_suite(
    base_url: str,
    gw: Gateway,
    secret: str,
) -> None:
    admin_headers = {"x-server-secret": secret}

    async with httpx.AsyncClient(base_url=base_url, timeout=10.0) as client:
        # Register a device and grant sms, voice, and data scopes
        r_dev = await client.post(
            "/devices",
            headers=admin_headers,
            json={"fcmToken": "tok-neon-r5"},
        )
        assert r_dev.status_code == 201, r_dev.text
        dev_id = r_dev.json()["data"]["id"]
        dev_key = r_dev.json()["data"]["apiKey"]
        dev_headers = {"x-api-key": dev_key}

        r_grants = await client.patch(
            f"/devices/{dev_id}/capabilities",
            headers=admin_headers,
            json={"scopes": ["sms", "voice", "data"]},
        )
        assert r_grants.status_code == 200, r_grants.text

        # ── A. MMS trailing-newline bypasses on send-sms, receive-sms, commands (mms.send) ──
        bad_mms_attachments: list[tuple[dict[str, Any], str]] = [
            (
                {"contentType": "application/smil\n", "data": _SAMPLE_PNG_B64},
                "contentType",
            ),
            (
                {"contentType": "image/jpeg\n", "data": _SAMPLE_PNG_B64},
                "contentType",
            ),
            (
                {
                    "contentType": "image/png",
                    "name": "evil.smil\n",
                    "data": _SAMPLE_PNG_B64,
                },
                "name",
            ),
        ]

        for att, expected_field in bad_mms_attachments:
            r_send = await client.post(
                f"/devices/{dev_id}/send-sms",
                headers=admin_headers,
                json={
                    "recipients": ["+15551234567"],
                    "message": "hi",
                    "attachments": [att],
                },
            )
            assert r_send.status_code == 400, (att, r_send.status_code, r_send.text)
            assert expected_field in r_send.json().get("error", ""), r_send.text

            r_recv = await client.post(
                f"/devices/{dev_id}/receive-sms",
                headers=dev_headers,
                json={
                    "sender": "+15551234567",
                    "message": "hi",
                    "attachments": [att],
                },
            )
            assert r_recv.status_code == 400, (att, r_recv.status_code, r_recv.text)
            assert expected_field in r_recv.json().get("error", ""), r_recv.text

        # commands (mms.send) validates attachment metadata via is_attachment_metadata()
        bad_mms_meta: list[dict[str, Any]] = [
            {
                "id": "11111111-1111-4111-8111-111111111111",
                "contentType": "application/smil\n",
                "name": "ok.png",
                "size": 16,
            },
            {
                "id": "11111111-1111-4111-8111-111111111111",
                "contentType": "image/jpeg\n",
                "name": "ok.jpg",
                "size": 16,
            },
            {
                "id": "11111111-1111-4111-8111-111111111111",
                "contentType": "image/png",
                "name": "evil.smil\n",
                "size": 16,
            },
        ]
        for idx, meta in enumerate(bad_mms_meta):
            r_cmd = await client.post(
                f"/devices/{dev_id}/commands",
                headers=admin_headers,
                json={
                    "type": "mms.send",
                    "idempotencyKey": f"r5-bad-mms-{idx}",
                    "params": {
                        "smsId": "22222222-2222-4222-8222-222222222222",
                        "smsBatchId": "33333333-3333-4333-8333-333333333333",
                        "recipients": ["+15551234567"],
                        "message": "hi",
                        "attachments": [meta],
                    },
                },
            )
            assert r_cmd.status_code == 400, (meta, r_cmd.status_code, r_cmd.text)
            assert r_cmd.json().get("error") == "Invalid MMS command", r_cmd.text

        # Control checks: valid MMS attachment succeeds on send-sms and commands (mms.send)
        r_good_mms = await client.post(
            f"/devices/{dev_id}/send-sms",
            headers=admin_headers,
            json={
                "recipients": ["+15551234567"],
                "message": "valid mms",
                "attachments": [
                    {
                        "contentType": "image/png",
                        "name": "ok.png",
                        "data": _SAMPLE_PNG_B64,
                    }
                ],
            },
        )
        assert r_good_mms.status_code == 200, r_good_mms.text

        r_good_cmd = await client.post(
            f"/devices/{dev_id}/commands",
            headers=admin_headers,
            json={
                "type": "mms.send",
                "idempotencyKey": "r5-good-mms-cmd",
                "params": {
                    "smsId": "22222222-2222-4222-8222-222222222222",
                    "smsBatchId": "33333333-3333-4333-8333-333333333333",
                    "recipients": ["+15551234567"],
                    "message": "valid mms cmd",
                    "attachments": [
                        {
                            "id": "11111111-1111-4111-8111-111111111111",
                            "contentType": "image/png",
                            "name": "ok.png",
                            "size": 16,
                        }
                    ],
                },
            },
        )
        assert r_good_cmd.status_code == 202, r_good_cmd.text

        # ── B. Non-ASCII Unicode digits rejected (400 Bad Request) ──

        # B1: voice.dial E.164 with non-ASCII Unicode digits
        for idx, bad_num in enumerate(("+1٢٣٤٥٦٧٨", "+1０１２３４５６", "+1२३४५६७८")):
            r_dial = await client.post(
                f"/devices/{dev_id}/commands",
                headers=admin_headers,
                json={
                    "type": "voice.dial",
                    "idempotencyKey": f"r5-bad-dial-{idx}",
                    "params": {"number": bad_num, "mode": "raw"},
                },
            )
            assert r_dial.status_code == 400, (bad_num, r_dial.status_code, r_dial.text)
            assert "phone number" in r_dial.json().get("error", "").lower(), r_dial.text

        # Control check: ASCII E.164 succeeds
        r_dial_ok = await client.post(
            f"/devices/{dev_id}/commands",
            headers=admin_headers,
            json={
                "type": "voice.dial",
                "idempotencyKey": "r5-good-dial",
                "params": {"number": "+12345678", "mode": "raw"},
            },
        )
        assert r_dial_ok.status_code == 202, r_dial_ok.text

        # B2: pagination query params with non-ASCII digits
        for qs in ("page=١&limit=٢", "page=1&limit=٢", "page=١&limit=2", "page=２"):
            r_msgs = await client.get(
                f"/devices/{dev_id}/messages?{qs}",
                headers=admin_headers,
            )
            assert r_msgs.status_code == 400, (qs, r_msgs.status_code, r_msgs.text)

        # B3: events?after= with non-ASCII digits
        for bad_after in ("١", "２", "१"):
            r_ev = await client.get(
                f"/devices/{dev_id}/events?after={bad_after}",
                headers=admin_headers,
            )
            assert r_ev.status_code == 400, (bad_after, r_ev.status_code, r_ev.text)

        # B4: simNumber with non-ASCII digits on send-sms and send-bulk-sms
        for bad_sim in ("٢", "２", "२"):
            r_sim_send = await client.post(
                f"/devices/{dev_id}/send-sms",
                headers=admin_headers,
                json={
                    "recipients": ["+15551234567"],
                    "message": "hi",
                    "simNumber": bad_sim,
                },
            )
            assert r_sim_send.status_code == 400, (
                bad_sim,
                r_sim_send.status_code,
                r_sim_send.text,
            )
            assert "simNumber" in r_sim_send.json().get("error", ""), r_sim_send.text

            r_sim_bulk = await client.post(
                f"/devices/{dev_id}/send-bulk-sms",
                headers=admin_headers,
                json={
                    "messages": [
                        {
                            "recipients": ["+15551234567"],
                            "message": "hi",
                            "simNumber": bad_sim,
                        }
                    ]
                },
            )
            assert r_sim_bulk.status_code == 400, (
                bad_sim,
                r_sim_bulk.status_code,
                r_sim_bulk.text,
            )
            assert "simNumber" in r_sim_bulk.json().get("error", ""), r_sim_bulk.text

        # Control check: ASCII simNumber string succeeds on send-sms
        r_sim_ok = await client.post(
            f"/devices/{dev_id}/send-sms",
            headers=admin_headers,
            json={
                "recipients": ["+15551234567"],
                "message": "hi ascii sim",
                "simNumber": "2",
            },
        )
        assert r_sim_ok.status_code == 200, r_sim_ok.text

    # B5: Content-Length: ١٠ (non-ASCII digits) via direct ASGI invocation
    # (exercises gateway._read_json_body and gateway._handle_stream_http directly)
    json_body = json.dumps({"recipients": ["+15551234567"], "message": "hi"}).encode(
        "utf-8"
    )
    status_cl_json, payload_cl_json = await _asgi_http_call(
        gw,
        "POST",
        f"/devices/{dev_id}/send-sms",
        headers=[
            (b"x-server-secret", secret.encode("ascii")),
            (b"content-type", b"application/json"),
            ("content-length", "١٠"),
        ],
        body=json_body,
    )
    assert status_cl_json == 400
    assert payload_cl_json.get("error") == "Invalid Content-Length"

    stream_id = "stream_neon_r5_0001"
    status_cl_stream, payload_cl_stream = await _asgi_http_call(
        gw,
        "PUT",
        f"/devices/{dev_id}/streams/{stream_id}",
        headers=[
            (b"x-server-secret", secret.encode("ascii")),
            (b"content-type", b"application/octet-stream"),
            ("content-length", "١٠"),
        ],
        body=b"0123456789",
    )
    assert status_cl_stream == 400
    assert payload_cl_stream.get("error") == "Invalid Content-Length"

    # B6: Content-Type trailing newline injection on PUT /streams/{streamId}
    for bad_ct in ("application/octet-stream\nfoo", "application/octet-stream\n"):
        status_ct_stream, payload_ct_stream = await _asgi_http_call(
            gw,
            "PUT",
            f"/devices/{dev_id}/streams/stream_neon_r5_0002",
            headers=[
                (b"x-server-secret", secret.encode("ascii")),
                ("content-type", bad_ct),
            ],
            body=b"hello",
        )
        assert status_ct_stream == 400, (bad_ct, status_ct_stream, payload_ct_stream)
        assert "application/octet-stream" in payload_ct_stream.get("error", "")


async def test_neon_r5_regressions_memory_gateway() -> None:
    mem = MemoryStores()
    stores = Stores(devices=mem.devices, sms=mem.sms, webhooks=mem.webhooks)
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=MemoryStateStore(),
            server_secret="neon-r5-secret",
            fcm=FcmConfig(project_id="neon-r5-mem", transport=_ok_fcm),
        )
    )
    base_url, server, task = await _start_asgi_server(gw)
    try:
        await _run_r5_gateway_suite(base_url, gw, "neon-r5-secret")
    finally:
        gw.stop()
        await _stop_asgi_server(server, task)


async def test_neon_r5_regressions_live_postgres_gateway() -> None:
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("SIMP_TEST_DATABASE_URL is not set")

    pool, pg_stores, state = await open_postgres_adapter(dsn, min_size=1, max_size=6)
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )

        gw = create_gateway(
            GatewayConfig(
                stores=pg_stores,
                state=state,
                server_secret="pg-r5-secret",
                fcm=FcmConfig(project_id="pg-r5-test", transport=_ok_fcm),
            )
        )
        base_url, srv, task = await _start_asgi_server(gw)
        try:
            await _run_r5_gateway_suite(base_url, gw, "pg-r5-secret")
        finally:
            gw.stop()
            await _stop_asgi_server(srv, task)
    finally:
        await pool.close()
