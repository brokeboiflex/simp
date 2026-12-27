from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
import json
import os
from pathlib import Path
import socket
import struct
from typing import Any
import uuid

import httpx
import pytest
import uvicorn
import websockets
from websockets.asyncio.server import ServerConnection, serve as ws_serve

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    MemoryStateStore,
    MemoryStores,
    ScreenClient,
    SimpClient,
    SimpClientError,
    SimpConfigError,
    SmsBatchUpdate,
    connect_screen_socket,
    create_gateway,
    encode_screen_video_frame,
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


@pytest.fixture
async def live_gw() -> AsyncIterator[_LiveGateway]:
    stores = MemoryStores()
    state = MemoryStateStore()

    async def _ok_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="neon-r1-msg")
                for _ in messages
            ],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="neon-r1-secret",
            fcm=FcmConfig(project_id="neon-r1-test", transport=_ok_fcm),
            screen_rendezvous_timeout_ms=2000,
            stream_rendezvous_timeout_ms=2000,
        )
    )
    base_url, server, task = await _start_asgi_server(gw)
    try:
        yield _LiveGateway(gw, base_url, server, task)
    finally:
        gw.stop()
        await _stop_asgi_server(server, task)


# ──────────────────────────────────────────────────────────────────────────
# 1. [HIGH — Security] WebSocket 3xx redirect must NEVER leak credentials
# ──────────────────────────────────────────────────────────────────────────


async def test_connect_screen_socket_and_client_reject_302_redirect_without_leaking_credentials(
    tmp_path: Path,
) -> None:
    server_b_hits: list[dict[str, str]] = []

    async def _server_b_handler(conn: ServerConnection) -> None:
        hdrs = (
            {k.lower(): v for k, v in conn.request.headers.raw_items()}
            if conn.request is not None
            else {}
        )
        server_b_hits.append(hdrs)
        await conn.close(1000, "unexpected")

    async with ws_serve(_server_b_handler, "127.0.0.1", 0) as server_b:
        port_b = server_b.sockets[0].getsockname()[1]

        redirect_status_box = [302]

        async def _redirect_app(scope: Any, receive: Any, send: Any) -> None:
            status = redirect_status_box[0]
            location = f"ws://127.0.0.1:{port_b}/steal".encode("ascii")
            if scope["type"] == "websocket":
                await receive()
                await send(
                    {
                        "type": "websocket.http.response.start",
                        "status": status,
                        "headers": [
                            (b"location", location),
                            (b"content-length", b"0"),
                        ],
                    }
                )
                await send(
                    {
                        "type": "websocket.http.response.body",
                        "body": b"",
                        "more_body": False,
                    }
                )
                return
            await send(
                {
                    "type": "http.response.start",
                    "status": status,
                    "headers": [(b"location", location)],
                }
            )
            await send({"type": "http.response.body", "body": b""})

        base_a, srv_a, task_a = await _start_asgi_server(_redirect_app)
        ws_a = base_a.replace("http://", "ws://", 1)
        try:
            dev_id = str(uuid.uuid4())
            sess_id = "redirect-sess-01"

            # Direct connect_screen_socket across 301/302/307/308
            for code in (301, 302, 307, 308):
                redirect_status_box[0] = code
                with pytest.raises(websockets.exceptions.InvalidStatus) as exc_info:
                    await connect_screen_socket(
                        f"{ws_a}/devices/{dev_id}/screen/{sess_id}",
                        headers={
                            "x-server-secret": "super-secret-admin",
                            "x-api-key": "super-secret-device",
                        },
                    )
                assert exc_info.value.response.status_code == code

            # AsyncSimpClient.screen_connect with server_secret and with api_key
            redirect_status_box[0] = 302
            async with AsyncSimpClient(
                base_a, server_secret="super-secret-admin"
            ) as admin_client:
                with pytest.raises(websockets.exceptions.InvalidStatus) as sc_err:
                    await admin_client.screen_connect(dev_id, sess_id)
                assert sc_err.value.response.status_code == 302

                # screen_record also rejects redirect before writing any output file
                out_file = tmp_path / "should_not_exist.h264"
                with pytest.raises(websockets.exceptions.InvalidStatus) as rec_err:
                    await admin_client.screen_record(
                        dev_id, out_file, duration_ms=500
                    )
                assert rec_err.value.response.status_code == 302
                assert not out_file.exists()

            async with AsyncSimpClient(
                base_a, api_key="super-secret-device"
            ) as dev_client:
                with pytest.raises(websockets.exceptions.InvalidStatus) as dev_err:
                    await dev_client.screen_connect(dev_id, sess_id)
                assert dev_err.value.response.status_code == 302

            # Give event loop a beat to confirm Server B never got touched
            await asyncio.sleep(0.05)
            assert server_b_hits == []
        finally:
            await _stop_asgi_server(srv_a, task_a)


