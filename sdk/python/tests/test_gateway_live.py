from __future__ import annotations

import asyncio
import base64
from collections.abc import AsyncIterator
import hashlib
import json
from pathlib import Path
import socket
import struct
from typing import Any
import uuid

import httpx
import pytest
import uvicorn
import websockets

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    MAX_WS_PAYLOAD_BYTES,
    MemoryStateStore,
    MemoryStores,
    SimpClient,
    SimpClientError,
    build_video_header,
    build_video_packet,
    create_gateway,
    encode_screen_control_frame,
    encode_screen_video_frame,
    hash_api_key,
    verify_command_delivery,
    verify_webhook_signature,
)


class _LiveServer:
    def __init__(self, gateway: Gateway, base_url: str, server: uvicorn.Server, task: asyncio.Task[None]) -> None:
        self.gateway = gateway
        self.base_url = base_url
        self._server = server
        self._task = task

    @property
    def ws_base(self) -> str:
        return self.base_url.replace("http://", "ws://", 1)


@pytest.fixture
async def live_server() -> AsyncIterator[_LiveServer]:
    stores = MemoryStores()
    state = MemoryStateStore()
    wakes: list[dict[str, Any]] = []

    async def _fake_fcm(
        messages: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        wakes.extend(messages)
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="fcm-wake")
                for _ in messages
            ],
        )

    gateway = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="live-secret-123",
            fcm=FcmConfig(project_id="live-test", transport=_fake_fcm),
            screen_rendezvous_timeout_ms=2000,
            stream_rendezvous_timeout_ms=2000,
        )
    )

    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    sock.listen(128)
    port = sock.getsockname()[1]

    config = uvicorn.Config(
        gateway,
        host="127.0.0.1",
        port=port,
        log_level="critical",
        ws="websockets-sansio",
        ws_max_size=16 * 1024 * 1024,
    )
    server = uvicorn.Server(config)
    server.install_signal_handlers = lambda: None  # type: ignore[method-assign]
    task = asyncio.create_task(server.serve(sockets=[sock]))
    while not server.started:
        await asyncio.sleep(0.01)

    try:
        yield _LiveServer(gateway, f"http://127.0.0.1:{port}", server, task)
    finally:
        gateway.stop()
        server.should_exit = True
        try:
            await asyncio.wait_for(task, timeout=3.0)
        except Exception:
            task.cancel()
        sock.close()


