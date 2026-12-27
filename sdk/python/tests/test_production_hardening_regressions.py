from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Awaitable
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import socket
import struct
import threading
from typing import Any
import uuid

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
import httpx
import pytest
import uvicorn
import websockets

from simp import (
    ALL_SCOPES,
    AndroidMotionEventAction,
    AsyncSimpClient,
    ControlPlane,
    FcmClient,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    HttpError,
    MemoryStateStore,
    MemoryStores,
    ScreenClient,
    ScrcpyControlMessageType,
    SenderConfig,
    SimpClient,
    build_video_header,
    create_gateway,
    create_sender,
    deliver_due_webhooks_once,
    enqueue_device_event_webhook,
    parse_video_header,
    wake_message,
)
from simp.abstractions import (
    ListSmsOptions,
    MemorySmsStore,
    NewMedia,
    NewSms,
    NewSmsBatch,
    NewWebhookSubscription,
    SmsBatchUpdate,
    SmsUpdate,
    Stores,
    WebhookNotificationUpdate,
)
from simp.adapters.postgres import open_postgres_adapter
from simp.domain import MmsAttachment, Paginated, Sms, SmsBatch, StoredMedia

DEFAULT_PG_URL = "postgresql://simp:simp@127.0.0.1:55439/simp_py_test"


async def _start_uvicorn(
    app: Any,
) -> tuple[str, int, uvicorn.Server, asyncio.Task[None], socket.socket]:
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
    return f"http://127.0.0.1:{port}", port, srv, task, sock


async def _stop_uvicorn(
    srv: uvicorn.Server, task: asyncio.Task[None], sock: socket.socket
) -> None:
    srv.should_exit = True
    try:
        await asyncio.wait_for(task, timeout=5.0)
    finally:
        sock.close()


def _ok_fcm_transport(
    messages: list[dict[str, Any]], _dev_id: str | None = None
) -> Awaitable[FcmSendResponse]:
    async def _run() -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(messages),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="hardening-fcm")
                for _ in messages
            ],
        )

    return _run()


# ──────────────────────────────────────────────────────────────────────────
# 1. F-06 & F-07: 200-trial concurrent SMS status races + batch lifecycle
# ──────────────────────────────────────────────────────────────────────────


async def _run_200_trial_sms_status_stress(stores: Stores) -> None:
    events_log: list[tuple[str, str, str]] = []

    def _on_sms_event(ev: str, row: Sms) -> None:
        events_log.append((row.id, ev, row.status))

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=MemoryStateStore(),
            server_secret="stress-secret",
            fcm=FcmConfig(project_id="stress-proj", transport=_ok_fcm_transport),
            on_event=_on_sms_event,
        )
    )
    try:
        reg = await gw.control.register({"fcmToken": "tok-stress"}, ["sms"])
        dev_id = reg.device.id
        reg_df = await gw.control.register({"fcmToken": "tok-stress-df"}, ["sms"])
        dev_df = reg_df.device.id
        reg_dup = await gw.control.register({"fcmToken": "tok-stress-dup"}, ["sms"])
        dev_dup = reg_dup.device.id

        await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/sms-stress",
                "signingSecret": "whsec_stress_key",
                "events": [
                    "message.sent",
                    "message.delivered",
                    "message.failed",
                    "message.status",
                ],
            }
        )

        # Validate status whitelist rejects arbitrary status strings with 400
        bad_send = await gw.sender.send_sms(
            {"deviceId": dev_id, "recipients": ["+48500000000"], "message": "chk"}
        )
        chk_sms_id = bad_send.sms_ids[0]
        chk_batch = await stores.sms.get_batch_by_id(bad_send.sms_batch_id)
        assert chk_batch is not None and chk_batch.status == "pending"

        for invalid_status in ("garbage", "queued", "received", "in_progress"):
            with pytest.raises(HttpError) as bad_err:
                await gw.sender.update_sms_status(
                    {
                        "deviceId": dev_id,
                        "smsId": chk_sms_id,
                        "status": invalid_status,
                    }
                )
            assert bad_err.value.status == 400

        # ── 200 trials: concurrent `delivered` + `sent` ────────────────────
        sent_batch = await gw.sender.send_bulk_sms(
            {
                "deviceId": dev_id,
                "messageTemplate": "race-ds",
                "messages": [
                    {"message": f"ds-{i}", "recipients": [f"+486001{i:05d}"]}
                    for i in range(200)
                ],
            }
        )
        ds_ids = sent_batch.sms_ids
        assert len(ds_ids) == 200
        b_ds_before = await stores.sms.get_batch_by_id(sent_batch.sms_batch_id)
        assert b_ds_before is not None and b_ds_before.status == "pending"

        regressions_ds = 0
        for idx, sid in enumerate(ds_ids):
            coro_deliv = gw.sender.update_sms_status(
                {
                    "deviceId": dev_id,
                    "smsId": sid,
                    "status": "delivered",
                    "deliveredAtInMillis": 1700000002000,
                }
            )
            coro_sent = gw.sender.update_sms_status(
                {
                    "deviceId": dev_id,
                    "smsId": sid,
                    "status": "sent",
                    "sentAtInMillis": 1700000001000,
                }
            )
            if idx % 2 == 0:
                await asyncio.gather(coro_deliv, coro_sent)
            else:
                await asyncio.gather(coro_sent, coro_deliv)

            row = await stores.sms.get_by_id(sid)
            assert row is not None
            if (
                row.status != "delivered"
                or row.delivered_at
                != datetime.fromtimestamp(1700000002.0, tz=timezone.utc)
                or row.sent_at
                != datetime.fromtimestamp(1700000001.0, tz=timezone.utc)
                or row.failed_at is not None
            ):
                regressions_ds += 1
        assert regressions_ds == 0

        b_ds_after = await stores.sms.get_batch_by_id(sent_batch.sms_batch_id)
        assert b_ds_after is not None
        assert b_ds_after.status == "completed"
        assert b_ds_after.success_count == 200
        assert b_ds_after.failure_count == 0
        assert b_ds_after.completed_at is not None

        # ── 200 trials: concurrent `delivered` + `failed` ──────────────────
        df_batch = await gw.sender.send_bulk_sms(
            {
                "deviceId": dev_df,
                "messageTemplate": "race-df",
                "messages": [
                    {"message": f"df-{i}", "recipients": [f"+486002{i:05d}"]}
                    for i in range(200)
                ],
            }
        )
        df_ids = df_batch.sms_ids
        dual_timestamps = 0
        bad_terminal_state = 0

        for idx, sid in enumerate(df_ids):
            c_deliv = gw.sender.update_sms_status(
                {
                    "deviceId": dev_df,
                    "smsId": sid,
                    "status": "delivered",
                    "deliveredAtInMillis": 1700000010000,
                }
            )
            c_fail = gw.sender.update_sms_status(
                {
                    "deviceId": dev_df,
                    "smsId": sid,
                    "status": "failed",
                    "failedAtInMillis": 1700000015000,
                    "errorCode": "E_CARRIER",
                    "errorMessage": "Carrier rejected",
                }
            )
            if idx % 2 == 0:
                await asyncio.gather(c_deliv, c_fail)
            else:
                await asyncio.gather(c_fail, c_deliv)

            row = await stores.sms.get_by_id(sid)
            assert row is not None
            if (row.delivered_at is not None and row.failed_at is not None) or (
                row.delivered_at is None and row.failed_at is None
            ):
                dual_timestamps += 1
            if row.status == "delivered":
                if (
                    row.failed_at is not None
                    or row.error_code is not None
                    or row.error_message is not None
                ):
                    bad_terminal_state += 1
            elif row.status == "failed":
                if (
                    row.delivered_at is not None
                    or row.error_code != "E_CARRIER"
                    or row.error_message != "Carrier rejected"
                ):
                    bad_terminal_state += 1
            else:
                bad_terminal_state += 1

        assert dual_timestamps == 0
        assert bad_terminal_state == 0

        b_df_after = await stores.sms.get_batch_by_id(df_batch.sms_batch_id)
        assert b_df_after is not None
        assert b_df_after.success_count + b_df_after.failure_count == 200
        assert b_df_after.completed_at is not None
        expected_df_status = (
            "failed" if b_df_after.failure_count == 200 else "completed"
        )
        assert b_df_after.status == expected_df_status

        # ── 200 trials: duplicate `sent` + `sent` and `delivered` + `delivered` ──
        dup_batch = await gw.sender.send_bulk_sms(
            {
                "deviceId": dev_dup,
                "messageTemplate": "race-dup",
                "messages": [
                    {"message": f"dup-{i}", "recipients": [f"+486003{i:05d}"]}
                    for i in range(200)
                ],
            }
        )
        dup_ids = dup_batch.sms_ids
        for sid in dup_ids:
            await asyncio.gather(
                gw.sender.update_sms_status(
                    {
                        "deviceId": dev_dup,
                        "smsId": sid,
                        "status": "sent",
                        "sentAtInMillis": 1700000020000,
                    }
                ),
                gw.sender.update_sms_status(
                    {
                        "deviceId": dev_dup,
                        "smsId": sid,
                        "status": "sent",
                        "sentAtInMillis": 1700000020000,
                    }
                ),
            )
            await asyncio.gather(
                gw.sender.update_sms_status(
                    {
                        "deviceId": dev_dup,
                        "smsId": sid,
                        "status": "delivered",
                        "deliveredAtInMillis": 1700000025000,
                    }
                ),
                gw.sender.update_sms_status(
                    {
                        "deviceId": dev_dup,
                        "smsId": sid,
                        "status": "delivered",
                        "deliveredAtInMillis": 1700000025000,
                    }
                ),
            )

        # Collect all webhook notifications across pages
        all_notifs = []
        page_num = 1
        while True:
            p = await gw.sender.list_notifications({"page": page_num, "limit": 200})
            all_notifs.extend(p.data)
            if page_num >= p.meta.total_pages or not p.data:
                break
            page_num += 1

        by_sms: dict[str, list[str]] = {}
        for n in all_notifs:
            if n.sms_id is not None:
                by_sms.setdefault(n.sms_id, []).append(n.event)

        events_by_sms: dict[str, list[str]] = {}
        for sid, ev_name, _st in events_log:
            events_by_sms.setdefault(sid, []).append(ev_name)

        # Every `delivered + failed` trial must emit EXACTLY ONE webhook & ONE on_event!
        for sid in df_ids:
            assert len(by_sms.get(sid, [])) == 1
            assert len(events_by_sms.get(sid, [])) == 1
            assert by_sms[sid][0] in ("message.delivered", "message.failed")
            assert events_by_sms[sid] == by_sms[sid]

        # Every `delivered + sent` trial must emit message.delivered ONCE (and message.sent at most ONCE)
        for sid in ds_ids:
            wh_evs = list(reversed(by_sms.get(sid, [])))
            assert wh_evs.count("message.delivered") == 1
            assert wh_evs.count("message.sent") <= 1
            assert len(wh_evs) == len(set(wh_evs))
            assert set(events_by_sms.get(sid, [])) == set(wh_evs)
            assert len(events_by_sms.get(sid, [])) == len(wh_evs)

        # Every `sent+sent` then `delivered+delivered` trial must emit EXACTLY ["message.sent", "message.delivered"]
        for sid in dup_ids:
            wh_dup = list(reversed(by_sms.get(sid, [])))
            assert wh_dup == ["message.sent", "message.delivered"]
            assert events_by_sms.get(sid, []) == [
                "message.sent",
                "message.delivered",
            ]

        # ── MMS batch rollup settles on `"sent"` (`spec/data-model.md:157`) ──
        import base64

        png_b64 = base64.b64encode(b"\x89PNG\r\n\x1a\nMMS").decode("ascii")
        mms_batch_res = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48700111222"],
                "message": "MMS settles on sent",
                "attachments": [{"contentType": "image/png", "data": png_b64}],
            }
        )
        mms_b0 = await stores.sms.get_batch_by_id(mms_batch_res.sms_batch_id)
        assert mms_b0 is not None and mms_b0.status == "pending"

        await gw.sender.update_sms_status(
            {
                "deviceId": dev_id,
                "smsId": mms_batch_res.sms_ids[0],
                "status": "sent",
                "sentAtInMillis": 1700000030000,
            }
        )
        mms_b1 = await stores.sms.get_batch_by_id(mms_batch_res.sms_batch_id)
        assert mms_b1 is not None
        assert mms_b1.status == "completed"
        assert mms_b1.success_count == 1
        assert mms_b1.failure_count == 0
        assert mms_b1.completed_at is not None
    finally:
        gw.stop()


