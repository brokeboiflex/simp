from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
import json
import os
from pathlib import Path
import socket
from typing import Any
import uuid

import httpx
import pytest
import uvicorn
import websockets

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    Device,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    GatewayConfig,
    Media,
    MemoryStateStore,
    MemoryStores,
    MmsAttachment,
    PageMeta,
    SimpClientError,
    Sms,
    SmsBatch,
    SmsBatchWithMessages,
    Stats,
    WebhookNotification,
    WebhookSubscription,
    create_gateway,
    hash_api_key,
    utc_now,
    verify_command_delivery,
)


def test_domain_wire_roundtrip_all_models() -> None:
    now = utc_now()
    dev = Device(
        id=str(uuid.uuid4()),
        enabled=True,
        fcm_token="tok",
        api_key_hash="f" * 64,
        brand="Google",
        manufacturer="Google",
        model="Pixel",
        app_version_code=3,
        sim_card_count=1,
        sent_sms_count=5,
        received_sms_count=2,
        created_at=now,
        updated_at=now,
    )
    assert Device.from_wire(dev.to_wire()).id == dev.id

    att = MmsAttachment(
        id=str(uuid.uuid4()),
        content_type="image/webp",
        name="shot.webp",
        size=1024,
    )
    assert MmsAttachment.from_wire(att.to_wire()) == att

    media = Media(
        id=att.id,
        device_id=dev.id,
        content_type="image/webp",
        name="shot.webp",
        size=4,
        data="AAAA",
        created_at=now,
    )
    assert Media.from_wire(media.to_wire()).data == "AAAA"

    batch = SmsBatch(
        id=str(uuid.uuid4()),
        device_id=dev.id,
        message="Bulk",
        recipient_count=2,
        recipient_preview="+481 and +482",
        status="completed",
        created_at=now,
        updated_at=now,
    )
    sms = Sms(
        id=str(uuid.uuid4()),
        device_id=dev.id,
        sms_batch_id=batch.id,
        type="SENT",
        status="delivered",
        message="Hi",
        subject="Subj",
        attachments=[att],
        recipient="+481",
        metadata={"simNumber": 1},
        created_at=now,
        updated_at=now,
    )
    bwm = SmsBatchWithMessages(batch=batch, messages=[sms])
    parsed_bwm = SmsBatchWithMessages.from_wire(bwm.to_wire())
    assert parsed_bwm.batch.id == batch.id
    assert parsed_bwm.messages[0].attachments == [att]

    sub = WebhookSubscription(
        id=str(uuid.uuid4()),
        is_active=True,
        events=["message.received"],
        delivery_url="https://example.com/hook",
        signing_secret="secret",
        created_at=now,
        updated_at=now,
    )
    assert WebhookSubscription.from_wire(sub.to_wire()).delivery_url == sub.delivery_url

    notif = WebhookNotification(
        id=str(uuid.uuid4()),
        webhook_subscription_id=sub.id,
        event="message.received",
        payload={"event": "message.received", "smsId": sms.id},
        sms_id=sms.id,
        created_at=now,
        updated_at=now,
    )
    assert WebhookNotification.from_wire(notif.to_wire()).sms_id == sms.id

    meta = PageMeta(page=1, limit=50, total=120, total_pages=3)
    assert PageMeta.from_wire(meta.to_wire()) == meta

    st = Stats(total_sent_sms_count=10, total_received_sms_count=4, total_device_count=2)
    assert Stats.from_wire(st.to_wire()) == st