# ──────────────────────────────────────────────────────────────────────────
# 2. [HIGH — Authorization] Cross-device smsBatchId IDOR & omitted rollup
# ──────────────────────────────────────────────────────────────────────────


async def test_update_sms_status_blocks_cross_device_batch_idor_and_rolls_up_omitted_batch_id(
    live_gw: _LiveGateway,
) -> None:
    gw = live_gw.gateway
    reg_a = await gw.control.register({"fcmToken": "tok-a"}, ["sms"])
    reg_b = await gw.control.register({"fcmToken": "tok-b"}, ["sms"])
    dev_a, key_a = reg_a.device.id, reg_a.api_key
    dev_b = reg_b.device.id

    sent_a1 = await gw.sender.send_sms(
        {
            "deviceId": dev_a,
            "recipients": ["+48100000001", "+48100000002"],
            "message": "Batch A1",
        }
    )
    sent_a2 = await gw.sender.send_sms(
        {
            "deviceId": dev_a,
            "recipients": ["+48100000003"],
            "message": "Batch A2",
        }
    )
    sent_b1 = await gw.sender.send_sms(
        {
            "deviceId": dev_b,
            "recipients": ["+48200000001"],
            "message": "Batch B1",
        }
    )

    # Batches start directly as "pending" after send_sms until siblings settle
    for bid in (sent_a1.sms_batch_id, sent_a2.sms_batch_id, sent_b1.sms_batch_id):
        initial_b = await gw._config.stores.sms.get_batch_by_id(bid)
        assert initial_b is not None and initial_b.status == "pending"

    async with httpx.AsyncClient(base_url=live_gw.base_url) as client:
        # Cross-device batch IDOR: Device A targets Device B's batch -> 403 Forbidden
        r_idor = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={
                "smsId": sent_a1.sms_ids[0],
                "smsBatchId": sent_b1.sms_batch_id,
                "status": "failed",
            },
        )
        assert r_idor.status_code == 403
        batch_b = await gw._config.stores.sms.get_batch_by_id(sent_b1.sms_batch_id)
        assert batch_b is not None and batch_b.status == "pending"
        sms_a1_0 = await gw._config.stores.sms.get_by_id(sent_a1.sms_ids[0])
        assert sms_a1_0 is not None and sms_a1_0.status == "pending"

        # Same-device mismatched batch -> 400 Bad Request
        r_mismatch = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={
                "smsId": sent_a1.sms_ids[0],
                "smsBatchId": sent_a2.sms_batch_id,
                "status": "delivered",
            },
        )
        assert r_mismatch.status_code == 400
        batch_a2 = await gw._config.stores.sms.get_batch_by_id(sent_a2.sms_batch_id)
        assert batch_a2 is not None and batch_a2.status == "pending"

        # Nonexistent batch UUID -> 400 Bad Request
        r_missing_batch = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={
                "smsId": sent_a1.sms_ids[0],
                "smsBatchId": str(uuid.uuid4()),
                "status": "delivered",
            },
        )
        assert r_missing_batch.status_code == 400

        # Invalid smsBatchId types -> 400 Bad Request
        for bad_bid in ("not-a-uuid", "", 123, True, {"id": sent_a1.sms_batch_id}):
            r_bad = await client.patch(
                f"/devices/{dev_a}/sms-status",
                headers={"x-api-key": key_a},
                json={
                    "smsId": sent_a1.sms_ids[0],
                    "smsBatchId": bad_bid,
                    "status": "delivered",
                },
            )
            assert r_bad.status_code == 400, f"expected 400 for {bad_bid!r}"

        # Batchless SMS (received) targeting Device B's batch -> 403 Forbidden
        inbound = await gw.sender.receive_sms(
            {"deviceId": dev_a, "sender": "+48999000111", "message": "hi"}
        )
        r_batchless_idor = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={
                "smsId": inbound.id,
                "smsBatchId": sent_b1.sms_batch_id,
                "status": "delivered",
            },
        )
        assert r_batchless_idor.status_code == 403

        # Omitted smsBatchId still rolls up existing.sms_batch_id!
        r_ok1 = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={"smsId": sent_a1.sms_ids[0], "status": "delivered"},
        )
        assert r_ok1.status_code == 200
        batch_a1_mid = await gw._config.stores.sms.get_batch_by_id(
            sent_a1.sms_batch_id
        )
        assert batch_a1_mid is not None and batch_a1_mid.status == "pending"

        r_ok2 = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={"smsId": sent_a1.sms_ids[1], "status": "delivered"},
        )
        assert r_ok2.status_code == 200
        batch_a1_done = await gw._config.stores.sms.get_batch_by_id(
            sent_a1.sms_batch_id
        )
        assert batch_a1_done is not None and batch_a1_done.status == "completed"