async def test_200_trial_concurrent_sms_status_stress_memory() -> None:
    await _run_200_trial_sms_status_stress(MemoryStores())


async def test_200_trial_concurrent_sms_status_stress_postgres() -> None:
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, _state = await open_postgres_adapter(dsn, min_size=2, max_size=10)
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )
        await _run_200_trial_sms_status_stress(stores)
    finally:
        await pool.close()


async def test_custom_sms_store_without_transition_status_uses_per_device_lock_and_partial_dispatch_failure() -> None:
    class _LegacyCustomSmsStore:
        """Wraps MemorySmsStore WITHOUT exposing `transition_status` to test fallback lock."""

        def __init__(self) -> None:
            self._inner = MemorySmsStore()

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
            await asyncio.sleep(0.001)  # widen race window if unlocked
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

    base = MemoryStores()
    custom_stores = Stores(
        devices=base.devices,
        sms=_LegacyCustomSmsStore(),
        webhooks=base.webhooks,
    )

    class _PartialFailTransport:
        supports_mms = False

        async def send_each(
            self, messages: list[dict[str, Any]], device_id: str | None = None
        ) -> FcmSendResponse:
            from simp import FcmErrorInfo

            resps = [
                FcmSingleResponse(success=True, message_id="m0"),
                FcmSingleResponse(
                    success=False, error=FcmErrorInfo(message="tok-err")
                ),
            ]
            return FcmSendResponse(
                success_count=1, failure_count=1, responses=resps[: len(messages)]
            )

    sender = create_sender(
        SenderConfig(
            stores=custom_stores,
            server_secret="sec",
            fcm=FcmConfig(project_id="p"),
            sms_transport=_PartialFailTransport(),
        )
    )
    reg = await sender.register_device({"fcmToken": "tok-custom"})
    dev_id = reg.device.id
    await sender.create_webhook(
        {
            "deliveryUrl": "https://hooks.example.test/custom",
            "signingSecret": "sec",
            "events": ["message.sent", "message.delivered", "message.failed"],
        }
    )

    sent = await sender.send_sms(
        {
            "deviceId": dev_id,
            "recipients": ["+48111000111", "+48111000222"],
            "message": "Partial dispatch",
        }
    )
    b_init = (await sender.get_sms_batch(dev_id, sent.sms_batch_id)).batch
    assert b_init.status == "pending"
    assert b_init.failure_count == 1
    assert b_init.success_count == 0

    sms0 = sent.sms_ids[0]
    await asyncio.gather(
        sender.update_sms_status(
            {
                "deviceId": dev_id,
                "smsId": sms0,
                "status": "delivered",
                "deliveredAtInMillis": 2000,
            }
        ),
        sender.update_sms_status(
            {
                "deviceId": dev_id,
                "smsId": sms0,
                "status": "failed",
                "failedAtInMillis": 3000,
            }
        ),
    )
    final_row = await sender.get_sms(dev_id, sms0)
    assert (final_row.delivered_at is not None) ^ (final_row.failed_at is not None)
    b_final = (await sender.get_sms_batch(dev_id, sent.sms_batch_id)).batch
    assert b_final.status in ("completed", "failed")
    assert b_final.completed_at is not None


# ──────────────────────────────────────────────────────────────────────────
# 2. F-01 & F-12: 640-1024 KB stream reader disconnect/reset & ASGI routing
# ──────────────────────────────────────────────────────────────────────────


async def test_640_to_1024_kb_stream_reader_reset_mid_transfer_and_eof_returns_502() -> None:
    stores = MemoryStores()
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=MemoryStateStore(),
            server_secret="stream-sec",
            fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
            stream_rendezvous_timeout_ms=3000,
        )
    )
    base_url, port, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register({"fcmToken": "t"}, ["data"])
        dev_id, api_key = reg.device.id, reg.api_key

        # 1. Live Uvicorn TCP RST across 640 KB, 768 KB, 1024 KB (fixed Content-Length & chunked)
        for total_kb, read_kb in (
            (640, 64),
            (640, 320),
            (768, 384),
            (1024, 512),
            (1024, 768),
        ):
            for with_cl in (True, False):
                sid = f"stream_rst_{total_kb}_{read_kb}_{int(with_cl)}_test"
                payload = b"S" * (total_kb * 1024)
                reader_ready = asyncio.Event()
                reader_reset_done = asyncio.Event()

                async def _resetting_reader(
                    sid: str = sid, read_kb: int = read_kb
                ) -> None:
                    r, w = await asyncio.open_connection("127.0.0.1", port)
                    req = (
                        f"GET /devices/{dev_id}/streams/{sid} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        "x-server-secret: stream-sec\r\n"
                        "Connection: close\r\n\r\n"
                    )
                    w.write(req.encode("ascii"))
                    await w.drain()
                    reader_ready.set()
                    await r.readexactly(read_kb * 1024)
                    raw_s = w.get_extra_info("socket")
                    raw_s.setsockopt(
                        socket.SOL_SOCKET,
                        socket.SO_LINGER,
                        struct.pack("ii", 1, 0),
                    )
                    w.close()
                    reader_reset_done.set()

                async def _raw_put_status(
                    sid: str = sid,
                    payload: bytes = payload,
                    with_cl: bool = with_cl,
                    read_kb: int = read_kb,
                ) -> tuple[int, str]:
                    await reader_ready.wait()
                    pr, pw = await asyncio.open_connection("127.0.0.1", port)
                    try:
                        if with_cl:
                            head = (
                                f"PUT /devices/{dev_id}/streams/{sid} HTTP/1.1\r\n"
                                f"Host: 127.0.0.1:{port}\r\n"
                                f"x-api-key: {api_key}\r\n"
                                "Content-Type: application/octet-stream\r\n"
                                f"Content-Length: {len(payload)}\r\n"
                                "Connection: close\r\n\r\n"
                            )
                        else:
                            head = (
                                f"PUT /devices/{dev_id}/streams/{sid} HTTP/1.1\r\n"
                                f"Host: 127.0.0.1:{port}\r\n"
                                f"x-api-key: {api_key}\r\n"
                                "Content-Type: application/octet-stream\r\n"
                                "Transfer-Encoding: chunked\r\n"
                                "Connection: close\r\n\r\n"
                            )
                        pw.write(head.encode("ascii"))
                        await pw.drain()
                        status_line_task = asyncio.create_task(pr.readline())
                        sent_kb = 0
                        try:
                            for off in range(0, len(payload), 65536):
                                if status_line_task.done():
                                    break
                                piece = payload[off : off + 65536]
                                if with_cl:
                                    pw.write(piece)
                                else:
                                    pw.write(
                                        f"{len(piece):x}\r\n".encode("ascii")
                                        + piece
                                        + b"\r\n"
                                    )
                                await pw.drain()
                                sent_kb += 64
                                if sent_kb >= read_kb + 64:
                                    await reader_reset_done.wait()
                                    await asyncio.sleep(0.01)
                            if not with_cl and not status_line_task.done():
                                pw.write(b"0\r\n\r\n")
                                await pw.drain()
                        except (BrokenPipeError, ConnectionResetError):
                            pass
                        raw_status_line = await asyncio.wait_for(
                            status_line_task, timeout=3.0
                        )
                        status_line = raw_status_line.decode(
                            "latin-1", errors="replace"
                        ).strip()
                        code = int(status_line.split(" ")[1])
                        return code, status_line
                    finally:
                        pw.close()

                _, (put_code, put_text) = await asyncio.gather(
                    _resetting_reader(), _raw_put_status()
                )
                assert put_code == 502, (
                    f"Expected 502 for total={total_kb}KB read={read_kb}KB cl={with_cl}, "
                    f"got {put_code}: {put_text}"
                )

        assert gw._streams == {}

        # 2. Direct ASGI simultaneous q_task + disconnect_task completion (mid-stream, at EOF, and receive() error)
        for mode in ("both_done_chunk", "both_done_eof_chunked", "recv_exception"):
            sid_asgi = f"stream_asgi_race_{mode[:16]:_<16}"
            chunk_640k = b"Z" * (640 * 1024)
            trigger_disc = asyncio.Event()
            raise_in_recv = mode == "recv_exception"

            async def _get_recv() -> dict[str, Any]:
                await trigger_disc.wait()
                if raise_in_recv:
                    raise RuntimeError("ASGI transport receive failure")
                return {"type": "http.disconnect"}

            chunks_seen = 0

            async def _get_send(msg: dict[str, Any]) -> None:
                nonlocal chunks_seen
                if msg.get("type") == "http.response.body":
                    body = msg.get("body", b"")
                    if body:
                        chunks_seen += 1
                        if mode in ("both_done_chunk", "recv_exception") and chunks_seen == 5:
                            trigger_disc.set()
                    elif not msg.get("more_body", True) and mode == "both_done_eof_chunked":
                        trigger_disc.set()

            put_idx = 0
            put_msgs: list[dict[str, Any]] = []

            async def _put_recv() -> dict[str, Any]:
                nonlocal put_idx
                if put_idx < 10:
                    put_idx += 1
                    return {
                        "type": "http.request",
                        "body": chunk_640k[(put_idx - 1) * 65536 : put_idx * 65536],
                        "more_body": put_idx < 10,
                    }
                await asyncio.sleep(5)
                return {"type": "http.disconnect"}

            async def _put_send(msg: dict[str, Any]) -> None:
                put_msgs.append(msg)

            get_scope = {
                "type": "http",
                "asgi": {"version": "3.0"},
                "method": "GET",
                "path": f"/devices/{dev_id}/streams/{sid_asgi}",
                "query_string": b"",
                "headers": [(b"x-server-secret", b"stream-sec")],
            }
            put_hdrs = [
                (b"x-api-key", api_key.encode("ascii")),
                (b"content-type", b"application/octet-stream"),
            ]
            if mode != "both_done_eof_chunked":
                put_hdrs.append((b"content-length", str(len(chunk_640k)).encode("ascii")))
            put_scope = {
                "type": "http",
                "asgi": {"version": "3.0"},
                "method": "PUT",
                "path": f"/devices/{dev_id}/streams/{sid_asgi}",
                "query_string": b"",
                "headers": put_hdrs,
            }

            await asyncio.wait_for(
                asyncio.gather(
                    gw(get_scope, _get_recv, _get_send),
                    gw(put_scope, _put_recv, _put_send),
                ),
                timeout=3.0,
            )
            assert int(put_msgs[0]["status"]) == 502, f"mode={mode} got {put_msgs}"
            assert gw._streams == {}

        # 3. Direct ASGI simultaneous q_task + disconnect_task when extra bytes arrive past Content-Length -> 400
        sid_extra_both = "stream_asgi_both_done_extra_400"
        disc_at_exact = asyncio.Event()

        async def _get_recv_extra() -> dict[str, Any]:
            await disc_at_exact.wait()
            return {"type": "http.disconnect"}

        async def _get_send_extra(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and msg.get("body") == b"1234":
                disc_at_exact.set()

        extra_step = 0
        extra_put_msgs: list[dict[str, Any]] = []

        async def _put_recv_extra() -> dict[str, Any]:
            nonlocal extra_step
            extra_step += 1
            if extra_step == 1:
                return {"type": "http.request", "body": b"1234", "more_body": True}
            if extra_step == 2:
                await disc_at_exact.wait()
                return {"type": "http.request", "body": b"EXTRA", "more_body": False}
            await asyncio.sleep(5)
            return {"type": "http.disconnect"}

        async def _put_send_extra(msg: dict[str, Any]) -> None:
            extra_put_msgs.append(msg)

        await asyncio.wait_for(
            asyncio.gather(
                gw(
                    {
                        "type": "http",
                        "asgi": {"version": "3.0"},
                        "method": "GET",
                        "path": f"/devices/{dev_id}/streams/{sid_extra_both}",
                        "query_string": b"",
                        "headers": [(b"x-server-secret", b"stream-sec")],
                    },
                    _get_recv_extra,
                    _get_send_extra,
                ),
                gw(
                    {
                        "type": "http",
                        "asgi": {"version": "3.0"},
                        "method": "PUT",
                        "path": f"/devices/{dev_id}/streams/{sid_extra_both}",
                        "query_string": b"",
                        "headers": [
                            (b"x-api-key", api_key.encode("ascii")),
                            (b"content-type", b"application/octet-stream"),
                            (b"content-length", b"4"),
                        ],
                    },
                    _put_recv_extra,
                    _put_send_extra,
                ),
            ),
            timeout=3.0,
        )
        assert int(extra_put_msgs[0]["status"]) == 400
        assert gw._streams == {}
    finally:
        gw.stop()
        await _stop_uvicorn(srv, task, sock)


async def test_asgi_routing_single_percent_decode_query_first_wins_and_empty_event() -> None:
    stores = MemoryStores()
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=MemoryStateStore(),
            server_secret="route-sec",
            fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
        )
    )
    try:
        reg = await gw.control.register(
            {"fcmToken": "t"}, list(ALL_SCOPES)
        )
        dev_id, api_key = reg.device.id, reg.api_key

        # 1. raw_path double-encoding protection: `%252F` decodes ONCE to `%2F`, and `%2F` stays 1 segment `a/b`
        from simp.gateway import _route_parts

        _, parts_double = _route_parts(
            {
                "raw_path": f"/devices/{dev_id}/audio/call%252Fid?foo=1".encode("ascii"),
                "path": f"/devices/{dev_id}/audio/call%2Fid",
            }
        )
        assert parts_double == ["devices", dev_id, "audio", "call%2Fid"]

        _, parts_single_slash = _route_parts(
            {
                "raw_path": f"/devices/{dev_id}/audio/call%2Fid".encode("ascii"),
                "path": f"/devices/{dev_id}/audio/call/id",
            }
        )
        assert parts_single_slash == ["devices", dev_id, "audio", "call/id"]

        # Fallback when raw_path is absent: already-decoded scope["path"] is NOT unquoted a second time
        _, parts_fallback = _route_parts(
            {"path": f"/devices/{dev_id}/audio/call%2Fid"}
        )
        assert parts_fallback == ["devices", dev_id, "audio", "call%2Fid"]

        # %00 in raw_path or \x00 in path rejected with 400 on HTTP and WebSocket
        for bad_raw in (b"/devices/%00", f"/devices/{dev_id}/audio/c%00id".encode("ascii")):
            http_out: list[dict[str, Any]] = []

            async def _noop_recv() -> dict[str, Any]:
                return {"type": "http.request", "body": b"", "more_body": False}

            async def _http_send(msg: dict[str, Any]) -> None:
                http_out.append(msg)

            await gw(
                {
                    "type": "http",
                    "method": "GET",
                    "raw_path": bad_raw,
                    "path": "/devices/\x00",
                    "query_string": b"",
                    "headers": [(b"x-server-secret", b"route-sec")],
                },
                _noop_recv,
                _http_send,
            )
            assert http_out[0]["status"] == 400

            ws_out: list[dict[str, Any]] = []
            ws_sent_connect = False

            async def _ws_recv() -> dict[str, Any]:
                nonlocal ws_sent_connect
                if not ws_sent_connect:
                    ws_sent_connect = True
                    return {"type": "websocket.connect"}
                return {"type": "websocket.disconnect"}

            async def _ws_send(msg: dict[str, Any]) -> None:
                ws_out.append(msg)

            await gw(
                {
                    "type": "websocket",
                    "raw_path": bad_raw,
                    "path": "/devices/\x00",
                    "query_string": b"",
                    "headers": [(b"x-api-key", api_key.encode("ascii"))],
                    "extensions": {"websocket.http.response": {}},
                },
                _ws_recv,
                _ws_send,
            )
            assert ws_out[0]["status"] == 400

        # 2. Query first-value-wins (`?limit=1&limit=50`) and empty `?event=` on GET /webhooks/notifications
        sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/q",
                "signingSecret": "sec",
                "events": ["message.received", "signals.status"],
            }
        )
        await gw.sender.receive_sms(
            {"deviceId": dev_id, "sender": "+48111", "message": "m1"}
        )
        await gw.sender.receive_sms(
            {"deviceId": dev_id, "sender": "+48222", "message": "m2"}
        )

        base_url, _port, srv, task, sock = await _start_uvicorn(gw)
        try:
            async with httpx.AsyncClient(base_url=base_url) as client:
                r = await client.get(
                    f"/webhooks/notifications?event=&limit=1&limit=50&page=1&page=2&webhookSubscriptionId={sub.id}",
                    headers={"x-server-secret": "route-sec"},
                )
                assert r.status_code == 200
                data = r.json()["data"]
                assert data["meta"]["total"] == 2
                assert data["meta"]["limit"] == 1
                assert data["meta"]["page"] == 1
                assert len(data["data"]) == 1
        finally:
            await _stop_uvicorn(srv, task, sock)
    finally:
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 3. F-04 & F-08: Webhook URL validation, 302 SSRF block, 4KiB cap, SKIP LOCKED
# ──────────────────────────────────────────────────────────────────────────