async def test_live_rest_prefixes_limits_webhooks_and_sync_client(
    live_server: _LiveServer, tmp_path: Path
) -> None:
    secret = "live-secret-123"
    # Test under `/api/v1/sender` prefix AND `/gateway` prefix AND root
    async with AsyncSimpClient(
        f"{live_server.base_url}/api/v1/sender", server_secret=secret
    ) as admin:
        health = await admin.get_health()
        assert health == {"ok": True, "protocol": 1}

        enr = await admin.enroll(list(ALL_SCOPES))
        assert enr["setupLink"].startswith("simp://setup?url=")

        # Self-register device via enrollment token (without server secret!)
        async with AsyncSimpClient(f"{live_server.base_url}/gateway") as unauth:
            reg = await unauth.register_device(
                "fcm-phone-1",
                enrollment_token=enr["token"],
                brand="Google",
                model="Pixel 9",
            )
        dev_id = reg["id"]
        dev_key = reg["apiKey"]
        assert "apiKeyHash" not in reg

        # Reusing one-use enrollment token fails with 403
        async with AsyncSimpClient(live_server.base_url) as unauth2:
            with pytest.raises(SimpClientError) as reuse_err:
                await unauth2.register_device(
                    "fcm-phone-2", enrollment_token=enr["token"]
                )
            assert reuse_err.value.status == 403

        # Case-insensitive UUID path lookup works
        got_upper = await admin.get_device(dev_id.upper())
        assert got_upper["id"] == dev_id

        # 64 KiB body limit enforced with 413 on small routes
        async with httpx.AsyncClient() as raw_http:
            oversized_res = await raw_http.post(
                f"{live_server.base_url}/enrollments",
                headers={"x-server-secret": secret},
                json={"scopes": ["sms"], "pad": "x" * 70_000},
            )
            assert oversized_res.status_code == 413

            # Exact 131072 byte result accepted, 131073 rejected with 400
            c_ok = await admin.notifications_list(dev_id)
            base_res = {
                "commandId": c_ok["commandId"],
                "status": "succeeded",
                "result": {"d": ""},
            }
            pad_len = 131_072 - len(
                json.dumps(base_res, separators=(",", ":")).encode("utf-8")
            )
            exact_body = {
                "commandId": c_ok["commandId"],
                "status": "succeeded",
                "result": {"d": "r" * pad_len},
            }
            raw_exact = json.dumps(exact_body, separators=(",", ":")).encode("utf-8")
            assert len(raw_exact) == 131_072
            r_ok = await raw_http.post(
                f"{live_server.base_url}/devices/{dev_id}/results",
                headers={
                    "x-api-key": dev_key,
                    "content-type": "application/json",
                },
                content=raw_exact,
            )
            assert r_ok.status_code == 200

            c_over = await admin.notifications_list(dev_id)
            over_body = {
                "commandId": c_over["commandId"],
                "status": "succeeded",
                "result": {"d": "r" * (pad_len + 1)},
            }
            r_over = await raw_http.post(
                f"{live_server.base_url}/devices/{dev_id}/results",
                headers={"x-api-key": dev_key},
                json=over_body,
            )
            assert r_over.status_code == 400

        # SMS + MMS + Media out_path + live webhook HMAC delivery over local TCP receiver
        received_hooks: list[tuple[bytes, str, str]] = []

        async def _hook_asgi(scope: Any, receive: Any, send: Any) -> None:
            chunks = []
            while True:
                m = await receive()
                if m["type"] == "http.request":
                    chunks.append(m.get("body", b""))
                    if not m.get("more_body"):
                        break
            hdrs = {
                k.decode("latin-1").lower(): v.decode("latin-1")
                for k, v in scope.get("headers", [])
            }
            received_hooks.append(
                (
                    b"".join(chunks),
                    hdrs.get("x-anytech-signature", ""),
                    hdrs.get("x-anytech-event", ""),
                )
            )
            await send({"type": "http.response.start", "status": 200, "headers": []})
            await send({"type": "http.response.body", "body": b"ok", "more_body": False})

        wh_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        wh_sock.bind(("127.0.0.1", 0))
        wh_sock.listen(32)
        wh_port = wh_sock.getsockname()[1]
        wh_srv = uvicorn.Server(
            uvicorn.Config(_hook_asgi, log_level="critical", lifespan="off")
        )
        wh_srv.install_signal_handlers = lambda: None  # type: ignore[method-assign]
        wh_task = asyncio.create_task(wh_srv.serve(sockets=[wh_sock]))
        while not wh_srv.started:
            await asyncio.sleep(0.01)

        stop_wh = live_server.gateway.sender.start_webhook_delivery(interval_ms=40)
        try:
            wh_secret = "wh_live_hmac_secret_key_12345"
            wh = await admin.create_webhook(
                f"http://127.0.0.1:{wh_port}/hook",
                wh_secret,
                ["message.received", "notifications.posted"],
            )
            assert "signingSecret" not in wh

            # Phone reports inbound MMS + device event
            photo_path = tmp_path / "tiny.png"
            photo_bytes = b"\x89PNG\r\n\x1a\nSIMP-TEST"
            photo_path.write_bytes(photo_bytes)

            sent_mms = await admin.send_sms(
                dev_id,
                ["+48111222333"],
                "See attachment",
                subject="Snap",
                attach_paths=[photo_path],
            )
            sms_row = await admin.get_sms(dev_id, sent_mms["smsIds"][0])
            media_id = sms_row["attachments"][0]["id"]
            saved_media_out = tmp_path / "downloaded.png"
            media_meta = await admin.get_media(
                dev_id, media_id, out_path=saved_media_out
            )
            assert saved_media_out.read_bytes() == photo_bytes
            assert "data" not in media_meta

            async with AsyncSimpClient(
                live_server.base_url, api_key=dev_key
            ) as phone_http:
                await phone_http.receive_sms(
                    dev_id, "+48555666777", "Inbound ping"
                )
                await phone_http.publish_event(
                    dev_id,
                    str(uuid.uuid4()),
                    "notifications.posted",
                    {
                        "key": "0|com.chat|9",
                        "packageName": "com.chat",
                        "postTime": 1000,
                    },
                )

            # Wait up to 2s for background webhook delivery loop to deliver both events
            for _ in range(40):
                if len(received_hooks) >= 2:
                    break
                await asyncio.sleep(0.05)

            assert len(received_hooks) == 2
            for raw_body, sig, ev_name in received_hooks:
                assert verify_webhook_signature(wh_secret, raw_body, sig)
                parsed_hook = json.loads(raw_body.decode("utf-8"))
                assert parsed_hook["event"] == ev_name
        finally:
            stop_wh()
            wh_srv.should_exit = True
            await asyncio.wait_for(wh_task, timeout=2.0)
            wh_sock.close()

        # Test ui_screenshot with atomic non-clobber out_path
        shot_out = tmp_path / "shot.webp"
        img_bytes = b"RIFF\x10\x00\x00\x00WEBPVP8 "

        async def _phone_complete_screenshot() -> None:
            async with AsyncSimpClient(
                live_server.base_url, api_key=dev_key
            ) as phone_http:
                for _ in range(50):
                    pend = await phone_http.pending_commands(dev_id)
                    for d in pend:
                        env = verify_command_delivery(d, hash_api_key(dev_key))
                        if env["type"] == "ui.screenshot":
                            await phone_http.complete_command(
                                dev_id,
                                env["id"],
                                "succeeded",
                                result={
                                    "format": "webp",
                                    "mimeType": "image/webp",
                                    "width": 540,
                                    "height": 1200,
                                    "byteLength": len(img_bytes),
                                    "data": base64.b64encode(img_bytes).decode("ascii"),
                                },
                            )
                            return
                    await asyncio.sleep(0.02)

        completer = asyncio.create_task(_phone_complete_screenshot())
        shot_res = await admin.ui_screenshot(
            dev_id, out_path=shot_out, wait_ms=5000
        )
        await completer
        assert shot_res["status"] == "succeeded"
        assert shot_out.read_bytes() == img_bytes
        assert "data" not in shot_res["result"]

        # Clobbering existing shot_out fails fast before queuing a command
        with pytest.raises(FileExistsError):
            await admin.ui_screenshot(dev_id, out_path=shot_out)

    # Synchronous SimpClient wrapper check (run in worker thread so main event loop serves uvicorn!)
    def _run_sync_checks() -> tuple[dict[str, Any], list[dict[str, Any]]]:
        with SimpClient(live_server.base_url, server_secret=secret) as sync_client:
            return sync_client.get_stats(), sync_client.list_devices()

    stats, devs = await asyncio.to_thread(_run_sync_checks)
    assert stats["totalDeviceCount"] == 1
    assert devs[0]["id"] == dev_id