# ──────────────────────────────────────────────────────────────────────────
# 3. [MEDIUM — Auth / Protocol] register_device(..., enrollment_token=...)
# ──────────────────────────────────────────────────────────────────────────


async def test_register_device_with_enrollment_token_omits_server_secret_and_api_key(
    live_gw: _LiveGateway,
) -> None:
    captured_headers: list[dict[str, str]] = []

    async def _recording_app(scope: Any, receive: Any, send: Any) -> None:
        if scope["type"] == "http" and scope.get("path") == "/devices" and scope.get("method") == "POST":
            hdrs = {
                k.decode("latin-1").lower(): v.decode("latin-1")
                for k, v in (scope.get("headers") or [])
            }
            captured_headers.append(hdrs)
        await live_gw.gateway(scope, receive, send)

    rec_url, rec_srv, rec_task = await _start_asgi_server(_recording_app)
    try:
        async with AsyncSimpClient(
            rec_url, server_secret="neon-r1-secret"
        ) as admin:
            enr1 = await admin.enroll(["sms", "ui", "data"])

            # Invalid enrollment tokens fail fast locally without HTTP calls
            for bad_tok in ("", "   ", "tok\r\nX-Injected: 1", "tok\nabc", "tok\x00abc"):
                with pytest.raises(SimpConfigError):
                    await admin.register_device("fcm-bad", enrollment_token=bad_tok)

            # Admin-configured client registers with enrollment_token:
            # MUST NOT send x-server-secret, x-api-key, or authorization!
            reg1 = await admin.register_device(
                "fcm-enrolled-1", enrollment_token=enr1["token"]
            )
            assert len(captured_headers) == 1
            h1 = captured_headers[-1]
            assert h1.get("x-enrollment-token") == enr1["token"]
            assert "x-server-secret" not in h1
            assert "x-api-key" not in h1
            assert "authorization" not in h1

            # Gateway consumed the token and applied the enrolled scopes
            caps1 = await admin.get_capabilities(reg1["id"])
            assert caps1["grants"] == ["sms", "ui", "data"]

            # Reusing the same enrollment token fails with 403 (proving consumption)
            with pytest.raises(SimpClientError) as reuse_err:
                await admin.register_device(
                    "fcm-enrolled-reuse", enrollment_token=enr1["token"]
                )
            assert reuse_err.value.status == 403

            # api_key-configured client also omits x-api-key when enrollment_token is set
            enr2 = await admin.enroll(["sms", "screen"])
            async with AsyncSimpClient(
                rec_url, api_key=reg1["apiKey"]
            ) as dev_client:
                reg2 = await dev_client.register_device(
                    "fcm-enrolled-2", enrollment_token=enr2["token"]
                )
            h2 = captured_headers[-1]
            assert h2.get("x-enrollment-token") == enr2["token"]
            assert "x-api-key" not in h2
            assert "x-server-secret" not in h2
            assert "authorization" not in h2
            assert (await admin.get_capabilities(reg2["id"]))["grants"] == [
                "sms",
                "screen",
            ]

            # Sync SimpClient also strips server_secret when enrollment_token is given
            enr3 = await admin.enroll(["sms", "notifications"])

            def _sync_register() -> dict[str, Any]:
                with SimpClient(rec_url, server_secret="neon-r1-secret") as sync_c:
                    return sync_c.register_device(
                        "fcm-enrolled-3", enrollment_token=enr3["token"]
                    )

            reg3 = await asyncio.to_thread(_sync_register)
            h3 = captured_headers[-1]
            assert h3.get("x-enrollment-token") == enr3["token"]
            assert "x-server-secret" not in h3
            assert "x-api-key" not in h3
            assert "authorization" not in h3
            assert (await admin.get_capabilities(reg3["id"]))["grants"] == [
                "sms",
                "notifications",
            ]
    finally:
        await _stop_asgi_server(rec_srv, rec_task)