async def _assert_webhook_hardening(stores: Stores) -> None:
    sender = create_sender(
        SenderConfig(
            stores=stores,
            server_secret="wh-sec",
            fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
        )
    )
    # 1. Invalid deliveryUrl schemes / missing host rejected with 400 on create and update
    for bad_url in (
        "ftp://example.com/hook",
        "file:///etc/passwd",
        "javascript:alert(1)",
        "ws://example.com/ws",
        "http:///missing-host",
        "https://",
        "/relative/hook",
        "example.com/no-scheme",
        "http://example.com:99999/bad-port",
        "https://example.com/space in url",
    ):
        with pytest.raises(HttpError) as c_err:
            await sender.create_webhook(
                {
                    "deliveryUrl": bad_url,
                    "signingSecret": "sec",
                    "events": ["message.received"],
                }
            )
        assert c_err.value.status == 400

    valid_wh = await sender.create_webhook(
        {
            "deliveryUrl": "https://hooks.example.test/valid",
            "signingSecret": "sec",
            "events": ["message.received"],
        }
    )
    for bad_url in ("ftp://example.com/h", "http:///nohost", "not-a-url"):
        with pytest.raises(HttpError) as u_err:
            await sender.update_webhook(valid_wh.id, {"deliveryUrl": bad_url})
        assert u_err.value.status == 400
    await sender.update_webhook(valid_wh.id, {"isActive": False})

    # 2. Custom httpx.AsyncClient(follow_redirects=True) 302 rejection + multi-MB streaming bounded at 4 KiB
    ssrf_hits = 0
    stream_chunks_emitted = 0
    srv_closing = [False]

    async def _webhook_target_asgi(scope: Any, receive: Any, send: Any) -> None:
        nonlocal ssrf_hits, stream_chunks_emitted
        if scope.get("type") == "lifespan":
            while True:
                msg = await receive()
                if msg["type"] == "lifespan.startup":
                    await send({"type": "lifespan.startup.complete"})
                elif msg["type"] == "lifespan.shutdown":
                    await send({"type": "lifespan.shutdown.complete"})
                    return
        while True:
            m = await receive()
            if m["type"] == "http.request" and not m.get("more_body", False):
                break
            if m["type"] == "http.disconnect":
                return
        path = scope.get("path", "")
        if path == "/redirect":
            port = scope["server"][1]
            await send(
                {
                    "type": "http.response.start",
                    "status": 302,
                    "headers": [
                        (
                            b"location",
                            f"http://127.0.0.1:{port}/ssrf-internal".encode("ascii"),
                        )
                    ],
                }
            )
            await send({"type": "http.response.body", "body": b"redirecting"})
        elif path == "/ssrf-internal":
            ssrf_hits += 1
            await send({"type": "http.response.start", "status": 200, "headers": []})
            await send({"type": "http.response.body", "body": b"leaked"})
        elif path == "/giant-stream":
            await send(
                {
                    "type": "http.response.start",
                    "status": 200,
                    "headers": [(b"content-type", b"application/octet-stream")],
                }
            )
            # Attempt to stream 16 MiB in 4 KiB chunks; client must disconnect right after 4 KiB!
            try:
                cycle = getattr(send, "__self__", None)
                for i in range(4096):
                    if getattr(cycle, "disconnected", False) or srv_closing[0]:
                        break
                    stream_chunks_emitted += 1
                    await send(
                        {
                            "type": "http.response.body",
                            "body": b"G" * 4096,
                            "more_body": i < 4095,
                        }
                    )
                    await asyncio.sleep(0.001)
            except Exception:
                return
        elif path == "/count-once":
            ssrf_hits += 1
            await asyncio.sleep(0.01)
            await send({"type": "http.response.start", "status": 200, "headers": []})
            await send({"type": "http.response.body", "body": b"ok"})

    wh_url, _port, srv, task, sock = await _start_uvicorn(_webhook_target_asgi)
    try:
        dev_id = str(uuid.uuid4())
        redir_sub = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["signals.status"],
                delivery_url=f"{wh_url}/redirect",
                signing_secret="redir-sec",
            )
        )
        await enqueue_device_event_webhook(
            stores.webhooks,
            dev_id,
            {
                "id": str(uuid.uuid4()),
                "sequence": 1,
                "type": "signals.status",
                "data": {},
                "createdAt": 1000,
            },
        )
        # Inject an httpx.AsyncClient explicitly configured with follow_redirects=True!
        async with httpx.AsyncClient(follow_redirects=True) as dangerous_client:
            delivered_redir = await deliver_due_webhooks_once(
                stores.webhooks, http_client=dangerous_client
            )
        assert delivered_redir == 0
        assert ssrf_hits == 0
        await stores.webhooks.update_subscription(
            redir_sub.id,
            patch=type(
                "_P",
                (),
                {
                    "is_active": False,
                    "events": valid_wh.events,
                    "delivery_url": redir_sub.delivery_url,
                    "signing_secret": "redir-sec",
                },
            )(),  # type: ignore[arg-type]
        )

        # Giant 16 MiB streaming 200 OK response bounded to ~4 KiB
        giant_sub = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["voice.health"],
                delivery_url=f"{wh_url}/giant-stream",
                signing_secret="giant-sec",
            )
        )
        await enqueue_device_event_webhook(
            stores.webhooks,
            dev_id,
            {
                "id": str(uuid.uuid4()),
                "sequence": 2,
                "type": "voice.health",
                "data": {},
                "createdAt": 2000,
            },
        )
        async with httpx.AsyncClient(follow_redirects=True) as client:
            delivered_giant = await deliver_due_webhooks_once(
                stores.webhooks, http_client=client
            )
        assert delivered_giant == 1
        # Server tried to emit 4096 chunks (16 MiB), but stream closed well before 64 chunks!
        assert stream_chunks_emitted < 64
        _ = giant_sub

        # 3. Concurrent workers claiming due notifications deliver each notification EXACTLY ONCE
        ssrf_hits = 0
        once_sub = await stores.webhooks.create_subscription(
            NewWebhookSubscription(
                events=["notifications.removed"],
                delivery_url=f"{wh_url}/count-once",
                signing_secret="once-sec",
            )
        )
        for seq in range(1, 26):
            await enqueue_device_event_webhook(
                stores.webhooks,
                dev_id,
                {
                    "id": str(uuid.uuid4()),
                    "sequence": 100 + seq,
                    "type": "notifications.removed",
                    "data": {},
                    "createdAt": 3000 + seq,
                },
            )

        async with httpx.AsyncClient() as shared_client:
            counts = await asyncio.gather(
                *(
                    deliver_due_webhooks_once(
                        stores.webhooks,
                        http_client=shared_client,
                        batch_limit=5,
                    )
                    for _ in range(12)
                )
            )
        assert sum(counts) == 25
        assert ssrf_hits == 25

        # Delivered rows ignore late update_notification attempts (never resurrect next_delivery_attempt_at!)
        notifs_page = await stores.webhooks.list_notifications()
        delivered_notif = next(
            n
            for n in notifs_page.data
            if n.webhook_subscription_id == once_sub.id
        )
        assert delivered_notif.delivered_at is not None
        assert delivered_notif.next_delivery_attempt_at is None
        await stores.webhooks.update_notification(
            delivered_notif.id,
            WebhookNotificationUpdate(
                next_delivery_attempt_at=datetime.now(timezone.utc),
                delivery_attempt_count=99,
            ),
        )
        rechecked = next(
            n
            for n in (await stores.webhooks.list_notifications()).data
            if n.id == delivered_notif.id
        )
        assert rechecked.next_delivery_attempt_at is None
        assert rechecked.delivery_attempt_count == 1
    finally:
        srv_closing[0] = True
        await _stop_uvicorn(srv, task, sock)


