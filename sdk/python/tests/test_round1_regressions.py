from __future__ import annotations

import asyncio
import base64
import binascii
from collections.abc import AsyncIterator
import gc
import hashlib
import hmac
import json
import os
from pathlib import Path
import socket
import time
from typing import Any
import uuid

import httpx
import pytest
import uvicorn
import websockets

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    ControlPlane,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    HttpError,
    MemoryStateStore,
    MemoryStores,
    NewMedia,
    SimpClientError,
    UNSET,
    compact_json_dumps,
    create_gateway,
    hash_api_key,
    verify_command_delivery,
)
import simp.client as client_mod


def _make_test_gateway(
    *,
    server_secret: str = "r1-secret",
    stream_rendezvous_timeout_ms: int = 1000,
) -> Gateway:
    stores = MemoryStores()
    state = MemoryStateStore()

    async def _fcm(
        msgs: list[dict[str, Any]], _dev_id: str | None = None
    ) -> FcmSendResponse:
        return FcmSendResponse(
            success_count=len(msgs),
            failure_count=0,
            responses=[
                FcmSingleResponse(success=True, message_id="ok") for _ in msgs
            ],
        )

    return create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=server_secret,
            fcm=FcmConfig(project_id="r1-test", transport=_fcm),
            stream_rendezvous_timeout_ms=stream_rendezvous_timeout_ms,
        )
    )


def _stream_scope(
    method: str,
    device_id: str,
    stream_id: str,
    auth_header: tuple[bytes, bytes],
    extra_headers: list[tuple[bytes, bytes]] | None = None,
) -> dict[str, Any]:
    headers: list[tuple[bytes, bytes]] = [auth_header]
    if extra_headers:
        headers.extend(extra_headers)
    return {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": method,
        "path": f"/devices/{device_id}/streams/{stream_id}",
        "query_string": b"",
        "headers": headers,
    }


def _decode_asgi_json(messages: list[dict[str, Any]]) -> tuple[int, Any]:
    status = int(messages[0]["status"])
    body = b"".join(
        m.get("body", b"")
        for m in messages
        if m.get("type") == "http.response.body"
    )
    return status, json.loads(body.decode("utf-8"))


# ── Item 1: Stream reader send() failure on EOF & header flush ──────────────