@pytest.fixture
async def live_url() -> AsyncIterator[str]:
    stores = MemoryStores()
    state = MemoryStateStore()

    async def _fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[FcmSingleResponse(success=True, message_id="ok") for _ in msgs],
        )

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="edge-secret",
            fcm=FcmConfig(project_id="edge", transport=_fcm),
            screen_rendezvous_timeout_ms=1500,
            stream_rendezvous_timeout_ms=1500,
        )
    )
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    sock.listen(128)
    port = sock.getsockname()[1]
    srv = uvicorn.Server(
        uvicorn.Config(
            gw,
            host="127.0.0.1",
            port=port,
            log_level="critical",
            ws="websockets-sansio",
            ws_max_size=16 * 1024 * 1024,
        )
    )
    srv.install_signal_handlers = lambda: None  # type: ignore[method-assign]
    task = asyncio.create_task(srv.serve(sockets=[sock]))
    while not srv.started:
        await asyncio.sleep(0.01)
    try:
        yield f"http://127.0.0.1:{port}"
    finally:
        gw.stop()
        srv.should_exit = True
        try:
            await asyncio.wait_for(task, timeout=3.0)
        except Exception:
            task.cancel()
        sock.close()


async def test_client_all_command_helpers_with_auto_responder_and_symlink_safety(
    live_url: str, tmp_path: Path
) -> None:
    ws_base = live_url.replace("http://", "ws://", 1)
    async with AsyncSimpClient(live_url, server_secret="edge-secret") as admin:
        enr = await admin.enroll(list(ALL_SCOPES))
        async with AsyncSimpClient(live_url) as unauth:
            reg = await unauth.register_device(
                "fcm-all", enrollment_token=enr["token"]
            )
        dev_id = reg["id"]
        dev_key = reg["apiKey"]
        key_hash = hash_api_key(dev_key)

        # Connect simulated phone control socket that auto-completes every command
        stop_phone = asyncio.Event()
        executed_types: list[str] = []

        async def _phone_loop() -> None:
            async with websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers={"x-api-key": dev_key},
            ) as ws:
                await ws.send(
                    json.dumps(
                        {
                            "kind": "hello",
                            "capabilities": list(ALL_SCOPES),
                            "health": {},
                        }
                    )
                )
                while not stop_phone.is_set():
                    try:
                        raw = await asyncio.wait_for(ws.recv(), timeout=0.1)
                    except asyncio.TimeoutError:
                        continue
                    except websockets.exceptions.ConnectionClosed:
                        break
                    msg = json.loads(raw)
                    if msg.get("kind") == "command":
                        env = verify_command_delivery(msg, key_hash)
                        executed_types.append(env["type"])
                        await ws.send(
                            json.dumps(
                                {
                                    "kind": "result",
                                    "commandId": env["id"],
                                    "status": "succeeded",
                                    "result": {"ok": True, "type": env["type"]},
                                }
                            )
                        )

        phone_task = asyncio.create_task(_phone_loop())
        await asyncio.sleep(0.05)

        try:
            # Exercise every non-streaming typed helper on AsyncSimpClient with wait_ms!
            calls = [
                await admin.sms_unseal(
                    dev_id,
                    enabled=True,
                    max_count=999999,
                    interval_ms=1,
                    wait_ms=3000,
                ),
                await admin.voice_preflight(dev_id, wait_ms=3000),
                await admin.voice_configure(
                    dev_id,
                    host="pbx.example.com",
                    username="u1",
                    password="p1",
                    inbound_number="100",
                    port=5061,
                    sim_number=1,
                    wait_ms=3000,
                ),
                await admin.voice_dial(
                    dev_id, "+48123456789", "sip", sip_target="100", wait_ms=3000
                ),
                await admin.voice_answer(dev_id, "c-1", wait_ms=3000),
                await admin.voice_dtmf(dev_id, "c-1", "5", wait_ms=3000),
                await admin.voice_hangup(dev_id, "c-1", wait_ms=3000),
                await admin.notifications_list(
                    dev_id, package_name="com.app", limit=10, wait_ms=3000
                ),
                await admin.notifications_dismiss(dev_id, "0|com.app|1", wait_ms=3000),
                await admin.notifications_action(
                    dev_id, "0|com.app|1", 0, reply_text="Thanks!", wait_ms=3000
                ),
                await admin.notifications_configure(
                    dev_id, deny_packages=["com.ads"], max_text_length=200, wait_ms=3000
                ),
                await admin.signals_status(dev_id, wait_ms=3000),
                await admin.signals_call_log(dev_id, type="incoming", limit=10, wait_ms=3000),
                await admin.signals_sms_log(dev_id, box="inbox", limit=10, wait_ms=3000),
                await admin.ui_tree(dev_id, format="compact", wait_ms=3000),
                await admin.ui_find(dev_id, textContains="Login", wait_ms=3000),
                await admin.ui_tap(dev_id, x=100, y=200, wait_ms=3000),
                await admin.ui_type(dev_id, text="hello", mode="replace", wait_ms=3000),
                await admin.ui_scroll(dev_id, "down", steps=2, wait_ms=3000),
                await admin.ui_gesture(
                    dev_id,
                    [{"points": [{"x": 10, "y": 10}], "durationMs": 100}],
                    wait_ms=3000,
                ),
                await admin.ui_global(dev_id, "home", wait_ms=3000),
                await admin.ui_wait(dev_id, state="idle", timeoutMs=1000, wait_ms=3000),
                await admin.ui_service(dev_id, True, wait_ms=3000),
                await admin.screen_start(dev_id, session_id="scr_Helper_01", wait_ms=3000),
                await admin.screen_stop(dev_id, "scr_Helper_01", wait_ms=3000),
                await admin.contacts_list(dev_id, query="Bob", wait_ms=3000),
                await admin.contacts_upsert(
                    dev_id,
                    "Bob",
                    phones=[{"number": "+48111222333"}],
                    wait_ms=3000,
                ),
                await admin.contacts_delete(dev_id, "lookup-bob", wait_ms=3000),
                await admin.clipboard_get(dev_id, wait_ms=3000),
                await admin.clipboard_set(dev_id, "clip-text", wait_ms=3000),
                await admin.files_list(dev_id, "/sdcard", wait_ms=3000),
                await admin.files_stat(dev_id, "/sdcard/a.txt", wait_ms=3000),
                await admin.files_mkdir(dev_id, "/sdcard/newdir", wait_ms=3000),
                await admin.files_delete(dev_id, "/sdcard/a.txt", wait_ms=3000),
                await admin.apps_list(dev_id, include_system=False, wait_ms=3000),
                await admin.apps_launch(dev_id, "com.example.app", wait_ms=3000),
                await admin.apps_uninstall(dev_id, "com.example.app", wait_ms=3000),
            ]
            assert all(r["status"] == "succeeded" for r in calls)
            assert len(executed_types) == 37

            # Broken symlink destination MUST be rejected (os.path.lexists / lstat check!)
            dangling_link = tmp_path / "dangling_link.bin"
            os.symlink(tmp_path / "nonexistent_target", dangling_link)
            with pytest.raises(FileExistsError):
                await admin.files_pull(dev_id, "/sdcard/x", dangling_link)
            with pytest.raises(FileExistsError):
                await admin.ui_screenshot(dev_id, out_path=dangling_link)
            with pytest.raises(FileExistsError):
                await admin.screen_record(dev_id, dangling_link)
        finally:
            stop_phone.set()
            await phone_task