async def test_webhook_hardening_and_concurrent_claim_memory() -> None:
    await _assert_webhook_hardening(MemoryStores())


async def test_webhook_hardening_and_concurrent_claim_postgres() -> None:
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, _state = await open_postgres_adapter(dsn, min_size=2, max_size=10)
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )
        await _assert_webhook_hardening(stores)
    finally:
        await pool.close()


# ──────────────────────────────────────────────────────────────────────────
# 4. F-09: Socket revocation mid-await, duplicate voice.call, HTTP audio close
# ──────────────────────────────────────────────────────────────────────────


async def test_ws_revocation_inflight_duplicate_call_event_and_http_call_end_closes_audio() -> None:
    event_hook_entered = asyncio.Event()
    release_event_hook = asyncio.Event()
    hold_next_event = False

    async def _on_dev_event(_dev_id: str, ev: dict[str, Any]) -> None:
        if hold_next_event and ev.get("type") == "voice.call":
            event_hook_entered.set()
            await release_event_hook.wait()

    gw = create_gateway(
        GatewayConfig(
            stores=MemoryStores(),
            state=MemoryStateStore(),
            server_secret="ws-sec",
            fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
            on_device_event=_on_dev_event,
        )
    )
    base_url, _port, srv, task, sock = await _start_uvicorn(gw)
    ws_base = base_url.replace("http://", "ws://", 1)
    try:
        reg = await gw.control.register({"fcmToken": "t"}, list(ALL_SCOPES))
        dev_id, api_key = reg.device.id, reg.api_key

        # 1. Active raw call + open device/consumer `/audio/{callId}` sockets closed via HTTP POST /events fallback!
        active_ev_id = str(uuid.uuid4())
        async with websockets.connect(
            f"{ws_base}/devices/{dev_id}/socket",
            additional_headers={"x-api-key": api_key},
        ) as ctrl_ws:
            await ctrl_ws.send(
                json.dumps(
                    {
                        "kind": "event",
                        "id": active_ev_id,
                        "type": "voice.call",
                        "data": {
                            "callId": "call-http-fallback-1",
                            "state": "active",
                            "mode": "raw",
                        },
                    }
                )
            )
            ack = json.loads(await ctrl_ws.recv())
            assert ack == {"kind": "event.ack", "id": active_ev_id}
            assert gw._active_calls.get(dev_id) == ("call-http-fallback-1", "raw")

            async with (
                websockets.connect(
                    f"{ws_base}/devices/{dev_id}/audio/call-http-fallback-1",
                    additional_headers={"x-api-key": api_key},
                ) as dev_audio,
                websockets.connect(
                    f"{ws_base}/devices/{dev_id}/audio/call-http-fallback-1",
                    additional_headers={"x-server-secret": "ws-sec"},
                ) as con_audio,
                httpx.AsyncClient(base_url=base_url) as http_client,
            ):
                # Phone reports call ended over HTTP fallback POST /devices/{id}/events
                r_end = await http_client.post(
                    f"/devices/{dev_id}/events",
                    headers={"x-api-key": api_key},
                    json={
                        "id": str(uuid.uuid4()),
                        "type": "voice.call",
                        "data": {
                            "callId": "call-http-fallback-1",
                            "state": "ended",
                            "mode": "raw",
                        },
                    },
                )
                assert r_end.status_code == 200
                assert dev_id not in gw._active_calls

                # Both open `/audio/{callId}` sockets close cleanly!
                with pytest.raises(websockets.exceptions.ConnectionClosed) as cc1:
                    await asyncio.wait_for(dev_audio.recv(), timeout=2.0)
                assert cc1.value.rcvd is not None and cc1.value.rcvd.code == 1000
                with pytest.raises(websockets.exceptions.ConnectionClosed) as cc2:
                    await asyncio.wait_for(con_audio.recv(), timeout=2.0)
                assert cc2.value.rcvd is not None and cc2.value.rcvd.code == 1000

            # 2. Replaying duplicate `active_ev_id` over WebSocket MUST NOT resurrect `_active_calls`!
            await ctrl_ws.send(
                json.dumps(
                    {
                        "kind": "event",
                        "id": active_ev_id,
                        "type": "voice.call",
                        "data": {
                            "callId": "call-http-fallback-1",
                            "state": "active",
                            "mode": "raw",
                        },
                    }
                )
            )
            dup_ack = json.loads(await ctrl_ws.recv())
            assert dup_ack == {"kind": "event.ack", "id": active_ev_id}
            assert dev_id not in gw._active_calls

            # 3. Grant revocation while `voice.call` `active` is mid-await inside `_handle_control_frame`:
            #    `_on_grants_changed` immediately pops `_sockets` and marks `sess.closed = True`,
            #    and resuming `_handle_control_frame` MUST NOT populate `_active_calls`!
            hold_next_event = True
            await ctrl_ws.send(
                json.dumps(
                    {
                        "kind": "event",
                        "id": str(uuid.uuid4()),
                        "type": "voice.call",
                        "data": {
                            "callId": "call-revoked-mid-await",
                            "state": "active",
                            "mode": "raw",
                        },
                    }
                )
            )
            await asyncio.wait_for(event_hook_entered.wait(), timeout=2.0)
            sess_before = gw._sockets.get(dev_id)
            assert sess_before is not None and not sess_before.closed

            await gw.control.grant(dev_id, ["sms"])
            assert dev_id not in gw._sockets
            assert sess_before.closed is True

            release_event_hook.set()
            await asyncio.sleep(0.05)
            assert dev_id not in gw._active_calls
    finally:
        gw.stop()
        await _stop_uvicorn(srv, task, sock)


# ──────────────────────────────────────────────────────────────────────────
# 5. F-10, F-13, F-14: ControlPlane, ScreenClient, FcmClient, SimpClient
# ──────────────────────────────────────────────────────────────────────────


async def test_control_plane_idem_rollback_complete_expire_and_call_id_validation() -> None:
    stores = MemoryStores()
    now_box = [1_000_000]
    cp = ControlPlane(stores.devices, MemoryStateStore(), now=lambda: now_box[0])
    reg = await cp.register({"fcmToken": "t"}, ["sms", "voice"])
    dev_id = reg.device.id
    await cp.presence(dev_id, ["sms", "voice"], {})

    # 1. Rejected _device_tx (403 missing grant, 400 missing capability, 429 queue full) rolls back idempotency key!
    with pytest.raises(HttpError) as e403:
        await cp.submit(
            dev_id,
            {
                "type": "ui.global",
                "params": {"action": "home"},
                "idempotencyKey": "reusable-after-reject",
            },
        )
    assert e403.value.status == 403

    # Reusing the EXACT SAME idempotencyKey with DIFFERENT command/params succeeds instead of 409!
    cmd1 = await cp.submit(
        dev_id,
        {
            "type": "voice.preflight",
            "params": {},
            "idempotencyKey": "reusable-after-reject",
            "ttlMs": 5000,
        },
    )
    assert cmd1["status"] == "pending"

    # Also verify 400 capability rejection rolls back newly created idempotencyKey
    await cp.grant(dev_id, ["sms", "voice", "screen"])  # granted, but capabilities only has ["sms", "voice"]
    with pytest.raises(HttpError) as e400:
        await cp.submit(
            dev_id,
            {
                "type": "screen.stop",
                "params": {"sessionId": "session_12345678"},
                "idempotencyKey": "reusable-after-400",
            },
        )
    assert e400.value.status == 400
    cmd_after_400 = await cp.submit(
        dev_id,
        {
            "type": "voice.preflight",
            "params": {},
            "idempotencyKey": "reusable-after-400",
        },
    )
    assert cmd_after_400["status"] == "pending"

    # 2. `complete` calls `_expire_stale`: expired command stays "expired" instead of becoming "succeeded"!
    now_box[0] += 6000  # past cmd1's 5000ms TTL
    done_expired = await cp.complete(
        dev_id,
        {"commandId": cmd1["id"], "status": "succeeded", "result": {"ok": True}},
    )
    assert done_expired["status"] == "expired"
    assert (await cp.command(dev_id, cmd1["id"]))["status"] == "expired"

    # 3. `voice.call` event & `voice.hangup` validate callId is non-blank single-line string (1..128)
    for bad_call_id in ("", "   ", "\t", "call\nid", "call\rid", "call\x00id", "c" * 129):
        with pytest.raises(HttpError) as ev_err:
            await cp.event(
                dev_id,
                {
                    "id": str(uuid.uuid4()),
                    "type": "voice.call",
                    "data": {
                        "callId": bad_call_id,
                        "state": "ringing",
                        "mode": "raw",
                    },
                },
            )
        assert ev_err.value.status == 400

        with pytest.raises(HttpError) as cmd_err:
            await cp.submit(
                dev_id,
                {
                    "type": "voice.hangup",
                    "params": {"callId": bad_call_id},
                    "idempotencyKey": f"bad-cid-{uuid.uuid4()}",
                },
            )
        assert cmd_err.value.status == 400