async def test_live_control_and_raw_audio_websockets(
    live_server: _LiveServer,
) -> None:
    secret = "live-secret-123"
    async with AsyncSimpClient(live_server.base_url, server_secret=secret) as admin:
        enr = await admin.enroll(["sms", "voice", "signals"])
        async with AsyncSimpClient(live_server.base_url) as unauth:
            reg = await unauth.register_device(
                "fcm-ws", enrollment_token=enr["token"]
            )
        dev_id = reg["id"]
        dev_key = reg["apiKey"]

        # Queue a command before socket connects
        queued = await admin.voice_preflight(dev_id)

        # Wrong key rejected on WS handshake with 403
        with pytest.raises(websockets.exceptions.InvalidStatus) as bad_ws:
            async with websockets.connect(
                f"{live_server.ws_base}/devices/{dev_id}/socket",
                additional_headers={"x-api-key": "sk_" + "0" * 32},
            ):
                pass
        assert bad_ws.value.response.status_code == 403

        # Audio WS before active raw voice.call fails with 409
        with pytest.raises(websockets.exceptions.InvalidStatus) as no_call_ws:
            async with websockets.connect(
                f"{live_server.ws_base}/devices/{dev_id}/audio/Call_CaseSensitive_1",
                additional_headers={"x-server-secret": secret},
            ):
                pass
        assert no_call_ws.value.response.status_code == 409

        # Connect owning device control socket
        async with websockets.connect(
            f"{live_server.ws_base}/devices/{dev_id}/socket",
            additional_headers={"x-api-key": dev_key},
        ) as ctrl_ws:
            await ctrl_ws.send(
                json.dumps(
                    {
                        "kind": "hello",
                        "capabilities": ["sms", "voice", "signals"],
                        "health": {"voice": {"enabled": True}},
                    }
                )
            )
            ready = json.loads(await ctrl_ws.recv())
            assert ready["kind"] == "ready"
            assert (await admin.get_capabilities(dev_id))["online"] is True

            # Queued command pushed immediately after hello
            cmd_frame = json.loads(await ctrl_ws.recv())
            env = verify_command_delivery(cmd_frame, hash_api_key(dev_key))
            assert env["id"] == queued["commandId"]

            # Complete over WS -> result.ack
            await ctrl_ws.send(
                json.dumps(
                    {
                        "kind": "result",
                        "commandId": env["id"],
                        "status": "succeeded",
                        "result": {"routes": ["TELEPHONY_RX", "TELEPHONY_TX"]},
                    }
                )
            )
            ack = json.loads(await ctrl_ws.recv())
            assert ack == {"kind": "result.ack", "commandId": env["id"]}

            # Report active raw voice call (preserving callId case!)
            call_id = "Call_CaseSensitive_1"
            ev_active_id = str(uuid.uuid4())
            await ctrl_ws.send(
                json.dumps(
                    {
                        "kind": "event",
                        "id": ev_active_id,
                        "type": "voice.call",
                        "data": {"callId": call_id, "state": "active", "mode": "raw"},
                    }
                )
            )
            ev_ack = json.loads(await ctrl_ws.recv())
            assert ev_ack == {"kind": "event.ack", "id": ev_active_id}

            # Pair device & consumer raw audio WebSockets and exchange 320-byte PCM frames
            pcm_up = bytes([i & 0xFF for i in range(320)])
            pcm_down = bytes([(255 - i) & 0xFF for i in range(320)])

            async with (
                websockets.connect(
                    f"{live_server.ws_base}/devices/{dev_id}/audio/{call_id}",
                    additional_headers={"x-api-key": dev_key},
                ) as dev_audio,
                websockets.connect(
                    f"{live_server.ws_base}/devices/{dev_id}/audio/{call_id}",
                    additional_headers={"x-server-secret": secret},
                ) as con_audio,
            ):
                # Duplicate consumer rejected with 409
                with pytest.raises(websockets.exceptions.InvalidStatus) as dup_audio:
                    async with websockets.connect(
                        f"{live_server.ws_base}/devices/{dev_id}/audio/{call_id}",
                        additional_headers={"x-server-secret": secret},
                    ):
                        pass
                assert dup_audio.value.response.status_code == 409

                await dev_audio.send(pcm_up)
                assert await con_audio.recv() == pcm_up

                await con_audio.send(pcm_down)
                assert await dev_audio.recv() == pcm_down

                # Wrong PCM size (100 bytes != 320) closes offending peer with 1008
                await con_audio.send(b"\x00" * 100)
                with pytest.raises(websockets.exceptions.ConnectionClosed) as bad_pcm:
                    await con_audio.recv()
                assert bad_pcm.value.rcvd is not None and bad_pcm.value.rcvd.code == 1008

            # Re-open audio pair and verify voice.call state="ended" closes both with 1000
            async with (
                websockets.connect(
                    f"{live_server.ws_base}/devices/{dev_id}/audio/{call_id}",
                    additional_headers={"x-api-key": dev_key},
                ) as dev_audio2,
                websockets.connect(
                    f"{live_server.ws_base}/devices/{dev_id}/audio/{call_id}",
                    additional_headers={"x-server-secret": secret},
                ) as con_audio2,
            ):
                await ctrl_ws.send(
                    json.dumps(
                        {
                            "kind": "event",
                            "id": str(uuid.uuid4()),
                            "type": "voice.call",
                            "data": {"callId": call_id, "state": "ended", "mode": "raw"},
                        }
                    )
                )
                await ctrl_ws.recv()  # event.ack
                with pytest.raises(websockets.exceptions.ConnectionClosed) as end_close:
                    await con_audio2.recv()
                assert end_close.value.rcvd is not None and end_close.value.rcvd.code == 1000
                with pytest.raises(websockets.exceptions.ConnectionClosed) as dev_end_close:
                    await dev_audio2.recv()
                assert dev_end_close.value.rcvd is not None and dev_end_close.value.rcvd.code == 1000

            # Oversized control WS frame (> MAX_WS_PAYLOAD_BYTES) closes with 1009
            await ctrl_ws.send("x" * (MAX_WS_PAYLOAD_BYTES + 1))
            with pytest.raises(websockets.exceptions.ConnectionClosed) as big_close:
                await ctrl_ws.recv()
            assert big_close.value.rcvd is not None and big_close.value.rcvd.code == 1009