async def test_stream_reader_send_eof_oserror_satisfies_fixed_length_put_and_cleans_streams() -> None:
    gw = _make_test_gateway()
    try:
        reg = await gw.control.register({"fcmToken": "t1"}, ["data"])
        dev_id = reg.device.id
        api_key = reg.api_key
        stream_id = "stream_eof_oserror_fixed_01"

        # GET reader fails specifically on final send(more_body=False) after receiving all 5 bytes
        get_disconnect_gate = asyncio.Event()
        get_chunks: list[bytes] = []

        async def _get_receive() -> dict[str, Any]:
            await get_disconnect_gate.wait()
            return {"type": "http.disconnect"}

        async def _get_send(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body":
                chunk = msg.get("body", b"")
                if chunk:
                    get_chunks.append(chunk)
                if not msg.get("more_body", True):
                    raise OSError("Broken pipe on final empty EOF frame")

        put_sent: list[dict[str, Any]] = []
        put_delivered = False

        async def _put_receive() -> dict[str, Any]:
            nonlocal put_delivered
            if not put_delivered:
                put_delivered = True
                return {
                    "type": "http.request",
                    "body": b"hello",
                    "more_body": False,
                }
            await asyncio.sleep(10)
            return {"type": "http.disconnect"}

        async def _put_send(msg: dict[str, Any]) -> None:
            put_sent.append(msg)

        get_scope = _stream_scope(
            "GET", dev_id, stream_id, (b"x-server-secret", b"r1-secret")
        )
        put_scope = _stream_scope(
            "PUT",
            dev_id,
            stream_id,
            (b"x-api-key", api_key.encode("ascii")),
            [
                (b"content-type", b"application/octet-stream"),
                (b"content-length", b"5"),
            ],
        )

        await asyncio.wait_for(
            asyncio.gather(
                gw(get_scope, _get_receive, _get_send),
                gw(put_scope, _put_receive, _put_send),
            ),
            timeout=2.0,
        )
        assert b"".join(get_chunks) == b"hello"
        status, payload = _decode_asgi_json(put_sent)
        assert status == 200
        assert payload == {"data": {"streamId": stream_id, "bytes": 5}}
        assert gw._streams == {}
    finally:
        gw.stop()


async def test_stream_reader_send_failures_on_chunked_eof_and_header_flush_clean_up() -> None:
    gw = _make_test_gateway()
    try:
        reg = await gw.control.register({"fcmToken": "t1b"}, ["data"])
        dev_id = reg.device.id
        api_key = reg.api_key

        # Case A: Chunked stream (no Content-Length) where final send(more_body=False) raises OSError -> 502
        sid_chunked = "stream_eof_oserror_chunk_01"
        never = asyncio.Event()

        async def _get_recv() -> dict[str, Any]:
            await never.wait()
            return {"type": "http.disconnect"}

        async def _get_send_eof_fail(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and not msg.get(
                "more_body", True
            ):
                raise OSError("Chunked client lost before 0-chunk")

        put_sent_a: list[dict[str, Any]] = []
        sent_a = False

        async def _put_recv_a() -> dict[str, Any]:
            nonlocal sent_a
            if not sent_a:
                sent_a = True
                return {
                    "type": "http.request",
                    "body": b"hello",
                    "more_body": False,
                }
            await never.wait()
            return {"type": "http.disconnect"}

        async def _put_send_a(msg: dict[str, Any]) -> None:
            put_sent_a.append(msg)

        await asyncio.wait_for(
            asyncio.gather(
                gw(
                    _stream_scope(
                        "GET",
                        dev_id,
                        sid_chunked,
                        (b"x-server-secret", b"r1-secret"),
                    ),
                    _get_recv,
                    _get_send_eof_fail,
                ),
                gw(
                    _stream_scope(
                        "PUT",
                        dev_id,
                        sid_chunked,
                        (b"x-api-key", api_key.encode("ascii")),
                        [(b"content-type", b"application/octet-stream")],
                    ),
                    _put_recv_a,
                    _put_send_a,
                ),
            ),
            timeout=2.0,
        )
        status_a, body_a = _decode_asgi_json(put_sent_a)
        assert status_a == 502
        assert "reader disconnected" in body_a["error"]
        assert gw._streams == {}

        # Case B: Initial header flush send() raises OSError -> PUT returns 502 and slot is cleaned up
        sid_hdr = "stream_hdr_oserror_clean_02"

        async def _get_send_hdr_fail(_msg: dict[str, Any]) -> None:
            raise OSError("Broken pipe during response start")

        put_sent_b: list[dict[str, Any]] = []
        sent_b = False

        async def _put_recv_b() -> dict[str, Any]:
            nonlocal sent_b
            if not sent_b:
                sent_b = True
                return {
                    "type": "http.request",
                    "body": b"hello",
                    "more_body": False,
                }
            await never.wait()
            return {"type": "http.disconnect"}

        async def _put_send_b(msg: dict[str, Any]) -> None:
            put_sent_b.append(msg)

        await asyncio.wait_for(
            asyncio.gather(
                gw(
                    _stream_scope(
                        "GET",
                        dev_id,
                        sid_hdr,
                        (b"x-server-secret", b"r1-secret"),
                    ),
                    _get_recv,
                    _get_send_hdr_fail,
                ),
                gw(
                    _stream_scope(
                        "PUT",
                        dev_id,
                        sid_hdr,
                        (b"x-api-key", api_key.encode("ascii")),
                        [
                            (b"content-type", b"application/octet-stream"),
                            (b"content-length", b"5"),
                        ],
                    ),
                    _put_recv_b,
                    _put_send_b,
                ),
            ),
            timeout=2.0,
        )
        status_b, body_b = _decode_asgi_json(put_sent_b)
        assert status_b == 502
        assert "reader disconnected" in body_b["error"]
        assert gw._streams == {}
    finally:
        gw.stop()


# ── Item 2: Bounded post-byte-N EOF drain, q_task.done() & extra-bytes 400 ──


async def test_stream_post_byte_n_drain_timeout_502_and_extra_bytes_400() -> None:
    gw = _make_test_gateway(stream_rendezvous_timeout_ms=300)
    try:
        reg = await gw.control.register({"fcmToken": "t2"}, ["data"])
        dev_id = reg.device.id
        api_key = reg.api_key

        # Case 1: GET disconnects right after receiving all 4 declared bytes, PUT stalls -> 502 in ~300ms
        sid_stall = "stream_post_n_stall_timeout1"
        got_all_4 = asyncio.Event()

        async def _get_recv_1() -> dict[str, Any]:
            await got_all_4.wait()
            return {"type": "http.disconnect"}

        async def _get_send_1(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and msg.get("body") == b"abcd":
                got_all_4.set()

        put_sent_1: list[dict[str, Any]] = []
        chunk_sent_1 = False
        stall_forever = asyncio.Event()

        async def _put_recv_1() -> dict[str, Any]:
            nonlocal chunk_sent_1
            if not chunk_sent_1:
                chunk_sent_1 = True
                return {
                    "type": "http.request",
                    "body": b"abcd",
                    "more_body": True,
                }
            await stall_forever.wait()
            return {"type": "http.disconnect"}

        async def _put_send_1(msg: dict[str, Any]) -> None:
            put_sent_1.append(msg)

        t0 = time.monotonic()
        await asyncio.wait_for(
            asyncio.gather(
                gw(
                    _stream_scope(
                        "GET",
                        dev_id,
                        sid_stall,
                        (b"x-server-secret", b"r1-secret"),
                    ),
                    _get_recv_1,
                    _get_send_1,
                ),
                gw(
                    _stream_scope(
                        "PUT",
                        dev_id,
                        sid_stall,
                        (b"x-api-key", api_key.encode("ascii")),
                        [
                            (b"content-type", b"application/octet-stream"),
                            (b"content-length", b"4"),
                        ],
                    ),
                    _put_recv_1,
                    _put_send_1,
                ),
            ),
            timeout=2.0,
        )
        elapsed = time.monotonic() - t0
        assert elapsed < 1.2
        st1, body1 = _decode_asgi_json(put_sent_1)
        assert st1 == 502
        assert "writer disconnected" in body1["error"]
        assert gw._streams == {}

        # Case 2: GET disconnects at byte 4, then PUT sends extra 5th byte -> 400 Content-Length exceeded
        sid_extra = "stream_post_n_extra_byte_400"
        got_4_extra = asyncio.Event()
        get_closed_extra = asyncio.Event()

        async def _get_recv_2() -> dict[str, Any]:
            await got_4_extra.wait()
            get_closed_extra.set()
            return {"type": "http.disconnect"}

        async def _get_send_2(msg: dict[str, Any]) -> None:
            if msg.get("type") == "http.response.body" and msg.get("body") == b"abcd":
                got_4_extra.set()

        put_sent_2: list[dict[str, Any]] = []
        step_2 = 0

        async def _put_recv_2() -> dict[str, Any]:
            nonlocal step_2
            step_2 += 1
            if step_2 == 1:
                return {
                    "type": "http.request",
                    "body": b"abcd",
                    "more_body": True,
                }
            await get_closed_extra.wait()
            await asyncio.sleep(0.02)
            return {
                "type": "http.request",
                "body": b"X",
                "more_body": False,
            }

        async def _put_send_2(msg: dict[str, Any]) -> None:
            put_sent_2.append(msg)

        await asyncio.wait_for(
            asyncio.gather(
                gw(
                    _stream_scope(
                        "GET",
                        dev_id,
                        sid_extra,
                        (b"x-server-secret", b"r1-secret"),
                    ),
                    _get_recv_2,
                    _get_send_2,
                ),
                gw(
                    _stream_scope(
                        "PUT",
                        dev_id,
                        sid_extra,
                        (b"x-api-key", api_key.encode("ascii")),
                        [
                            (b"content-type", b"application/octet-stream"),
                            (b"content-length", b"4"),
                        ],
                    ),
                    _put_recv_2,
                    _put_send_2,
                ),
            ),
            timeout=2.0,
        )
        st2, body2 = _decode_asgi_json(put_sent_2)
        assert st2 == 400
        assert "exceeded declared Content-Length" in body2["error"]
        assert gw._streams == {}
    finally:
        gw.stop()


# ── Item 3: Reject non-standard JSON NaN / Infinity / -Infinity ─────────────


@pytest.fixture
async def live_r1_server() -> AsyncIterator[tuple[str, Gateway]]:
    gw = _make_test_gateway(stream_rendezvous_timeout_ms=1000)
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
        )
    )
    srv.install_signal_handlers = lambda: None  # type: ignore[method-assign]
    task = asyncio.create_task(srv.serve(sockets=[sock]))
    while not srv.started:
        await asyncio.sleep(0.01)
    try:
        yield f"http://127.0.0.1:{port}", gw
    finally:
        gw.stop()
        srv.should_exit = True
        try:
            await asyncio.wait_for(task, timeout=3.0)
        except Exception:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        sock.close()


async def test_nonstandard_json_nan_infinity_rejected_over_http_ws_and_python_api(
    live_r1_server: tuple[str, Gateway],
) -> None:
    base_url, gw = live_r1_server
    ws_base = base_url.replace("http://", "ws://", 1)

    reg = await gw.control.register({"fcmToken": "nan-fcm"}, list(ALL_SCOPES))
    dev_id = reg.device.id
    api_key = reg.api_key

    cmd = await gw.control.submit(
        dev_id,
        {"type": "ui.tree", "params": {}, "idempotencyKey": "nan-cmd-1"},
    )

    # HTTP POST /devices/{id}/results with NaN / Infinity / -Infinity -> 400 Bad Request
    async with httpx.AsyncClient() as http:
        for bad_const in ("NaN", "Infinity", "-Infinity"):
            raw = f'{{"commandId":"{cmd["id"]}","status":"succeeded","result":{{"x":{bad_const}}}}}'
            res = await http.post(
                f"{base_url}/devices/{dev_id}/results",
                content=raw.encode("utf-8"),
                headers={
                    "x-api-key": api_key,
                    "content-type": "application/json",
                },
            )
            assert res.status_code == 400
            assert res.json()["success"] is False

    # Direct Python API with float("nan") / float("inf") -> 400 Bad Request
    for bad_float in (float("nan"), float("inf"), float("-inf")):
        with pytest.raises(HttpError) as py_err:
            await gw.control.complete(
                dev_id,
                {
                    "commandId": cmd["id"],
                    "status": "succeeded",
                    "result": {"x": bad_float},
                },
            )
        assert py_err.value.status == 400
        with pytest.raises(ValueError):
            compact_json_dumps({"x": bad_float})

    # WebSocket control frame containing NaN -> closed with 1008
    async with websockets.connect(
        f"{ws_base}/devices/{dev_id}/socket",
        additional_headers={"x-api-key": api_key},
    ) as ws:
        await ws.send('{"kind":"heartbeat","health":{"score":NaN}}')
        with pytest.raises(websockets.exceptions.ConnectionClosed) as cc:
            await ws.recv()
        assert cc.value.rcvd is not None
        assert cc.value.rcvd.code == 1008


# ── Item 4: Waiting PUT detects http.disconnect & preserves pre-read body ───


async def test_waiting_put_detects_disconnect_immediately_and_preserves_preread_chunks() -> None:
    gw = _make_test_gateway(stream_rendezvous_timeout_ms=10_000)
    try:
        reg = await gw.control.register({"fcmToken": "t4"}, ["data"])
        dev_id = reg.device.id
        api_key = reg.api_key

        # Part A: Waiting PUT disconnects after 30ms (with 10s rendezvous timer) -> immediate 408 & empty _streams
        sid_abort = "stream_put_early_disconnect1"
        put_abort_sent: list[dict[str, Any]] = []
        step_a = 0

        async def _put_abort_recv() -> dict[str, Any]:
            nonlocal step_a
            step_a += 1
            if step_a == 1:
                return {
                    "type": "http.request",
                    "body": b"early",
                    "more_body": True,
                }
            await asyncio.sleep(0.03)
            return {"type": "http.disconnect"}

        async def _put_abort_send(msg: dict[str, Any]) -> None:
            put_abort_sent.append(msg)

        t0 = time.monotonic()
        await asyncio.wait_for(
            gw(
                _stream_scope(
                    "PUT",
                    dev_id,
                    sid_abort,
                    (b"x-api-key", api_key.encode("ascii")),
                    [(b"content-type", b"application/octet-stream")],
                ),
                _put_abort_recv,
                _put_abort_send,
            ),
            timeout=1.5,
        )
        assert time.monotonic() - t0 < 0.6
        st_abort, _ = _decode_asgi_json(put_abort_sent)
        assert st_abort == 408
        assert gw._streams == {}

        # Part B: Waiting PUT yields pre-read body chunk BEFORE GET attaches -> zero bytes lost!
        sid_preread = "stream_put_preread_intact_02"
        first_chunk_read = asyncio.Event()
        put_ok_sent: list[dict[str, Any]] = []
        step_b = 0
        hold = asyncio.Event()

        async def _put_preread_recv() -> dict[str, Any]:
            nonlocal step_b
            step_b += 1
            if step_b == 1:
                first_chunk_read.set()
                return {
                    "type": "http.request",
                    "body": b"early-",
                    "more_body": True,
                }
            if step_b == 2:
                await asyncio.sleep(0.08)
                return {
                    "type": "http.request",
                    "body": b"late!",
                    "more_body": False,
                }
            await hold.wait()
            return {"type": "http.disconnect"}

        async def _put_preread_send(msg: dict[str, Any]) -> None:
            put_ok_sent.append(msg)

        received_by_get: list[bytes] = []

        async def _delayed_get() -> None:
            await first_chunk_read.wait()
            await asyncio.sleep(0.03)

            async def _get_recv() -> dict[str, Any]:
                await hold.wait()
                return {"type": "http.disconnect"}

            async def _get_send(msg: dict[str, Any]) -> None:
                if msg.get("type") == "http.response.body":
                    b = msg.get("body", b"")
                    if b:
                        received_by_get.append(b)

            await gw(
                _stream_scope(
                    "GET",
                    dev_id,
                    sid_preread,
                    (b"x-server-secret", b"r1-secret"),
                ),
                _get_recv,
                _get_send,
            )

        await asyncio.wait_for(
            asyncio.gather(
                gw(
                    _stream_scope(
                        "PUT",
                        dev_id,
                        sid_preread,
                        (b"x-api-key", api_key.encode("ascii")),
                        [
                            (b"content-type", b"application/octet-stream"),
                            (b"content-length", b"11"),
                        ],
                    ),
                    _put_preread_recv,
                    _put_preread_send,
                ),
                _delayed_get(),
            ),
            timeout=2.0,
        )
        assert b"".join(received_by_get) == b"early-late!"
        st_ok, payload_ok = _decode_asgi_json(put_ok_sent)
        assert st_ok == 200
        assert payload_ok == {"data": {"streamId": sid_preread, "bytes": 11}}
        assert gw._streams == {}
    finally:
        gw.stop()


# ── Item 5: Zero unretrieved Future exceptions on writer abort ──────────────


async def test_writer_abort_leaves_zero_unretrieved_future_exceptions() -> None:
    loop = asyncio.get_running_loop()
    loop_errors: list[dict[str, Any]] = []
    prev_handler = loop.get_exception_handler()
    loop.set_exception_handler(lambda _loop, ctx: loop_errors.append(ctx))

    gw = _make_test_gateway()
    try:
        reg = await gw.control.register({"fcmToken": "t5"}, ["data"])
        dev_id = reg.device.id
        api_key = reg.api_key
        sid = "stream_no_unretrieved_fut_01"
        hold = asyncio.Event()

        async def _get_recv() -> dict[str, Any]:
            await hold.wait()
            return {"type": "http.disconnect"}

        async def _get_send(_msg: dict[str, Any]) -> None:
            return None

        put_sent: list[dict[str, Any]] = []
        sent_partial = False

        async def _put_recv() -> dict[str, Any]:
            nonlocal sent_partial
            if not sent_partial:
                sent_partial = True
                # Declare 10 bytes but send only 3 with more_body=False -> writer aborts without awaiting get_done
                return {
                    "type": "http.request",
                    "body": b"abc",
                    "more_body": False,
                }
            return {"type": "http.disconnect"}

        async def _put_send(msg: dict[str, Any]) -> None:
            put_sent.append(msg)

        results = await asyncio.gather(
            gw(
                _stream_scope(
                    "GET", dev_id, sid, (b"x-server-secret", b"r1-secret")
                ),
                _get_recv,
                _get_send,
            ),
            gw(
                _stream_scope(
                    "PUT",
                    dev_id,
                    sid,
                    (b"x-api-key", api_key.encode("ascii")),
                    [
                        (b"content-type", b"application/octet-stream"),
                        (b"content-length", b"10"),
                    ],
                ),
                _put_recv,
                _put_send,
            ),
            return_exceptions=True,
        )
        assert any(isinstance(r, RuntimeError) for r in results)
        st, _ = _decode_asgi_json(put_sent)
        assert st == 400
        del results
        gc.collect()
        await asyncio.sleep(0)
        assert loop_errors == []
    finally:
        gw.stop()
        loop.set_exception_handler(prev_handler)


# ── Item 6: Client short writes, base64 validate=True, unlink & put_task err ─


async def test_client_short_writes_base64_validation_unlink_and_unmasked_put_error(
    live_r1_server: tuple[str, Gateway],
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    base_url, gw = live_r1_server
    reg = await gw.control.register({"fcmToken": "t6"}, list(ALL_SCOPES))
    dev_id = reg.device.id
    api_key = reg.api_key

    # Save real media in store
    expected_bytes = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ" * 5
    saved_media = await gw._config.stores.sms.save_media(
        NewMedia(
            device_id=dev_id,
            content_type="image/png",
            name="pic.png",
            data=expected_bytes,
        )
    )

    # 1. Simulate short os.write returning at most 3 bytes per syscall
    real_os_write = os.write

    def _short_write(fd: int, data: Any) -> int:
        view = memoryview(data)
        return real_os_write(fd, view[: min(3, len(view))])

    monkeypatch.setattr(os, "write", _short_write)

    media_out = tmp_path / "media_short.png"
    async with AsyncSimpClient(base_url, server_secret="r1-secret") as client:
        res = await client.get_media(dev_id, saved_media.id, out_path=media_out)
        assert Path(res["path"]).read_bytes() == expected_bytes

        # Also test ui_screenshot under short writes
        async def _complete_screenshot() -> None:
            while True:
                pend = await gw.control.pending(dev_id)
                if pend:
                    env = verify_command_delivery(pend[0], hash_api_key(api_key))
                    await gw.control.complete(
                        dev_id,
                        {
                            "commandId": env["id"],
                            "status": "succeeded",
                            "result": {
                                "format": "png",
                                "byteLength": len(expected_bytes),
                                "data": base64.b64encode(expected_bytes).decode(
                                    "ascii"
                                ),
                            },
                        },
                    )
                    return
                await asyncio.sleep(0.01)

        shot_out = tmp_path / "shot_short.png"
        shot_helper = asyncio.create_task(_complete_screenshot())
        await client.ui_screenshot(dev_id, out_path=shot_out, wait_ms=3000)
        await shot_helper
        assert shot_out.read_bytes() == expected_bytes

    monkeypatch.setattr(os, "write", real_os_write)

    # 2. Invalid base64 rejected via validate=True without creating file, and write error unlinks target
    async with AsyncSimpClient(base_url, server_secret="r1-secret") as client:
        orig_req = client.request

        async def _corrupt_b64_request(
            method: str, path: str, **kwargs: Any
        ) -> Any:
            if "/media/" in path:
                return {
                    "id": saved_media.id,
                    "deviceId": dev_id,
                    "contentType": "image/png",
                    "size": 4,
                    "data": "bad!base64!$$$",
                }
            return await orig_req(method, path, **kwargs)

        monkeypatch.setattr(client, "request", _corrupt_b64_request)
        bad_b64_path = tmp_path / "should_not_exist.png"
        with pytest.raises(binascii.Error):
            await client.get_media(
                dev_id, saved_media.id, out_path=bad_b64_path
            )
        assert not bad_b64_path.exists()

        monkeypatch.setattr(client, "request", orig_req)

        # Write error after os.open unlinks target cleanly in both get_media and ui_screenshot
        def _failing_write(_fd: int, _data: Any) -> int:
            raise OSError("Simulated disk full")

        monkeypatch.setattr(client_mod.os, "write", _failing_write)
        disk_full_media = tmp_path / "unlinked_media.png"
        with pytest.raises(OSError, match="Simulated disk full"):
            await client.get_media(
                dev_id, saved_media.id, out_path=disk_full_media
            )
        assert not disk_full_media.exists()

        async def _complete_shot_2() -> None:
            while True:
                pend = await gw.control.pending(dev_id)
                if pend:
                    env = verify_command_delivery(pend[0], hash_api_key(api_key))
                    await gw.control.complete(
                        dev_id,
                        {
                            "commandId": env["id"],
                            "status": "succeeded",
                            "result": {
                                "format": "png",
                                "data": base64.b64encode(b"1234").decode("ascii"),
                            },
                        },
                    )
                    return
                await asyncio.sleep(0.01)

        disk_full_shot = tmp_path / "unlinked_shot.png"
        h2 = asyncio.create_task(_complete_shot_2())
        with pytest.raises(OSError, match="Simulated disk full"):
            await client.ui_screenshot(
                dev_id, out_path=disk_full_shot, wait_ms=3000
            )
        await h2
        assert not disk_full_shot.exists()

        monkeypatch.setattr(client_mod.os, "write", real_os_write)

        # 3. Secondary error in get_command must NOT mask original put_task error in files_push
        src_file = tmp_path / "upload.bin"
        src_file.write_bytes(b"payload-bytes")

        async def _broken_get_command(_did: str, _cid: str) -> dict[str, Any]:
            raise RuntimeError("Secondary network error on get_command")

        monkeypatch.setattr(client, "get_command", _broken_get_command)

        # Burn the deterministic streamId so PUT immediately fails with 409 SimpClientError
        idem_key = "unmasked-put-err-key"
        derived_sid = client_mod._derive_stream_id("data.files.push", idem_key)
        gw._burn_stream(dev_id, derived_sid)

        with pytest.raises(SimpClientError) as push_err:
            await client.files_push(
                dev_id,
                src_file,
                "/storage/emulated/0/Download/upload.bin",
                wait_ms=3000,
                idempotency_key=idem_key,
            )
        assert push_err.value.status == 409


# ── Item 7: Strict validation nits (version=True, presence capabilities, *AtInMillis) ─


async def test_strict_validation_nits_version_bool_presence_capabilities_and_millis(
    live_r1_server: tuple[str, Gateway],
) -> None:
    base_url, gw = live_r1_server
    ws_base = base_url.replace("http://", "ws://", 1)

    reg = await gw.control.register({"fcmToken": "t7"}, list(ALL_SCOPES))
    dev_id = reg.device.id
    api_key = reg.api_key
    key_hash = hash_api_key(api_key)

    # 1. verify_command_delivery rejects `"version": True` (since True == 1 in Python)
    fake_env = {
        "version": True,
        "id": str(uuid.uuid4()),
        "deviceId": dev_id,
        "scope": "ui",
        "type": "ui.tree",
        "params": {},
        "issuedAt": 1000,
        "expiresAt": 60000,
    }
    raw_payload = (
        base64.urlsafe_b64encode(compact_json_dumps(fake_env).encode("utf-8"))
        .rstrip(b"=")
        .decode("ascii")
    )
    sig = hmac.new(
        key_hash.encode("utf-8"),
        raw_payload.encode("ascii"),
        hashlib.sha256,
    ).hexdigest()
    with pytest.raises(ValueError, match="Invalid command envelope structure"):
        verify_command_delivery(
            {"kind": "command", "payload": raw_payload, "signature": sig},
            key_hash,
        )

    # 2. ControlPlane.presence & WS heartbeat: omitted capabilities preserves existing; explicit null rejects 400 / 1008
    await gw.control.presence(dev_id, ["sms", "ui"], {"battery": 88})
    assert (await gw.control.capabilities(dev_id))["capabilities"] == [
        "sms",
        "ui",
    ]

    await gw.control.presence(dev_id, UNSET, {"battery": 87})
    assert (await gw.control.capabilities(dev_id))["capabilities"] == [
        "sms",
        "ui",
    ]

    with pytest.raises(HttpError) as null_caps_err:
        await gw.control.presence(dev_id, None, {"battery": 86})
    assert null_caps_err.value.status == 400

    async with websockets.connect(
        f"{ws_base}/devices/{dev_id}/socket",
        additional_headers={"x-api-key": api_key},
    ) as ws:
        # Heartbeat omitting "capabilities" preserves ["sms", "ui"]
        await ws.send('{"kind":"heartbeat","health":{"battery":85}}')
        ready = json.loads(await ws.recv())
        assert ready["kind"] == "ready"
        assert ready["capabilities"] == ["sms", "ui"]

        # Heartbeat with explicit `"capabilities": null` closes WS with 1008
        await ws.send('{"kind":"heartbeat","capabilities":null}')
        with pytest.raises(websockets.exceptions.ConnectionClosed) as cc:
            await ws.recv()
        assert cc.value.rcvd is not None
        assert cc.value.rcvd.code == 1008

    # 3. *AtInMillis rejects bool (True/False) and non-integer float (123.45) with 400 Bad Request
    sent = await gw.sender.send_sms(
        {
            "deviceId": dev_id,
            "recipients": ["+48123123123"],
            "message": "Millis validation test",
        }
    )
    sms_id = sent.sms_ids[0]

    for bad_ms in (True, False, 1700000000123.45, float("nan"), float("inf")):
        with pytest.raises(HttpError) as r_err:
            await gw.sender.receive_sms(
                {
                    "deviceId": dev_id,
                    "sender": "+48999888777",
                    "message": "inbound",
                    "receivedAtInMillis": bad_ms,
                }
            )
        assert r_err.value.status == 400

        for status_val, field_key in (
            ("sent", "sentAtInMillis"),
            ("delivered", "deliveredAtInMillis"),
            ("failed", "failedAtInMillis"),
        ):
            with pytest.raises(HttpError) as u_err:
                await gw.sender.update_sms_status(
                    {
                        "deviceId": dev_id,
                        "smsId": sms_id,
                        "status": status_val,
                        field_key: bad_ms,
                    }
                )
            assert u_err.value.status == 400