async def test_screen_header_dims_utf8_truncation_1008_close_and_shielded_touch_up() -> None:
    # 1. parse_video_header enforces 0 < width <= 0xFFFF and 0 < height <= 0xFFFF
    for bad_w, bad_h in ((0, 1080), (1080, 0), (0x10000, 1080), (1080, 0x10000), (0xFFFFFFFF, 100)):
        raw_hdr = build_video_header(device_name="Phone", width=bad_w, height=bad_h)
        with pytest.raises(ValueError, match="Invalid scrcpy video dimensions"):
            parse_video_header(raw_hdr)

    max_ok = parse_video_header(
        build_video_header(device_name="MaxDim", width=0xFFFF, height=0xFFFF)
    )
    assert (max_ok.width, max_ok.height) == (65535, 65535)

    # 2. build_video_header truncates multi-byte UTF-8 cleanly on codepoint boundaries (<= 63 bytes)
    for tricky_name, expected_name in (
        ("📱" * 20, "📱" * 15),  # 15 * 4 = 60 bytes (16 * 4 = 64 > 63)
        ("A" + "€" * 25, "A" + "€" * 20),  # 1 + 20 * 3 = 61 bytes (1 + 21 * 3 = 64 > 63)
        ("ą" * 40, "ą" * 31),  # 31 * 2 = 62 bytes
    ):
        hdr = build_video_header(device_name=tricky_name)
        assert len(hdr) == 76
        assert hdr[63] == 0  # NUL terminator preserved
        meta = parse_video_header(hdr)
        assert meta.device_name == expected_name
        assert "\ufffd" not in meta.device_name
        assert len(meta.device_name.encode("utf-8")) <= 63

    # 3. ScreenClient closes with 1008 on non-binary frames, < 2-byte frames, or unknown tags
    class _PolicyWs:
        def __init__(self, frame: bytes | str) -> None:
            self._frame: bytes | str | None = frame
            self.closes: list[tuple[int, str]] = []
            self._done = asyncio.Event()

        async def send(self, message: bytes) -> None:
            return None

        async def recv(self) -> bytes | str:
            if self._frame is not None:
                f = self._frame
                self._frame = None
                return f
            await self._done.wait()
            from websockets.frames import Close

            raise websockets.exceptions.ConnectionClosedOK(Close(1000, ""), None)

        async def close(self, code: int = 1000, reason: str = "") -> None:
            self.closes.append((code, reason))
            self._done.set()

    for bad_frame in ("text-frame", b"", b"\x01", b"\x02", b"\x03payload", b"\xff\x00"):
        pws = _PolicyWs(bad_frame)
        errs: list[BaseException] = []
        sc = ScreenClient(pws, on_error=errs.append)
        info = await asyncio.wait_for(sc.closed, timeout=2.0)
        assert info.code == 1008
        assert pws.closes and pws.closes[0][0] == 1008
        assert len(errs) == 1

    # 4. Shielded emergency ACTION_UP in tap/swipe completes even if cancelled AGAIN during finally send()
    class _SlowUpWs:
        def __init__(self) -> None:
            self.sent: list[bytes] = []
            self.down_seen = asyncio.Event()
            self.up_started = asyncio.Event()
            self.allow_up_finish = asyncio.Event()
            self.up_finished = asyncio.Event()
            self._closed = asyncio.Event()

        async def send(self, message: bytes) -> None:
            action = struct.unpack_from(">BBQii", message, 1)[1]
            if action == int(AndroidMotionEventAction.DOWN):
                self.sent.append(bytes(message))
                self.down_seen.set()
                return
            if action == int(AndroidMotionEventAction.UP):
                self.up_started.set()
                await self.allow_up_finish.wait()
                self.sent.append(bytes(message))
                self.up_finished.set()
                return
            self.sent.append(bytes(message))

        async def recv(self) -> bytes:
            await self._closed.wait()
            from websockets.frames import Close

            raise websockets.exceptions.ConnectionClosedOK(Close(1000, ""), None)

        async def close(self, code: int = 1000, reason: str = "") -> None:
            self._closed.set()

    for gesture in ("tap", "swipe"):
        sws = _SlowUpWs()
        sc_g = ScreenClient(sws, control=True)
        try:
            g_task = asyncio.create_task(
                sc_g.tap(100, 200, 1080, 2400, duration_ms=5000)
                if gesture == "tap"
                else sc_g.swipe(100, 200, 500, 800, 1080, 2400, steps=5, duration_ms=5000)
            )
            await asyncio.wait_for(sws.down_seen.wait(), timeout=2.0)
            # First cancel triggers finally: -> emergency ACTION_UP enters send()
            g_task.cancel()
            await asyncio.wait_for(sws.up_started.wait(), timeout=2.0)
            # Second cancel while emergency ACTION_UP is mid-await inside asyncio.shield!
            g_task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await g_task
            # Unblock socket send: shielded inner task STILL completes ACTION_UP!
            sws.allow_up_finish.set()
            await asyncio.wait_for(sws.up_finished.wait(), timeout=2.0)
            last_action = struct.unpack_from(">BBQii", sws.sent[-1], 1)[1]
            assert last_action == int(AndroidMotionEventAction.UP)
            assert struct.unpack_from(">B", sws.sent[-1], 1)[0] == int(
                ScrcpyControlMessageType.INJECT_TOUCH
            )
        finally:
            sws.allow_up_finish.set()
            await sc_g.close()


async def test_fcm_semaphore_32_error_4kib_cap_and_client_hardening(
    tmp_path: Path,
) -> None:
    # 1. FcmClient.send_each bounds concurrency to <= 32 and caps error body read at 4 KiB
    priv = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    pem = priv.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    ).decode("utf-8")

    in_flight = 0
    max_in_flight = 0
    error_chunks_yielded = 0

    class _StreamingFcmTransport(httpx.AsyncBaseTransport):
        async def handle_async_request(
            self, request: httpx.Request
        ) -> httpx.Response:
            nonlocal in_flight, max_in_flight, error_chunks_yielded
            if request.url.host == "oauth2.googleapis.com":
                return httpx.Response(
                    200, json={"access_token": "tok", "expires_in": 3600}
                )
            in_flight += 1
            if in_flight > max_in_flight:
                max_in_flight = in_flight
            await asyncio.sleep(0.01)
            in_flight -= 1

            payload = json.loads(request.content.decode("utf-8"))
            if payload["message"]["token"] == "giant-err":
                class _ErrByteStream(httpx.AsyncByteStream):
                    async def __aiter__(self) -> AsyncIterator[bytes]:
                        nonlocal error_chunks_yielded
                        for _ in range(512):  # 512 KiB potential body
                            error_chunks_yielded += 1
                            yield b"E" * 1024

                    async def aclose(self) -> None:
                        return None

                return httpx.Response(502, stream=_ErrByteStream())
            return httpx.Response(200, json={"name": "projects/p/messages/1"})

    async with httpx.AsyncClient(transport=_StreamingFcmTransport()) as fcm_http:
        fcm = FcmClient(
            FcmConfig(
                project_id="p",
                client_email="sa@p.iam.gserviceaccount.com",
                private_key=pem,
                http_client=fcm_http,
            )
        )
        msgs = [wake_message(f"tok-{i}") for i in range(95)] + [
            wake_message("giant-err")
        ]
        res = await fcm.send_each(msgs)
        assert res.success_count == 95
        assert res.failure_count == 1
        assert 1 < max_in_flight <= 32
        assert error_chunks_yielded <= 5
        err_msg = res.responses[-1].error
        assert err_msg is not None and err_msg.message is not None
        assert len(err_msg.message) == 4096

    # 2. AsyncSimpClient.request passes timeout=self._timeout_s even with injected http_client(timeout=None)
    slow_release = asyncio.Event()

    async def _slow_asgi(scope: Any, receive: Any, send: Any) -> None:
        if scope.get("type") == "lifespan":
            while True:
                m = await receive()
                if m["type"] == "lifespan.startup":
                    await send({"type": "lifespan.startup.complete"})
                elif m["type"] == "lifespan.shutdown":
                    await send({"type": "lifespan.shutdown.complete"})
                    return
        await slow_release.wait()
        await send({"type": "http.response.start", "status": 200, "headers": []})
        await send({"type": "http.response.body", "body": b'{"data":{"ok":true}}'})

    slow_url, _sp, slow_srv, slow_task, slow_sock = await _start_uvicorn(_slow_asgi)
    try:
        async with httpx.AsyncClient(timeout=None) as injected_http:
            async with AsyncSimpClient(
                slow_url,
                server_secret="sec",
                timeout_ms=80,
                http_client=injected_http,
            ) as c:
                with pytest.raises(httpx.TimeoutException):
                    await c.get_health()
    finally:
        slow_release.set()
        await _stop_uvicorn(slow_srv, slow_task, slow_sock)

    # 3. SimpClient._run cancels future on BaseException
    class _SimulatedInterrupt(BaseException):
        pass

    cancel_called = False
    cancelled_on_loop = threading.Event()
    with SimpClient("http://example.test", server_secret="sec") as sync_client:
        entered = threading.Event()

        async def _blocking_coro() -> None:
            entered.set()
            try:
                await asyncio.sleep(30.0)
            except asyncio.CancelledError:
                cancelled_on_loop.set()
                raise

        import unittest.mock as mock

        real_rcts = asyncio.run_coroutine_threadsafe

        def _interrupting_rcts(coro: Any, loop: Any) -> Any:
            fut = real_rcts(coro, loop)
            assert entered.wait(timeout=2.0)

            class _ProxyFut:
                def result(self) -> Any:
                    raise _SimulatedInterrupt("ctrl-c")

                def cancel(self) -> bool:
                    nonlocal cancel_called
                    cancel_called = True
                    return fut.cancel()

            return _ProxyFut()

        with mock.patch("asyncio.run_coroutine_threadsafe", _interrupting_rcts):
            with pytest.raises(_SimulatedInterrupt):
                sync_client._run(_blocking_coro())

        assert cancel_called is True
        assert cancelled_on_loop.wait(timeout=2.0) is True

    # 4. AsyncSimpClient.files_pull surfaces real handset command failure when dl_task errors first!
    gw = create_gateway(
        GatewayConfig(
            stores=MemoryStores(),
            state=MemoryStateStore(),
            server_secret="pull-sec",
            fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
            stream_rendezvous_timeout_ms=120,
        )
    )
    base_url, _port, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register({"fcmToken": "t"}, list(ALL_SCOPES))
        dev_id = reg.device.id

        async def _fail_pull_on_phone() -> None:
            # Wait until command is queued, then fail it right around stream 408 timeout
            for _ in range(100):
                pend = await gw.control.pending(dev_id)
                if pend:
                    from simp import hash_api_key, verify_command_delivery

                    env = verify_command_delivery(pend[0], hash_api_key(reg.api_key))
                    await asyncio.sleep(0.08)
                    await gw.control.complete(
                        dev_id,
                        {
                            "commandId": env["id"],
                            "status": "failed",
                            "error": "ENOENT: /sdcard/missing.bin does not exist",
                        },
                    )
                    return
                await asyncio.sleep(0.01)

        phone_task = asyncio.create_task(_fail_pull_on_phone())
        out_target = tmp_path / "missing_pull.bin"
        async with AsyncSimpClient(base_url, server_secret="pull-sec") as admin:
            with pytest.raises(
                RuntimeError, match="ENOENT: /sdcard/missing.bin does not exist"
            ):
                await admin.files_pull(
                    dev_id, "/sdcard/missing.bin", out_target, wait_ms=5000
                )
        await phone_task
        assert not out_target.exists()
    finally:
        gw.stop()
        await _stop_uvicorn(srv, task, sock)