async def test_stream_early_reader_disconnect_and_ws_revocation_teardowns(
    live_url: str,
) -> None:
    ws_base = live_url.replace("http://", "ws://", 1)
    async with AsyncSimpClient(live_url, server_secret="edge-secret") as admin:
        enr = await admin.enroll(["sms", "screen", "data"])
        async with AsyncSimpClient(live_url) as unauth:
            reg = await unauth.register_device(
                "fcm-edge", enrollment_token=enr["token"]
            )
        dev_id = reg["id"]
        dev_key = reg["apiKey"]

        # 1. Early GET reader disconnect causes PUT sender to fail with 502 Bad Gateway (never false 200!)
        sid = "stream_early_reader_drop_01"
        first_chunk_read = asyncio.Event()

        async def _dropping_reader() -> None:
            async with httpx.AsyncClient() as raw_http:
                async with raw_http.stream(
                    "GET",
                    f"{live_url}/devices/{dev_id}/streams/{sid}",
                    headers={"x-server-secret": "edge-secret", "Connection": "close"},
                ) as gs:
                    async for chunk in gs.aiter_bytes():
                        if chunk:
                            first_chunk_read.set()
                            break  # Disconnect early before EOF!

        async def _slow_writer() -> int:
            async def _chunks() -> AsyncIterator[bytes]:
                yield b"chunk-1"
                await first_chunk_read.wait()
                await asyncio.sleep(0.1)
                for _ in range(10):
                    yield b"x" * 65536
                    await asyncio.sleep(0.02)

            async with httpx.AsyncClient() as raw_http:
                res = await raw_http.put(
                    f"{live_url}/devices/{dev_id}/streams/{sid}",
                    headers={
                        "x-api-key": dev_key,
                        "Content-Type": "application/octet-stream",
                        "Connection": "close",
                    },
                    content=_chunks(),
                )
                return res.status_code

        reader_t = asyncio.create_task(_dropping_reader())
        writer_t = asyncio.create_task(_slow_writer())
        await reader_t
        try:
            put_status = await writer_t
            assert put_status == 502
        except httpx.HTTPError:
            # Connection closed while writing body after 502 response is also non-200 failure
            pass

        # 2. Screen session event state="ended" closes open screen WebSockets with 1000,
        #    and revoking "screen" grant closes open screen WebSockets with 1008.
        async with (
            websockets.connect(
                f"{ws_base}/devices/{dev_id}/screen/scr_EndEv_01",
                additional_headers={"x-api-key": dev_key},
            ) as dev_scr,
            websockets.connect(
                f"{ws_base}/devices/{dev_id}/screen/scr_EndEv_01",
                additional_headers={"x-server-secret": "edge-secret"},
            ) as con_scr,
        ):
            async with AsyncSimpClient(live_url, api_key=dev_key) as phone_http:
                await phone_http.publish_event(
                    dev_id,
                    str(uuid.uuid4()),
                    "screen.session",
                    {"sessionId": "scr_EndEv_01", "state": "ended"},
                )
            with pytest.raises(websockets.exceptions.ConnectionClosed) as c1:
                await con_scr.recv()
            assert c1.value.rcvd is not None and c1.value.rcvd.code == 1000
            with pytest.raises(websockets.exceptions.ConnectionClosed) as c2:
                await dev_scr.recv()
            assert c2.value.rcvd is not None and c2.value.rcvd.code == 1000

        async with websockets.connect(
            f"{ws_base}/devices/{dev_id}/screen/scr_Revoke_02",
            additional_headers={"x-api-key": dev_key},
        ) as dev_scr2:
            await admin.set_scopes(dev_id, ["sms"])
            with pytest.raises(websockets.exceptions.ConnectionClosed) as c3:
                await dev_scr2.recv()
            assert c3.value.rcvd is not None and c3.value.rcvd.code == 1008

        # 3. Socket replacement closes older control socket with 1000, and admin disable revokes key (409 on re-enable)
        ws1 = await websockets.connect(
            f"{ws_base}/devices/{dev_id}/socket",
            additional_headers={"x-api-key": dev_key},
        )
        ws2 = await websockets.connect(
            f"{ws_base}/devices/{dev_id}/socket",
            additional_headers={"x-api-key": dev_key},
        )
        with pytest.raises(websockets.exceptions.ConnectionClosed) as rep_close:
            await ws1.recv()
        assert rep_close.value.rcvd is not None and rep_close.value.rcvd.code == 1000

        # Admin disable revokes API key, pushes empty-grants ready frame, and tears down ws2
        await admin.update_device(dev_id, enabled=False)
        revoke_ready = json.loads(await ws2.recv())
        assert revoke_ready["kind"] == "ready" and revoke_ready["grants"] == []
        with pytest.raises(websockets.exceptions.ConnectionClosed) as dis_close:
            await ws2.recv()
        assert dis_close.value.rcvd is not None and dis_close.value.rcvd.code == 1000

        with pytest.raises(SimpClientError) as reenable_err:
            await admin.update_device(dev_id, enabled=True)
        assert reenable_err.value.status == 409