# ──────────────────────────────────────────────────────────────────────────
# 4. [MEDIUM — Protocol / Schema] additionalProperties: false & byte limits
# ──────────────────────────────────────────────────────────────────────────


async def test_control_http_and_ws_enforce_additional_properties_and_wire_limits(
    live_gw: _LiveGateway,
) -> None:
    gw = live_gw.gateway
    reg = await gw.control.register({"fcmToken": "tok-schema"}, list(ALL_SCOPES))
    dev_id, api_key = reg.device.id, reg.api_key
    cmd = await gw.control.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "home"},
            "idempotencyKey": "schema-cmd-1",
        },
    )
    cmd_id = cmd["id"]

    async with httpx.AsyncClient(base_url=live_gw.base_url) as client:
        # POST /enrollments rejects unknown keys & non-object
        r_enr_extra = await client.post(
            "/enrollments",
            headers={"x-server-secret": "neon-r1-secret"},
            json={"scopes": ["sms"], "extra": True},
        )
        assert r_enr_extra.status_code == 400

        r_enr_list = await client.post(
            "/enrollments",
            headers={"x-server-secret": "neon-r1-secret"},
            json=["sms"],
        )
        assert r_enr_list.status_code == 400

        # PATCH /devices/{id}/capabilities rejects unknown keys & non-object
        r_cap_extra = await client.patch(
            f"/devices/{dev_id}/capabilities",
            headers={"x-server-secret": "neon-r1-secret"},
            json={"scopes": ["sms"], "extra": "nope"},
        )
        assert r_cap_extra.status_code == 400

        r_cap_list = await client.patch(
            f"/devices/{dev_id}/capabilities",
            headers={"x-server-secret": "neon-r1-secret"},
            json=["sms"],
        )
        assert r_cap_list.status_code == 400

        # POST /devices/{id}/results rejects unknown keys
        r_res_extra = await client.post(
            f"/devices/{dev_id}/results",
            headers={"x-api-key": api_key},
            json={
                "commandId": cmd_id,
                "status": "succeeded",
                "result": {"ok": True},
                "unexpected": "boom",
            },
        )
        assert r_res_extra.status_code == 400
        assert (await gw.control.command(dev_id, cmd_id))["status"] == "pending"

        # POST /devices/{id}/results enforces MAX_RESULT_BYTES (131072) even under 256 KiB HTTP cap
        r_res_big = await client.post(
            f"/devices/{dev_id}/results",
            headers={"x-api-key": api_key},
            json={
                "commandId": cmd_id,
                "status": "succeeded",
                "result": {"blob": "a" * 135_000},
            },
        )
        assert r_res_big.status_code == 400
        assert (await gw.control.command(dev_id, cmd_id))["status"] == "pending"

        # POST /devices/{id}/events rejects unknown keys
        ev_id_1 = str(uuid.uuid4())
        r_ev_extra = await client.post(
            f"/devices/{dev_id}/events",
            headers={"x-api-key": api_key},
            json={
                "id": ev_id_1,
                "type": "voice.health",
                "data": {"ready": True},
                "extra": 123,
            },
        )
        assert r_ev_extra.status_code == 400
        assert await gw.control.events(dev_id) == []

        # POST /devices/{id}/events enforces MAX_EVENT_BYTES (8192) even under 64 KiB HTTP cap
        r_ev_big = await client.post(
            f"/devices/{dev_id}/events",
            headers={"x-api-key": api_key},
            json={
                "id": str(uuid.uuid4()),
                "type": "voice.health",
                "data": {"blob": "b" * 9_000},
            },
        )
        assert r_ev_big.status_code == 400
        assert await gw.control.events(dev_id) == []

    # WebSocket control frames: extra unknown top-level keys and oversized payloads close with 1008
    bad_frames = [
        {
            "kind": "hello",
            "capabilities": ["sms"],
            "health": {},
            "extra": True,
        },
        {
            "kind": "heartbeat",
            "health": {},
            "extra": "nope",
        },
        {
            "kind": "result",
            "commandId": cmd_id,
            "status": "succeeded",
            "extra": 1,
        },
        {
            "kind": "result",
            "commandId": cmd_id,
            "status": "succeeded",
            "result": {"blob": "c" * 135_000},
        },
        {
            "kind": "event",
            "id": str(uuid.uuid4()),
            "type": "voice.health",
            "data": {"ok": True},
            "extra": 2,
        },
        {
            "kind": "event",
            "id": str(uuid.uuid4()),
            "type": "voice.health",
            "data": {"blob": "d" * 9_000},
        },
    ]

    for bad_frame in bad_frames:
        async with websockets.connect(
            f"{live_gw.ws_base}/devices/{dev_id}/socket",
            additional_headers={"x-api-key": api_key},
        ) as ws:
            await ws.send(json.dumps(bad_frame))
            with pytest.raises(websockets.exceptions.ConnectionClosed) as cc:
                await ws.recv()
            assert cc.value.rcvd is not None
            assert cc.value.rcvd.code == 1008

    # Neither command nor events were mutated by any rejected WS frame
    assert (await gw.control.command(dev_id, cmd_id))["status"] == "pending"
    assert await gw.control.events(dev_id) == []