async def test_webhook_bounded_concurrency_no_head_of_line_stall_and_slow_body_200() -> None:
    import time
    from simp.abstractions import NewWebhookNotification, NewWebhookSubscription, ListNotificationsOptions
    from simp.domain import utc_now
    from simp.webhooks import create_webhook, deliver_due_webhooks_once

    stores = MemoryStores()
    release_hang = asyncio.Event()
    healthy_arrived = asyncio.Event()

    async def _start_raw_hook_server(mode: str) -> tuple[asyncio.Server, int]:
        async def _handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
            try:
                await reader.readuntil(b"\r\n\r\n")
                if mode == "hang":
                    await release_hang.wait()
                else:
                    writer.write(
                        b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                    )
                    await writer.drain()
                    healthy_arrived.set()
            except Exception:
                pass
            finally:
                try:
                    writer.close()
                except Exception:
                    pass

        srv = await asyncio.start_server(_handle, "127.0.0.1", 0)
        port = srv.sockets[0].getsockname()[1]
        return srv, port

    hang_srv, hang_port = await _start_raw_hook_server("hang")
    healthy_srv, healthy_port = await _start_raw_hook_server("healthy")
    try:
        sub_hang = await create_webhook(
            stores.webhooks,
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"http://127.0.0.1:{hang_port}/hang",
                signing_secret="hang-secret",
            ),
        )
        sub_healthy = await create_webhook(
            stores.webhooks,
            NewWebhookSubscription(
                events=["message.received"],
                delivery_url=f"http://127.0.0.1:{healthy_port}/healthy",
                signing_secret="healthy-secret",
            ),
        )

        due_time = utc_now()
        for idx in range(12):
            await stores.webhooks.create_notification(
                NewWebhookNotification(
                    webhook_subscription_id=sub_hang.id,
                    event="message.received",
                    payload={"seq": idx},
                    next_delivery_attempt_at=due_time,
                )
            )
        healthy_notif = await stores.webhooks.create_notification(
            NewWebhookNotification(
                webhook_subscription_id=sub_healthy.id,
                event="message.received",
                payload={"healthy": True},
                next_delivery_attempt_at=due_time,
            )
        )

        t0 = time.monotonic()
        deliver_task = asyncio.create_task(
            deliver_due_webhooks_once(stores.webhooks, timeout_seconds=0.5)
        )
        await asyncio.wait_for(healthy_arrived.wait(), timeout=0.4)
        assert (time.monotonic() - t0) < 0.4

        delivered_count = await asyncio.wait_for(deliver_task, timeout=4.0)
        assert delivered_count == 1
        page = await stores.webhooks.list_notifications(
            ListNotificationsOptions(webhook_subscription_id=sub_healthy.id)
        )
        assert len(page.data) == 1
        assert page.data[0].id == healthy_notif.id
        assert page.data[0].delivered_at is not None
    finally:
        release_hang.set()
        hang_srv.close()
        healthy_srv.close()
        await hang_srv.wait_closed()
        await healthy_srv.wait_closed()


# ──────────────────────────────────────────────────────────────────────────
# Interrupted-Send Reconciliation, Single-Tx `submit_batch` & `dispatchedSmsIds`
# ──────────────────────────────────────────────────────────────────────────


async def _run_orphan_pending_sms_reconcile_suite(
    stores: Stores, state: Any
) -> None:
    from simp import has_active_sms_dispatch
    from simp.abstractions import ListNotificationsOptions
    from simp.domain import utc_now

    observed_events: list[tuple[str, str, str | None]] = []

    def _on_sms_event(ev: str, row: Sms) -> None:
        observed_events.append((ev, row.id, row.error_code))

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="orphan-sec",
            fcm=FcmConfig(project_id="orphan-proj", transport=_ok_fcm_transport),
            on_event=_on_sms_event,
        )
    )
    now_box = [int(utc_now().timestamp() * 1000)]
    gw.control._now = lambda: now_box[0]

    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-orphan"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/orphan-reconcile",
                "signingSecret": "whsec_orphan_reconcile",
                "events": ["message.failed", "message.delivered"],
            }
        )

        # 1. Queue 20 legitimate command-backed SENT SMS rows (older than 2s grace window)
        cmd_backed_send = await gw.sender.send_bulk_sms(
            {
                "deviceId": dev_id,
                "messageTemplate": "cmd-backed",
                "messages": [
                    {
                        "message": f"legit-{i}",
                        "recipients": [f"+4851000{i:04d}"],
                    }
                    for i in range(20)
                ],
            }
        )
        cmd_backed_ids = set(cmd_backed_send.sms_ids)
        assert len(cmd_backed_ids) == 20

        # Also store an inbound RECEIVED SMS to ensure RECEIVED rows are never touched
        inbound = await gw.sender.receive_sms(
            {
                "deviceId": dev_id,
                "sender": "+48599999999",
                "message": "Inbound safe",
            }
        )

        # 2. Simulate an interrupted 250-row send (persisted in SmsStore, 0 commands in simp_state)
        create_batch_fn = getattr(stores.sms, "create_batch_with_messages")
        req_at = datetime.fromtimestamp(now_box[0] / 1000.0, tz=timezone.utc)
        orphan_batch, orphan_rows = await create_batch_fn(
            NewSmsBatch(
                device_id=dev_id,
                message="interrupted-250",
                recipient_count=250,
                recipient_preview="+48520000000 (+249 more)",
            ),
            [
                NewSms(
                    device_id=dev_id,
                    message=f"orphan-{i}",
                    type="SENT",
                    recipient=f"+4852000{i:04d}",
                    status="pending",
                    requested_at=req_at,
                )
                for i in range(250)
            ],
        )
        orphan_ids = [r.id for r in orphan_rows]
        assert len(orphan_ids) == 250

        # 3. Also create a mixed 10-row batch (5 delivered + 5 orphaned pending)
        mixed_batch, mixed_rows = await create_batch_fn(
            NewSmsBatch(
                device_id=dev_id,
                message="interrupted-mixed-10",
                recipient_count=10,
                recipient_preview="+48530000000 (+9 more)",
            ),
            [
                NewSms(
                    device_id=dev_id,
                    message=f"mix-{i}",
                    type="SENT",
                    recipient=f"+4853000{i:04d}",
                    status="pending",
                    requested_at=req_at,
                )
                for i in range(10)
            ],
        )
        for delivered_row in mixed_rows[:5]:
            await gw.sender.update_sms_status(
                {
                    "deviceId": dev_id,
                    "smsId": delivered_row.id,
                    "smsBatchId": mixed_batch.id,
                    "status": "delivered",
                    "deliveredAtInMillis": now_box[0],
                }
            )
        mixed_orphan_ids = [r.id for r in mixed_rows[5:]]

        # Within the 2s grace window (+500ms), orphans are NOT prematurely failed
        now_box[0] += 500
        assert has_active_sms_dispatch(dev_id) is False
        await gw._reconcile_expired_sms(dev_id)
        still_pending_sample = await stores.sms.get_by_id(orphan_ids[0])
        assert (
            still_pending_sample is not None
            and still_pending_sample.status == "pending"
        )

        # Advance past 2s grace window (+3000ms) -> single sweep reconciles all 255 orphans across pages!
        now_box[0] += 3_000
        reconciled = await gw.sender.get_sms_batch(dev_id, orphan_batch.id)
        assert reconciled.batch.status == "failed"
        assert reconciled.batch.failure_count == 250
        assert reconciled.batch.success_count == 0
        assert reconciled.batch.completed_at is not None
        assert len(reconciled.messages) == 250
        for m in reconciled.messages:
            assert m.status == "failed"
            assert m.error_code == "DISPATCH_INTERRUPTED"
            assert (
                m.error_message
                == "SMS dispatch was interrupted before command queueing completed"
            )
            assert m.failed_at is not None

        # Mixed batch rolled up to "completed" (5 success, 5 failure)
        mixed_after = await gw.sender.get_sms_batch(dev_id, mixed_batch.id)
        assert mixed_after.batch.status == "completed"
        assert mixed_after.batch.success_count == 5
        assert mixed_after.batch.failure_count == 5
        assert mixed_after.batch.completed_at is not None

        # All 20 command-backed rows MUST remain pending!
        cmd_batch_after = await gw.sender.get_sms_batch(
            dev_id, cmd_backed_send.sms_batch_id
        )
        assert cmd_batch_after.batch.status == "pending"
        assert cmd_batch_after.batch.failure_count == 0
        assert all(
            m.status == "pending" and m.error_code is None
            for m in cmd_batch_after.messages
        )

        # Inbound RECEIVED row untouched
        inbound_after = await stores.sms.get_by_id(inbound.id)
        assert inbound_after is not None and inbound_after.status == "received"

        # Exactly 255 message.failed webhooks queued (250 + 5), never duplicated on repeat sweeps
        await gw._reconcile_expired_sms(dev_id)
        failed_notifs: list[Any] = []
        p_num = 1
        while True:
            page = await stores.webhooks.list_notifications(
                ListNotificationsOptions(
                    webhook_subscription_id=wh_sub.id,
                    event="message.failed",
                    page=p_num,
                    limit=200,
                )
            )
            failed_notifs.extend(page.data)
            if p_num >= page.meta.total_pages or not page.data:
                break
            p_num += 1

        expected_failed_set = set(orphan_ids) | set(mixed_orphan_ids)
        assert len(failed_notifs) == 255
        assert {n.sms_id for n in failed_notifs} == expected_failed_set
        failed_events = [
            sid
            for ev, sid, code in observed_events
            if ev == "message.failed" and code == "DISPATCH_INTERRUPTED"
        ]
        assert len(failed_events) == 255
        assert set(failed_events) == expected_failed_set
    finally:
        gw.stop()


async def test_orphan_pending_sms_reconcile_memory_and_custom_store_fallback() -> None:
    await _run_orphan_pending_sms_reconcile_suite(
        MemoryStores(), MemoryStateStore()
    )

    # Also verify fallback path when custom SmsStore omits `list_stale_pending_sent`
    class _NoStaleHelperSmsStore:
        def __init__(self) -> None:
            self._inner = MemorySmsStore()

        def __getattr__(self, name: str) -> Any:
            if name == "list_stale_pending_sent":
                raise AttributeError(name)
            return getattr(self._inner, name)

    base = MemoryStores()
    fallback_stores = Stores(
        devices=base.devices,
        sms=_NoStaleHelperSmsStore(),  # type: ignore[arg-type]
        webhooks=base.webhooks,
    )
    await _run_orphan_pending_sms_reconcile_suite(
        fallback_stores, MemoryStateStore()
    )


async def test_orphan_pending_sms_reconcile_postgres_and_ws_hello_trigger() -> None:
    from simp.domain import utc_now

    dsn = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, state = await open_postgres_adapter(
        dsn, min_size=2, max_size=10
    )
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )
        await _run_orphan_pending_sms_reconcile_suite(stores, state)

        # Verify WebSocket `hello` triggers background orphan reconciliation hands-free
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )
        gw = create_gateway(
            GatewayConfig(
                stores=stores,
                state=state,
                server_secret="ws-hello-orphan-sec",
                fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
            )
        )
        base_url, _port, srv, task, sock = await _start_uvicorn(gw)
        ws_base = base_url.replace("http://", "ws://", 1)
        try:
            reg = await gw.control.register(
                {"fcmToken": "tok-ws-hello"}, list(ALL_SCOPES)
            )
            dev_id, api_key = reg.device.id, reg.api_key
            old_ts = datetime.fromtimestamp(
                utc_now().timestamp() - 10.0, tz=timezone.utc
            )
            ws_batch, ws_orphans = await stores.sms.create_batch_with_messages(  # type: ignore[attr-defined]
                NewSmsBatch(
                    device_id=dev_id,
                    message="ws-hello-orphan",
                    recipient_count=3,
                    recipient_preview="+48500999001 (+2 more)",
                ),
                [
                    NewSms(
                        device_id=dev_id,
                        message=f"ws-o-{i}",
                        type="SENT",
                        recipient=f"+4850099900{i}",
                        status="pending",
                        requested_at=old_ts,
                    )
                    for i in range(3)
                ],
            )
            # Backdate created_at in PG so COALESCE(requested_at, created_at) <= older_than is already true
            async with pool.connection() as conn:
                await conn.execute(
                    "UPDATE sms SET created_at = %s, requested_at = %s WHERE sms_batch_id = %s",
                    (old_ts, old_ts, ws_batch.id),
                )

            async with websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers={"x-api-key": api_key},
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
                ready = json.loads(
                    await asyncio.wait_for(ws.recv(), timeout=2.0)
                )
                assert ready["kind"] == "ready"

                # Poll PG directly (without calling any Gateway HTTP getter) to prove WS hello reconciled it
                reconciled_by_hello = False
                for _ in range(30):
                    async with pool.connection() as conn:
                        cur = await conn.execute(
                            "SELECT status, failure_count FROM sms_batches WHERE id = %s",
                            (ws_batch.id,),
                        )
                        b_row = await cur.fetchone()
                        if b_row is not None and b_row[0] == "failed" and b_row[1] == 3:
                            reconciled_by_hello = True
                            break
                    await asyncio.sleep(0.05)
                assert reconciled_by_hello is True
                for o in ws_orphans:
                    s_row = await stores.sms.get_by_id(o.id)
                    assert (
                        s_row is not None
                        and s_row.status == "failed"
                        and s_row.error_code == "DISPATCH_INTERRUPTED"
                    )
        finally:
            gw.stop()
            await _stop_uvicorn(srv, task, sock)
    finally:
        await pool.close()