async def test_live_screen_websocket_policies_and_screen_record(
    live_server: _LiveServer, tmp_path: Path
) -> None:
    secret = "live-secret-123"
    async with AsyncSimpClient(live_server.base_url, server_secret=secret) as admin:
        enr = await admin.enroll(["screen"])
        async with AsyncSimpClient(live_server.base_url) as unauth:
            reg = await unauth.register_device(
                "fcm-scr", enrollment_token=enr["token"]
            )
        dev_id = reg["id"]
        dev_key = reg["apiKey"]

        # 1. Interactive ScreenClient + simulated scrcpy phone peer
        sess_id = "scr_Interactive_1"
        await admin.screen_start(dev_id, session_id=sess_id, control=True)

        async with (
            websockets.connect(
                f"{live_server.ws_base}/devices/{dev_id}/screen/{sess_id}",
                additional_headers={"x-api-key": dev_key},
                max_size=4 * 1024 * 1024,
            ) as phone_scr,
            await admin.screen_connect(dev_id, sess_id, control=True) as viewer,
        ):
            # Phone sends 76-byte header + SPS/PPS + IDR frame
            hdr = build_video_header(
                device_name="PixelScreen", codec="h264", width=720, height=1280
            )
            pkt_cfg = build_video_packet(b"\x00\x00\x00\x01\x67\x42", configuration=True)
            pkt_idr = build_video_packet(
                b"\x00\x00\x00\x01\x65\xaa", pts_us=1000, keyframe=True
            )
            await phone_scr.send(encode_screen_video_frame(hdr + pkt_cfg + pkt_idr))

            meta = await viewer.wait_video_metadata()
            assert meta.device_name == "PixelScreen"
            assert (meta.codec, meta.width, meta.height) == ("h264", 720, 1280)
            p1 = await viewer.next_packet()
            p2 = await viewer.next_packet()
            assert p1 is not None and p1.configuration is True
            assert p2 is not None and p2.keyframe is True

            # Viewer sends tap + set_clipboard(sequence=99) and awaits phone's TYPE_ACK_CLIPBOARD
            async def _phone_handle_control() -> list[bytes]:
                frames = []
                for _ in range(3):  # tap DOWN, tap UP, set_clipboard
                    raw = await phone_scr.recv()
                    assert isinstance(raw, bytes) and raw[0] == 0x02
                    frames.append(raw[1:])
                    if raw[1] == 9:  # SET_CLIPBOARD
                        (_t, seq) = struct.unpack_from(">BQ", raw, 1)
                        ack_payload = struct.pack(">BQ", 1, seq)
                        await phone_scr.send(encode_screen_control_frame(ack_payload))
                return frames

            phone_ctrl_task = asyncio.create_task(_phone_handle_control())
            await viewer.tap(360, 640, 720, 1280)
            await viewer.set_clipboard("Hello phone!", paste=True, sequence=99, timeout_ms=3000)
            ctrl_received = await phone_ctrl_task
            assert len(ctrl_received) == 3

        # 2. Enforce control: false policy (consumer sending 0x02 closed with 1008)
        sess_ro = "scr_ViewOnly_02"
        await admin.screen_start(dev_id, session_id=sess_ro, control=False)
        async with (
            websockets.connect(
                f"{live_server.ws_base}/devices/{dev_id}/screen/{sess_ro}",
                additional_headers={"x-api-key": dev_key},
            ) as _phone_ro,
            websockets.connect(
                f"{live_server.ws_base}/devices/{dev_id}/screen/{sess_ro}",
                additional_headers={"x-server-secret": secret},
            ) as con_ro,
        ):
            await con_ro.send(b"\x02\x0b")  # rotateDevice control frame
            with pytest.raises(websockets.exceptions.ConnectionClosed) as ro_err:
                await con_ro.recv()
            assert ro_err.value.rcvd is not None and ro_err.value.rcvd.code == 1008

        # 3. Consumer sending 0x01 video frame is rejected with 1008, and >2 MiB frame rejected with 1009
        sess_bad = "scr_BadConsumer_3"
        async with websockets.connect(
            f"{live_server.ws_base}/devices/{dev_id}/screen/{sess_bad}",
            additional_headers={"x-server-secret": secret},
            max_size=4 * 1024 * 1024,
        ) as con_bad:
            await con_bad.send(b"\x01\xff")
            with pytest.raises(websockets.exceptions.ConnectionClosed) as vid_err:
                await con_bad.recv()
            assert vid_err.value.rcvd is not None and vid_err.value.rcvd.code == 1008

        sess_big = "scr_TooBigFrame_4"
        async with websockets.connect(
            f"{live_server.ws_base}/devices/{dev_id}/screen/{sess_big}",
            additional_headers={"x-api-key": dev_key},
            max_size=4 * 1024 * 1024,
        ) as dev_big:
            await dev_big.send(b"\x01" + (b"\x00" * 2_097_152))  # 2_097_153 bytes > 2 MiB
            with pytest.raises(websockets.exceptions.ConnectionClosed) as big_err:
                await dev_big.recv()
            assert big_err.value.rcvd is not None and big_err.value.rcvd.code == 1009

        # 4. Max 2 concurrent screen sessions per device -> 3rd gets 409
        async with (
            websockets.connect(
                f"{live_server.ws_base}/devices/{dev_id}/screen/scr_SlotA_1234",
                additional_headers={"x-api-key": dev_key},
            ),
            websockets.connect(
                f"{live_server.ws_base}/devices/{dev_id}/screen/scr_SlotB_1234",
                additional_headers={"x-api-key": dev_key},
            ),
        ):
            with pytest.raises(websockets.exceptions.InvalidStatus) as third_err:
                async with websockets.connect(
                    f"{live_server.ws_base}/devices/{dev_id}/screen/scr_SlotC_1234",
                    additional_headers={"x-api-key": dev_key},
                ):
                    pass
            assert third_err.value.response.status_code == 409

        # 5. End-to-end `screen_record` writing pure Annex-B .h264 (headers stripped!)
        sps = b"\x00\x00\x00\x01\x67\x64\x00\x1f"
        idr = b"\x00\x00\x00\x01\x65\x11\x22\x33"
        pframe = b"\x00\x00\x00\x01\x41\x44\x55"
        earlier_sessions = {sess_id, sess_ro}

        async def _simulated_phone_recorder() -> None:
            async with AsyncSimpClient(
                live_server.base_url, api_key=dev_key
            ) as phone_http:
                for _ in range(100):
                    pend = await phone_http.pending_commands(dev_id)
                    for d in pend:
                        env = verify_command_delivery(d, hash_api_key(dev_key))
                        if (
                            env["type"] == "screen.start"
                            and env["params"]["sessionId"] not in earlier_sessions
                        ):
                            rec_sid = env["params"]["sessionId"]
                            await phone_http.complete_command(
                                dev_id,
                                env["id"],
                                "succeeded",
                                result={
                                    "sessionId": rec_sid,
                                    "codec": "h264",
                                    "width": 576,
                                    "height": 1280,
                                    "control": False,
                                },
                            )
                            async with websockets.connect(
                                f"{live_server.ws_base}/devices/{dev_id}/screen/{rec_sid}",
                                additional_headers={"x-api-key": dev_key},
                            ) as p_ws:
                                await p_ws.send(
                                    encode_screen_video_frame(
                                        build_video_header(
                                            device_name="PhoneRec",
                                            codec="h264",
                                            width=576,
                                            height=1280,
                                        )
                                    )
                                )
                                await p_ws.send(
                                    encode_screen_video_frame(
                                        build_video_packet(sps, configuration=True)
                                    )
                                )
                                await p_ws.send(
                                    encode_screen_video_frame(
                                        build_video_packet(idr, pts_us=0, keyframe=True)
                                    )
                                )
                                await p_ws.send(
                                    encode_screen_video_frame(
                                        build_video_packet(pframe, pts_us=33_333, keyframe=False)
                                    )
                                )
                            return
                    await asyncio.sleep(0.02)

        out_h264 = tmp_path / "capture.h264"
        phone_rec_task = asyncio.create_task(_simulated_phone_recorder())
        rec_summary = await admin.screen_record(
            dev_id, out_h264, duration_ms=1500, codec="h264"
        )
        await phone_rec_task

        assert rec_summary["codec"] == "h264"
        assert rec_summary["width"] == 576
        assert rec_summary["height"] == 1280
        assert rec_summary["frames"] == 2
        assert rec_summary["keyframes"] == 1
        assert out_h264.read_bytes() == sps + idr + pframe