# ──────────────────────────────────────────────────────────────────────────
# 5. [MEDIUM — Concurrency / Resource Leak] ScreenClient closes WS on error
# ──────────────────────────────────────────────────────────────────────────


class _FakeBinarySocket:
    def __init__(self, frames: list[bytes]) -> None:
        self._frames = list(frames)
        self.close_calls: list[tuple[int, str]] = []
        self._unblock = asyncio.Event()

    async def send(self, message: bytes) -> None:
        return None

    async def recv(self) -> bytes:
        if self._frames:
            return self._frames.pop(0)
        await self._unblock.wait()
        raise websockets.exceptions.ConnectionClosed(None, None)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        self.close_calls.append((code, reason))
        self._unblock.set()


async def test_screen_client_closes_underlying_ws_on_demux_protocol_error() -> None:
    # 1. Fake socket: corrupted 76-byte video header with unknown codec ID 0xDEADBEEF
    bad_header = b"\x00" * 64 + struct.pack(">III", 0xDEADBEEF, 720, 1280)
    fake_ws = _FakeBinarySocket([encode_screen_video_frame(bad_header)])
    errors: list[BaseException] = []

    sc = ScreenClient(fake_ws, on_error=errors.append)
    info = await asyncio.wait_for(sc.closed, timeout=2.0)

    assert len(errors) == 1
    assert isinstance(errors[0], ValueError)
    assert info.code == 1002
    assert sc.is_closed
    # Underlying WS was proactively closed by _read_loop before close() was even called
    assert len(fake_ws.close_calls) == 1
    assert fake_ws.close_calls[0][0] == 1002

    with pytest.raises(ValueError):
        await sc.wait_video_metadata(timeout_s=1.0)

    # Calling close() afterward is idempotent and does not double-close _ws
    await sc.close()
    assert len(fake_ws.close_calls) == 1

    # 2. Defensive fallback: even if _closed was already marked True while _ws_closed is False,
    #    close() still closes the underlying WebSocket once.
    fallback_ws = _FakeBinarySocket([])
    sc2 = ScreenClient(fallback_ws)
    sc2._finalize_close(info)
    assert sc2.is_closed
    assert len(fallback_ws.close_calls) == 0
    await sc2.close(1000, "cleanup")
    assert len(fallback_ws.close_calls) == 1
    assert fallback_ws.close_calls[0] == (1000, "cleanup")

    # 3. Live WebSocket server: server sends corrupted video header and observes close 1002
    server_saw_close: asyncio.Future[int | None] = (
        asyncio.get_running_loop().create_future()
    )

    async def _bad_video_server(conn: ServerConnection) -> None:
        await conn.send(encode_screen_video_frame(bad_header))
        try:
            await conn.recv()
            if not server_saw_close.done():
                server_saw_close.set_result(None)
        except websockets.exceptions.ConnectionClosed as cc:
            if not server_saw_close.done():
                server_saw_close.set_result(
                    cc.rcvd.code if cc.rcvd is not None else None
                )

    async with ws_serve(_bad_video_server, "127.0.0.1", 0) as srv:
        port = srv.sockets[0].getsockname()[1]
        live_sc = await connect_screen_socket(f"ws://127.0.0.1:{port}/screen")
        try:
            closed_code = await asyncio.wait_for(server_saw_close, timeout=2.0)
            assert closed_code == 1002
            live_info = await asyncio.wait_for(live_sc.closed, timeout=2.0)
            assert live_info.code == 1002
        finally:
            await live_sc.close()