async def _run_500_bulk_send_dispatched_ledger_suite(
    stores: Stores, state: Any
) -> None:
    from simp import hash_api_key, verify_command_delivery
    from simp.abstractions import ListNotificationsOptions
    from simp.domain import utc_now

    tx_calls = 0
    orig_transact = state.transact

    async def _counted_transact(key: str, mutate: Any) -> Any:
        nonlocal tx_calls
        tx_calls += 1
        return await orig_transact(key, mutate)

    state.transact = _counted_transact

    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="bulk500-sec",
            fcm=FcmConfig(project_id="bulk500-proj", transport=_ok_fcm_transport),
        )
    )
    now_box = [int(utc_now().timestamp() * 1000)]
    gw.control._now = lambda: now_box[0]

    queued_batches: list[int] = []
    tx_calls_at_queued: list[int] = []
    orig_on_queued = gw.control.on_queued

    async def _spy_on_queued(
        dev_id: str, deliveries: list[dict[str, Any]] | None = None
    ) -> None:
        queued_batches.append(len(deliveries) if deliveries is not None else -1)
        tx_calls_at_queued.append(tx_calls)
        res = orig_on_queued(dev_id, deliveries)  # type: ignore[arg-type]
        if asyncio.iscoroutine(res):
            await res

    gw.control.on_queued = _spy_on_queued

    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-bulk500"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        key_hash = hash_api_key(reg.api_key)

        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/bulk500",
                "signingSecret": "whsec_bulk500",
                "events": ["message.failed"],
            }
        )

        # 500-message bulk send commits in ONE single `simp_state` transaction and ONE `on_queued` call
        # (followed by post-commit `spill_dispatched_sms_ids` spillover pages)!
        tx_calls = 0
        queued_batches.clear()
        tx_calls_at_queued.clear()
        bulk_res = await gw.sender.send_bulk_sms(
            {
                "deviceId": dev_id,
                "messageTemplate": "bulk-500",
                "messages": [
                    {
                        "message": f"msg-{i}",
                        "recipients": [f"+4861000{i:04d}"],
                    }
                    for i in range(500)
                ],
            }
        )
        assert len(bulk_res.sms_ids) == 500
        assert bulk_res.fcm.success_count == 500
        assert tx_calls_at_queued == [1], (
            f"Expected 1 simp_state tx before on_queued for 500-message submit_batch, got {tx_calls_at_queued}"
        )
        assert queued_batches == [500]

        deliveries = await gw.control.pending(dev_id)
        assert len(deliveries) == 500
        envelopes = [verify_command_delivery(d, key_hash) for d in deliveries]

        # Complete commands #1..#300 (`status="succeeded"`) so #1..#200 are evicted out of the
        # completed-command ring buffer while ALL 500 Sms rows remain `status="pending"`!
        for env in envelopes[:300]:
            now_box[0] += 5
            await gw.control.complete(
                dev_id,
                {
                    "commandId": env["id"],
                    "status": "succeeded",
                    "result": {"dispatched": True},
                },
            )

        evicted_sms_ids = [env["params"]["smsId"] for env in envelopes[:200]]
        raw_snapshot = await state.read(
            f"device:{dev_id}",
            lambda raw: {
                "cmd_count": len(raw.get("commands", [])),
                "dispatched": list(raw.get("dispatchedSmsIds", [])),
            },
        )
        # 100 completed + 200 pending = 300 in `commands`; all 200 evicted SMS IDs are durably
        # tracked across L1 `dispatchedSmsIds` + L2 `sms_dispatched:<dev_id>:<page>`!
        assert raw_snapshot["cmd_count"] == 300
        assert await gw.control.filter_orphan_sms_ids(dev_id, evicted_sms_ids) == []

        # Ensure `dispatchedSmsIds` never leaks in public capabilities or command records
        caps = await gw.control.capabilities(dev_id)
        assert "dispatchedSmsIds" not in caps
        sample_cmd = await gw.control.command(dev_id, envelopes[299]["id"])
        assert "dispatchedSmsIds" not in sample_cmd

        # Advance logical clock by 120 seconds (well past 2s and 30s grace windows, before 24h TTL)
        now_box[0] += 120_000
        await gw._reconcile_expired_sms(dev_id)

        batch_view = await gw.sender.get_sms_batch(
            dev_id, bulk_res.sms_batch_id
        )
        assert batch_view.batch.status == "pending"
        assert batch_view.batch.failure_count == 0
        assert len(batch_view.messages) == 500
        falsely_failed = [
            m for m in batch_view.messages if m.status != "pending"
        ]
        assert falsely_failed == [], (
            f"Expected 0 falsely failed SMS rows, got {len(falsely_failed)}"
        )

        notifs = await stores.webhooks.list_notifications(
            ListNotificationsOptions(
                webhook_subscription_id=wh_sub.id, event="message.failed"
            )
        )
        assert notifs.meta.total == 0

        # Direct `submit_batch` mixed validation + idempotency replay + 409 mismatch check
        valid_sid = str(uuid.uuid4())
        valid_bid = str(uuid.uuid4())
        mixed_outcomes = await gw.control.submit_batch(
            dev_id,
            [
                {
                    "type": "sms.send",
                    "params": {
                        "smsId": valid_sid,
                        "smsBatchId": valid_bid,
                        "message": "batch-ok",
                        "recipients": ["+48700000001"],
                    },
                    "idempotencyKey": "mix-idem-1",
                },
                {
                    "type": "unknown.bad",
                    "params": {},
                    "idempotencyKey": "mix-bad-type",
                },
                {
                    "type": "sms.send",
                    "params": {
                        "smsId": valid_sid,
                        "smsBatchId": valid_bid,
                        "message": "batch-ok",
                        "recipients": ["+48700000001"],
                    },
                    "idempotencyKey": "mix-idem-1",
                },
                {
                    "type": "sms.send",
                    "params": {
                        "smsId": valid_sid,
                        "smsBatchId": valid_bid,
                        "message": "different-body",
                        "recipients": ["+48700000001"],
                    },
                    "idempotencyKey": "mix-idem-1",
                },
            ],
        )
        assert mixed_outcomes[0][0] is not None and mixed_outcomes[0][1] is None
        assert mixed_outcomes[1][0] is None and mixed_outcomes[1][1] is not None
        assert (
            mixed_outcomes[2][0] is not None
            and mixed_outcomes[2][0]["id"] == mixed_outcomes[0][0]["id"]
        )
        assert (
            mixed_outcomes[3][0] is None
            and mixed_outcomes[3][1] == "Idempotency key has different parameters"
        )

        # Verify >850 KB compaction NEVER trims unspilled `dispatchedSmsIds` in-tx and
        # instead spills all 1,500 seeded IDs to `sms_dispatched:<dev_id>:<page>` with 0 IDs lost!
        from simp.control import DISPATCHED_L1_SPILL_THRESHOLD

        dev_trim = (
            await gw.control.register(
                {"fcmToken": "tok-trim850"}, list(ALL_SCOPES)
            )
        ).device.id
        seed_uuids = [str(uuid.uuid4()) for _ in range(1500)]
        big_msg = "x" * 28_000
        await state.transact(
            f"device:{dev_trim}",
            lambda raw: raw.update({"dispatchedSmsIds": list(seed_uuids)}),
        )
        # Queue 24 x 28KB pending commands (~685KB) + 1500 UUIDs (~58KB) + health/events -> push past 850KB
        batch_28k = [
            {
                "type": "sms.send",
                "params": {
                    "smsId": str(uuid.uuid4()),
                    "smsBatchId": str(uuid.uuid4()),
                    "message": big_msg,
                    "recipients": [f"+4879000{i:04d}"],
                },
                "idempotencyKey": f"big850-{i}",
                "ttlMs": 86400000,
            }
            for i in range(24)
        ]
        trim_res = await gw.control.submit_batch(dev_trim, batch_28k)
        assert all(r is not None and err is None for r, err in trim_res)
        # Push state above 850 KB via events + health update
        for i in range(25):
            await gw.control.event(
                dev_trim,
                {
                    "id": str(uuid.uuid4()),
                    "type": "notifications.posted",
                    "data": {
                        "key": f"k-{i}",
                        "packageName": "com.big.notif",
                        "postTime": 1000 + i,
                        "text": "y" * 1800,
                    },
                },
            )
        await gw.control.presence(
            dev_trim, list(ALL_SCOPES), {"blob": "z" * 15_000}
        )
        assert (
            await gw.control.filter_orphan_sms_ids(dev_trim, seed_uuids) == []
        )
        # Now append 1500 more UUIDs with ~695 KB pending + ~15 KB health + ~120 KB command result > 850 KB
        seed_uuids_2 = [str(uuid.uuid4()) for _ in range(1500)]
        first_big_id = str(trim_res[0][0]["id"])  # type: ignore[index]
        await state.transact(
            f"device:{dev_trim}",
            lambda raw: raw.update(
                {
                    "dispatchedSmsIds": [
                        *(raw.get("dispatchedSmsIds") or []),
                        *seed_uuids_2,
                    ]
                }
            ),
        )
        await gw.control.complete(
            dev_trim,
            {
                "commandId": first_big_id,
                "status": "succeeded",
                "result": {"payload": "r" * 120_000},
            },
        )
        trimmed_dispatched = await state.read(
            f"device:{dev_trim}",
            lambda raw: list(raw.get("dispatchedSmsIds", [])),
        )
        assert len(trimmed_dispatched) < DISPATCHED_L1_SPILL_THRESHOLD
        assert (
            await gw.control.filter_orphan_sms_ids(dev_trim, seed_uuids) == []
        )
        assert (
            await gw.control.filter_orphan_sms_ids(dev_trim, seed_uuids_2) == []
        )
    finally:
        gw.stop()


async def test_500_bulk_send_evicted_commands_protected_memory_and_postgres() -> None:
    await _run_500_bulk_send_dispatched_ledger_suite(
        MemoryStores(), MemoryStateStore()
    )

    dsn = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, state = await open_postgres_adapter(
        dsn, min_size=2, max_size=10
    )
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )
        await _run_500_bulk_send_dispatched_ledger_suite(stores, state)
    finally:
        await pool.close()