async def test_live_binary_http_streams_push_pull_install_truncation_and_revocation(
    live_server: _LiveServer, tmp_path: Path
) -> None:
    secret = "live-secret-123"
    async with AsyncSimpClient(live_server.base_url, server_secret=secret) as admin:
        enr = await admin.enroll(["data"])
        async with AsyncSimpClient(live_server.base_url) as unauth:
            reg = await unauth.register_device(
                "fcm-data", enrollment_token=enr["token"]
            )
        dev_id = reg["id"]
        dev_key = reg["apiKey"]

        # 1. End-to-end `files_push` + `apps_install`
        src_payload = b"SIMP-BINARY-PUSH-" * 5000
        src_file = tmp_path / "upload.bin"
        src_file.write_bytes(src_payload)

        apk_payload = b"PK\x03\x04FAKE-APK-STREAM" * 1000
        apk_file = tmp_path / "sample.apk"
        apk_file.write_bytes(apk_payload)

        async def _phone_data_worker(expected_type: str) -> bytes:
            async with (
                AsyncSimpClient(live_server.base_url, api_key=dev_key) as phone_http,
                httpx.AsyncClient() as raw_http,
            ):
                for _ in range(100):
                    pend = await phone_http.pending_commands(dev_id)
                    for d in pend:
                        env = verify_command_delivery(d, hash_api_key(dev_key))
                        if env["type"] == expected_type:
                            sid = env["params"]["streamId"]
                            res = await raw_http.get(
                                f"{live_server.base_url}/devices/{dev_id}/streams/{sid}",
                                headers={"x-api-key": dev_key, "Connection": "close"},
                            )
                            assert res.status_code == 200
                            body = res.content
                            digest = hashlib.sha256(body).hexdigest()
                            result_payload = (
                                {
                                    "path": env["params"]["path"],
                                    "streamId": sid,
                                    "size": len(body),
                                    "sha256": digest,
                                    "mode": "overwrite",
                                }
                                if expected_type == "data.files.push"
                                else {
                                    "installed": True,
                                    "packageName": "com.example.demo",
                                    "streamId": sid,
                                    "bytes": len(body),
                                }
                            )
                            await phone_http.complete_command(
                                dev_id, env["id"], "succeeded", result=result_payload
                            )
                            return body
                    await asyncio.sleep(0.02)
                raise AssertionError(f"Did not receive {expected_type}")

        push_worker = asyncio.create_task(_phone_data_worker("data.files.push"))
        push_res = await admin.files_push(dev_id, src_file, "/sdcard/upload.bin")
        assert await push_worker == src_payload
        assert push_res["bytes"] == len(src_payload)

        # Reusing burned streamId returns 409 Conflict
        burned_sid = push_res["streamId"]
        async with httpx.AsyncClient() as raw_http:
            r_burned = await raw_http.get(
                f"{live_server.base_url}/devices/{dev_id}/streams/{burned_sid}",
                headers={"x-server-secret": secret},
            )
            assert r_burned.status_code == 409

        install_worker = asyncio.create_task(_phone_data_worker("data.apps.install"))
        inst_res = await admin.apps_install(
            dev_id, apk_file, grant_runtime_permissions=True
        )
        assert await install_worker == apk_payload
        assert inst_res["result"]["packageName"] == "com.example.demo"

        # 2. End-to-end `files_pull` with SHA-256 verification (plus integrity mismatch unlink!)
        remote_bytes = b"REMOTE-PHONE-FILE-BYTES-" * 4096
        remote_sha = hashlib.sha256(remote_bytes).hexdigest()

        async def _phone_pull_sender(tamper_sha: bool = False) -> None:
            async with (
                AsyncSimpClient(live_server.base_url, api_key=dev_key) as phone_http,
                httpx.AsyncClient() as raw_http,
            ):
                for _ in range(100):
                    pend = await phone_http.pending_commands(dev_id)
                    for d in pend:
                        env = verify_command_delivery(d, hash_api_key(dev_key))
                        if env["type"] == "data.files.pull":
                            sid = env["params"]["streamId"]
                            put_res = await raw_http.put(
                                f"{live_server.base_url}/devices/{dev_id}/streams/{sid}",
                                headers={
                                    "x-api-key": dev_key,
                                    "Content-Type": "application/octet-stream",
                                    "Content-Length": str(len(remote_bytes)),
                                    "Connection": "close",
                                },
                                content=remote_bytes,
                            )
                            assert put_res.status_code == 200
                            await phone_http.complete_command(
                                dev_id,
                                env["id"],
                                "succeeded",
                                result={
                                    "path": env["params"]["path"],
                                    "streamId": sid,
                                    "size": len(remote_bytes),
                                    "sha256": ("0" * 64) if tamper_sha else remote_sha,
                                },
                            )
                            return
                    await asyncio.sleep(0.02)

        pulled_ok = tmp_path / "pulled_ok.bin"
        pull_sender1 = asyncio.create_task(_phone_pull_sender(tamper_sha=False))
        pull_res = await admin.files_pull(dev_id, "/sdcard/remote.bin", pulled_ok)
        await pull_sender1
        assert pulled_ok.read_bytes() == remote_bytes
        assert pull_res["sha256"] == remote_sha

        pulled_bad = tmp_path / "pulled_tampered.bin"
        pull_sender2 = asyncio.create_task(_phone_pull_sender(tamper_sha=True))
        with pytest.raises(RuntimeError, match="SHA-256 mismatch"):
            await admin.files_pull(dev_id, "/sdcard/remote.bin", pulled_bad)
        await pull_sender2
        assert not pulled_bad.exists()

        # 3. 5th concurrent stream on device returns 429, > 512 MiB Content-Length returns 413
        port = int(live_server.base_url.split(":")[-1])
        r413_reader, r413_writer = await asyncio.open_connection("127.0.0.1", port)
        r413_writer.write(
            (
                f"PUT /devices/{dev_id}/streams/stream_413_oversize_check HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{port}\r\n"
                f"x-server-secret: {secret}\r\n"
                f"Content-Type: application/octet-stream\r\n"
                f"Content-Length: 536870913\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("ascii")
        )
        await r413_writer.drain()
        status_line = await r413_reader.readline()
        r413_writer.close()
        await r413_writer.wait_closed()
        assert b" 413 " in status_line

        async with httpx.AsyncClient() as raw_http:

            waiting_tasks = [
                asyncio.create_task(
                    raw_http.get(
                        f"{live_server.base_url}/devices/{dev_id}/streams/stream_slot_wait_{i:04d}",
                        headers={"x-server-secret": secret},
                        timeout=3.0,
                    )
                )
                for i in range(4)
            ]
            await asyncio.sleep(0.08)
            r_429 = await raw_http.get(
                f"{live_server.base_url}/devices/{dev_id}/streams/stream_slot_wait_fifth",
                headers={"x-server-secret": secret},
            )
            assert r_429.status_code == 429
            for t in waiting_tasks:
                t.cancel()
            await asyncio.gather(*waiting_tasks, return_exceptions=True)

        await asyncio.sleep(0.05)

        # 4. Mid-stream writer truncation / Content-Length mismatch MUST error GET stream (never clean EOF!)
        trunc_sid = "stream_truncation_test_01"

        async def _truncated_put_writer() -> None:
            await asyncio.sleep(0.05)
            # Raw TCP socket declaring Content-Length: 10000, writing 100 bytes, then closing!
            url_parts = live_server.base_url.split(":")
            port = int(url_parts[-1])
            _reader, writer = await asyncio.open_connection("127.0.0.1", port)
            req_head = (
                f"PUT /devices/{dev_id}/streams/{trunc_sid} HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{port}\r\n"
                f"x-api-key: {dev_key}\r\n"
                f"Content-Type: application/octet-stream\r\n"
                f"Content-Length: 10000\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("ascii")
            writer.write(req_head + (b"A" * 100))
            await writer.drain()
            writer.close()
            await writer.wait_closed()

        writer_abort_task = asyncio.create_task(_truncated_put_writer())
        async with httpx.AsyncClient() as raw_http:
            with pytest.raises(httpx.HTTPError):
                async with raw_http.stream(
                    "GET",
                    f"{live_server.base_url}/devices/{dev_id}/streams/{trunc_sid}",
                    headers={"x-server-secret": secret, "Connection": "close"},
                ) as get_stream:
                    assert get_stream.status_code == 200
                    async for _chunk in get_stream.aiter_bytes():
                        pass
        await writer_abort_task

        # 5. Mid-stream `data` grant revocation aborts active transfer on both GET and PUT!
        revoke_sid = "stream_revoke_midflight_01"
        chunk_sent_event = asyncio.Event()
        release_more = asyncio.Event()

        async def _slow_chunked_put() -> httpx.Response:
            async def _gen() -> AsyncIterator[bytes]:
                yield b"first-chunk-before-revoke"
                chunk_sent_event.set()
                await release_more.wait()
                yield b"second-chunk"

            async with httpx.AsyncClient() as raw_http:
                return await raw_http.put(
                    f"{live_server.base_url}/devices/{dev_id}/streams/{revoke_sid}",
                    headers={
                        "x-api-key": dev_key,
                        "Content-Type": "application/octet-stream",
                        "Connection": "close",
                    },
                    content=_gen(),
                )

        async def _reader_expect_abort() -> None:
            async with httpx.AsyncClient() as raw_http:
                with pytest.raises(httpx.HTTPError):
                    async with raw_http.stream(
                        "GET",
                        f"{live_server.base_url}/devices/{dev_id}/streams/{revoke_sid}",
                        headers={"x-server-secret": secret, "Connection": "close"},
                    ) as gs:
                        async for _c in gs.aiter_bytes():
                            pass

        put_t = asyncio.create_task(_slow_chunked_put())
        get_t = asyncio.create_task(_reader_expect_abort())
        await asyncio.wait_for(chunk_sent_event.wait(), timeout=3.0)
        await asyncio.sleep(0.05)

        # Revoke "data" grant mid-transfer!
        await admin.set_scopes(dev_id, ["sms"])
        release_more.set()

        await get_t
        try:
            put_resp = await put_t
            assert put_resp.status_code == 403
        except httpx.HTTPError:
            pass