# ──────────────────────────────────────────────────────────────────────────
# 6. [LOW — Validation] Invalid errorCode / errorMessage / NUL bytes -> 400
# ──────────────────────────────────────────────────────────────────────────


async def _assert_sms_validation_against_gateway(
    base_url: str, gw: Gateway
) -> None:
    reg_a = await gw.control.register({"fcmToken": "tok-val-a"}, ["sms"])
    reg_b = await gw.control.register({"fcmToken": "tok-val-b"}, ["sms"])
    dev_a, key_a = reg_a.device.id, reg_a.api_key
    dev_b = reg_b.device.id

    sent_a = await gw.sender.send_sms(
        {
            "deviceId": dev_a,
            "recipients": ["+48500111222"],
            "message": "Status validation test",
        }
    )
    sent_b = await gw.sender.send_sms(
        {
            "deviceId": dev_b,
            "recipients": ["+48500333444"],
            "message": "Device B batch",
        }
    )
    sms_id = sent_a.sms_ids[0]
    batch_a_init = await gw._config.stores.sms.get_batch_by_id(sent_a.sms_batch_id)
    batch_b_init = await gw._config.stores.sms.get_batch_by_id(sent_b.sms_batch_id)
    assert batch_a_init is not None and batch_a_init.status == "pending"
    assert batch_b_init is not None and batch_b_init.status == "pending"

    async with httpx.AsyncClient(base_url=base_url) as client:
        # Cross-device batch IDOR -> 403
        r_idor = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={
                "smsId": sms_id,
                "smsBatchId": sent_b.sms_batch_id,
                "status": "failed",
            },
        )
        assert r_idor.status_code == 403

        # Invalid errorCode / errorMessage / status / *AtInMillis -> 400 (never 500!)
        bad_status_bodies: list[dict[str, Any]] = [
            {"smsId": sms_id, "status": "failed", "errorCode": 123},
            {"smsId": sms_id, "status": "failed", "errorCode": True},
            {"smsId": sms_id, "status": "failed", "errorCode": {"nested": 1}},
            {"smsId": sms_id, "status": "failed", "errorCode": ["E1"]},
            {"smsId": sms_id, "status": "failed", "errorCode": "E\x001"},
            {"smsId": sms_id, "status": "failed", "errorMessage": 456},
            {"smsId": sms_id, "status": "failed", "errorMessage": False},
            {"smsId": sms_id, "status": "failed", "errorMessage": {"m": 1}},
            {"smsId": sms_id, "status": "failed", "errorMessage": ["msg"]},
            {"smsId": sms_id, "status": "failed", "errorMessage": "bad\x00msg"},
            {"smsId": sms_id, "status": "failed\x00"},
            {"smsId": sms_id, "status": 123},
            {"smsId": sms_id, "status": True},
            {"smsId": sms_id, "status": "sent", "sentAtInMillis": True},
            {"smsId": sms_id, "status": "delivered", "deliveredAtInMillis": False},
            {"smsId": sms_id, "status": "failed", "failedAtInMillis": "1700000000000"},
            {"smsId": sms_id, "status": "failed", "failedAtInMillis": 1700000000.5},
        ]
        for body in bad_status_bodies:
            r = await client.patch(
                f"/devices/{dev_a}/sms-status",
                headers={"x-api-key": key_a},
                json=body,
            )
            assert r.status_code == 400, f"Expected 400 for {body!r}, got {r.status_code}: {r.text}"

        # Invalid receive-sms NUL bytes / non-string / bool-as-int -> 400 (never 500!)
        bad_receive_bodies: list[dict[str, Any]] = [
            {"sender": "+48\x00123", "message": "ok"},
            {"sender": "+48123", "message": "bad\x00text"},
            {"sender": "+48123", "message": "ok", "subject": "sub\x00j"},
            {"sender": "+48123", "message": "ok", "receivedAtInMillis": True},
            {"sender": "+48123", "message": "ok", "receivedAt": 12345},
        ]
        for body in bad_receive_bodies:
            r = await client.post(
                f"/devices/{dev_a}/receive-sms",
                headers={"x-api-key": key_a},
                json=body,
            )
            assert r.status_code == 400, f"Expected 400 for {body!r}, got {r.status_code}: {r.text}"

        # Valid failed status (with omitted smsBatchId) succeeds & rolls up batch to "failed"
        r_ok = await client.patch(
            f"/devices/{dev_a}/sms-status",
            headers={"x-api-key": key_a},
            json={
                "smsId": sms_id,
                "status": "failed",
                "failedAtInMillis": 1700000000000,
                "errorCode": "E_RADIO_OFF",
                "errorMessage": "Airplane mode enabled",
            },
        )
        assert r_ok.status_code == 200
        updated_sms = await gw._config.stores.sms.get_by_id(sms_id)
        assert updated_sms is not None
        assert updated_sms.status == "failed"
        assert updated_sms.error_code == "E_RADIO_OFF"
        assert updated_sms.error_message == "Airplane mode enabled"
        updated_batch = await gw._config.stores.sms.get_batch_by_id(
            sent_a.sms_batch_id
        )
        assert updated_batch is not None and updated_batch.status == "failed"


async def test_sms_status_and_receive_sms_validation_memory(
    live_gw: _LiveGateway,
) -> None:
    await _assert_sms_validation_against_gateway(live_gw.base_url, live_gw.gateway)


async def test_sms_status_and_receive_sms_validation_postgres() -> None:
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("SIMP_TEST_DATABASE_URL is not set")

    pool, stores, state = await open_postgres_adapter(dsn, min_size=1, max_size=4)
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )

        async def _ok_fcm(
            messages: list[dict[str, Any]], _dev_id: str | None = None
        ) -> FcmSendResponse:
            return FcmSendResponse(
                success_count=len(messages),
                failure_count=0,
                responses=[
                    FcmSingleResponse(success=True, message_id="pg-r1-msg")
                    for _ in messages
                ],
            )

        gw = create_gateway(
            GatewayConfig(
                stores=stores,
                state=state,
                server_secret="pg-r1-secret",
                fcm=FcmConfig(project_id="pg-r1-test", transport=_ok_fcm),
            )
        )
        base_url, srv, task = await _start_asgi_server(gw)
        try:
            await _assert_sms_validation_against_gateway(base_url, gw)
        finally:
            gw.stop()
            await _stop_asgi_server(srv, task)
    finally:
        await pool.close()