async def test_transient_storage_failures_mid_send_leave_zero_stuck_pending_rows() -> None:
    from simp import has_active_sms_dispatch, is_sms_dispatch_in_flight
    from simp.abstractions import ListNotificationsOptions
    from simp.domain import utc_now

    # ── Case A: Live PostgreSQL multi-chunk atomic rollback in `create_batch_with_messages` ──
    dsn = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, pg_stores, pg_state = await open_postgres_adapter(
        dsn, min_size=2, max_size=10
    )
    try:
        async with pool.connection() as conn:
            await conn.execute(
                "TRUNCATE TABLE webhook_notifications, webhook_subscriptions, sms_media, sms, sms_batches, devices, simp_state CASCADE"
            )
        gw_pg = create_gateway(
            GatewayConfig(
                stores=pg_stores,
                state=pg_state,
                server_secret="pg-atomic-sec",
                fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
            )
        )
        try:
            reg_pg = await gw_pg.control.register(
                {"fcmToken": "tok-pg-atomic"}, ["sms"]
            )
            dev_pg = reg_pg.device.id

            # Fail on chunk 2 (recipient "+48710000260", after chunk 1's 250 rows already inserted in tx)
            async with pool.connection() as conn:
                await conn.execute(
                    """
                    CREATE OR REPLACE FUNCTION simp_test_fail_row_260()
                    RETURNS trigger AS $$
                    BEGIN
                        IF NEW.recipient = '+48710000260' THEN
                            RAISE EXCEPTION 'simulated transient DB failure on chunk 2';
                        END IF;
                        RETURN NEW;
                    END;
                    $$ LANGUAGE plpgsql;
                    DROP TRIGGER IF EXISTS trg_simp_test_fail_row_260 ON sms;
                    CREATE TRIGGER trg_simp_test_fail_row_260
                    BEFORE INSERT ON sms
                    FOR EACH ROW EXECUTE FUNCTION simp_test_fail_row_260();
                    """
                )
            try:
                with pytest.raises(
                    Exception,
                    match="simulated transient DB failure on chunk 2",
                ):
                    await gw_pg.sender.send_bulk_sms(
                        {
                            "deviceId": dev_pg,
                            "messageTemplate": "atomic-300",
                            "messages": [
                                {
                                    "message": f"m-{i}",
                                    "recipients": [f"+4871000{i:04d}"],
                                }
                                for i in range(300)
                            ],
                        }
                    )
            finally:
                async with pool.connection() as conn:
                    await conn.execute(
                        """
                        DROP TRIGGER IF EXISTS trg_simp_test_fail_row_260 ON sms;
                        DROP FUNCTION IF EXISTS simp_test_fail_row_260();
                        """
                    )

            assert has_active_sms_dispatch(dev_pg) is False
            async with pool.connection() as conn:
                c_sms = await (
                    await conn.execute("SELECT COUNT(*) FROM sms")
                ).fetchone()
                c_batches = await (
                    await conn.execute("SELECT COUNT(*) FROM sms_batches")
                ).fetchone()
                assert c_sms is not None and int(c_sms[0]) == 0
                assert c_batches is not None and int(c_batches[0]) == 0
        finally:
            gw_pg.stop()
    finally:
        await pool.close()

    # ── Case B: Custom SmsStore (no `create_batch_with_messages`) failing mid-`create` loop ──
    class _MidCreateFailCustomSmsStore:
        def __init__(self) -> None:
            self._inner = MemorySmsStore()
            self.create_calls = 0

        async def create_batch(self, input: NewSmsBatch) -> SmsBatch:
            return await self._inner.create_batch(input)

        async def get_batch_by_id(self, id: str) -> SmsBatch | None:
            return await self._inner.get_batch_by_id(id)

        async def update_batch(
            self, id: str, patch: SmsBatchUpdate
        ) -> SmsBatch | None:
            return await self._inner.update_batch(id, patch)

        async def create(self, input: NewSms) -> Sms:
            self.create_calls += 1
            if self.create_calls == 5:
                raise RuntimeError("Transient custom store failure on row 5")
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

    custom_sms = _MidCreateFailCustomSmsStore()
    mem_base = MemoryStores()
    custom_stores = Stores(
        devices=mem_base.devices,
        sms=custom_sms,
        webhooks=mem_base.webhooks,
    )
    gw_custom = create_gateway(
        GatewayConfig(
            stores=custom_stores,
            state=MemoryStateStore(),
            server_secret="custom-mid-sec",
            fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
        )
    )
    try:
        reg_c = await gw_custom.control.register(
            {"fcmToken": "tok-custom-mid"}, ["sms"]
        )
        dev_c = reg_c.device.id
        wh_c = await gw_custom.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/custom-mid",
                "signingSecret": "whsec_custom_mid",
                "events": ["message.failed"],
            }
        )

        with pytest.raises(
            RuntimeError, match="Transient custom store failure on row 5"
        ):
            await gw_custom.sender.send_bulk_sms(
                {
                    "deviceId": dev_c,
                    "messageTemplate": "custom-10",
                    "messages": [
                        {
                            "message": f"cm-{i}",
                            "recipients": [f"+4872000{i:04d}"],
                        }
                        for i in range(10)
                    ],
                }
            )

        assert has_active_sms_dispatch(dev_c) is False
        stored_msgs = await custom_sms.list_by_device(
            dev_c, ListSmsOptions(type="sent", page=1, limit=50)
        )
        assert len(stored_msgs.data) == 4
        for m in stored_msgs.data:
            assert is_sms_dispatch_in_flight(m.id) is False
            assert m.status == "failed"
            assert m.error_code == "DISPATCH_INTERRUPTED"
        batches = list(custom_sms._inner._batches.values())
        assert len(batches) == 1
        assert batches[0].status == "failed"
        assert "Transient custom store failure on row 5" in (
            batches[0].error or ""
        )
        notifs_c = await custom_stores.webhooks.list_notifications(
            ListNotificationsOptions(
                webhook_subscription_id=wh_c.id, event="message.failed"
            )
        )
        assert notifs_c.meta.total == 4
    finally:
        gw_custom.stop()

    # ── Case C: Transient simp_state failure + transient compensation error on 1 row -> 0 stuck rows ──
    flaky_stores = MemoryStores()
    flaky_state = MemoryStateStore()
    gw_flaky = create_gateway(
        GatewayConfig(
            stores=flaky_stores,
            state=flaky_state,
            server_secret="flaky-sec",
            fcm=FcmConfig(project_id="p", transport=_ok_fcm_transport),
        )
    )
    now_flaky = [int(utc_now().timestamp() * 1000)]
    gw_flaky.control._now = lambda: now_flaky[0]
    try:
        reg_f = await gw_flaky.control.register(
            {"fcmToken": "tok-flaky"}, ["sms"]
        )
        dev_f = reg_f.device.id
        wh_f = await gw_flaky.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/flaky",
                "signingSecret": "whsec_flaky",
                "events": ["message.failed"],
            }
        )

        # Inject transient failure across both submit_batch attempts (while allowing
        # read-only `_inspect_and_abort` lock checks to prove 0 commands committed)
        # AND on the 2nd transition_status call during compensation
        fail_state_attempts = 0
        real_state_tx = flaky_state.transact

        async def _flaky_state_tx(key: str, mutate: Any) -> Any:
            nonlocal fail_state_attempts
            if (
                getattr(mutate, "__name__", "") != "_inspect_and_abort"
                and fail_state_attempts < 2
            ):
                fail_state_attempts += 1
                raise RuntimeError("Transient simp_state DB disconnect")
            return await real_state_tx(key, mutate)

        flaky_state.transact = _flaky_state_tx  # type: ignore[method-assign]

        transition_attempt = 0
        real_transition = getattr(flaky_stores.sms, "transition_status")

        async def _flaky_transition(**kwargs: Any) -> Any:
            nonlocal transition_attempt
            transition_attempt += 1
            if transition_attempt == 2:
                raise RuntimeError("Transient sms.transition_status blip on item 2")
            return await real_transition(**kwargs)

        setattr(flaky_stores.sms, "transition_status", _flaky_transition)

        with pytest.raises(
            RuntimeError, match="Transient simp_state DB disconnect"
        ):
            await gw_flaky.sender.send_bulk_sms(
                {
                    "deviceId": dev_f,
                    "messageTemplate": "flaky-6",
                    "messages": [
                        {
                            "message": f"fm-{i}",
                            "recipients": [f"+4873000{i:04d}"],
                        }
                        for i in range(6)
                    ],
                }
            )

        assert has_active_sms_dispatch(dev_f) is False
        # Even though item #2 failed compensation, items #1, #3, #4, #5, #6 were STILL compensated immediately
        # with `DISPATCH_INTERRUPTED`, and the underlying storage error (500) was raised!
        mid_page = await flaky_stores.sms.list_by_device(
            dev_f, ListSmsOptions(type="sent", page=1, limit=20)
        )
        assert len(mid_page.data) == 6
        assert sum(1 for m in mid_page.data if m.status == "failed") == 5
        assert (
            sum(
                1
                for m in mid_page.data
                if m.status == "failed"
                and m.error_code == "DISPATCH_INTERRUPTED"
            )
            == 5
        )
        assert sum(1 for m in mid_page.data if m.status == "pending") == 1

        # Restore healthy transition_status and advance past 2s grace window -> survivor reconciled!
        setattr(flaky_stores.sms, "transition_status", real_transition)
        now_flaky[0] += 3_000
        await gw_flaky._reconcile_expired_sms(dev_f)

        after_page = await flaky_stores.sms.list_by_device(
            dev_f, ListSmsOptions(type="sent", page=1, limit=20)
        )
        assert all(m.status == "failed" for m in after_page.data)
        interrupted_all = [
            m for m in after_page.data if m.error_code == "DISPATCH_INTERRUPTED"
        ]
        assert len(interrupted_all) == 6

        batch_id_f = after_page.data[0].sms_batch_id
        assert batch_id_f is not None
        batch_f = await flaky_stores.sms.get_batch_by_id(batch_id_f)
        assert batch_f is not None
        assert batch_f.status == "failed"
        assert batch_f.failure_count == 6
        assert batch_f.completed_at is not None

        notifs_f = await flaky_stores.webhooks.list_notifications(
            ListNotificationsOptions(
                webhook_subscription_id=wh_f.id, event="message.failed"
            )
        )
        assert notifs_f.meta.total == 6

        # ── Case D: In-flight dispatch guard protects active slow transport send from premature sweep ──
        in_send_entered = asyncio.Event()
        release_send = asyncio.Event()
        real_submit_batch = gw_flaky.control.submit_batch

        async def _paused_submit_batch(
            device_id: str, inputs: Any
        ) -> Any:
            in_send_entered.set()
            await release_send.wait()
            return await real_submit_batch(device_id, inputs)

        gw_flaky.control.submit_batch = _paused_submit_batch  # type: ignore[method-assign]

        send_task = asyncio.create_task(
            gw_flaky.sender.send_sms(
                {
                    "deviceId": dev_f,
                    "recipients": ["+48740000001"],
                    "message": "Protected while in-flight",
                }
            )
        )
        await asyncio.wait_for(in_send_entered.wait(), timeout=2.0)
        assert has_active_sms_dispatch(dev_f) is True

        # Advance logical clock +5s (past 2s idle grace, inside 30s active grace + in_flight set)
        now_flaky[0] += 5_000
        await gw_flaky._reconcile_expired_sms(dev_f)

        release_send.set()
        live_res = await asyncio.wait_for(send_task, timeout=2.0)
        assert has_active_sms_dispatch(dev_f) is False
        live_row = await flaky_stores.sms.get_by_id(live_res.sms_ids[0])
        assert live_row is not None and live_row.status == "pending"
    finally:
        gw_flaky.stop()
