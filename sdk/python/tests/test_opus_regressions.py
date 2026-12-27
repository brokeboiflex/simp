from __future__ import annotations

import asyncio
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import struct
import time
from typing import Any
import uuid

import httpx
import pytest

from simp import (
    ALL_SCOPES,
    AndroidMotionEventAction,
    AsyncSimpClient,
    ControlPlane,
    DeviceUpdate,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    GatewayConfig,
    HttpError,
    MemoryStateStore,
    MemoryStores,
    MmsAttachment,
    ScreenClient,
    ScrcpyControlMessageType,
    ScrcpyControlSerializer,
    SimpClient,
    UpdateDeviceInput,
    build_video_header,
    build_video_packet,
    create_gateway,
    deliver_due_webhooks_once,
    encode_screen_video_frame,
    enqueue_webhook,
    is_attachment_metadata,
    receive_sms,
    register_device,
    revoke_device,
    update_device,
    validate_command,
)
from simp.adapters.postgres import open_postgres_adapter


async def _ok_fcm(
    messages: list[dict[str, Any]], _dev_id: str | None = None
) -> FcmSendResponse:
    return FcmSendResponse(
        success_count=len(messages),
        failure_count=0,
        responses=[
            FcmSingleResponse(success=True, message_id="opus-msg")
            for _ in messages
        ],
    )


# ──────────────────────────────────────────────────────────────────────────
# 1. [HIGH] Total wall-clock timeout on webhook delivery (slow-drip server)
# ──────────────────────────────────────────────────────────────────────────


async def test_webhook_total_wall_clock_timeout_aborts_slow_drip() -> None:
    """A subscriber trickling pre-status headers every 100 ms must abort at the total wall-clock timeout."""

    async def _slow_drip_handler(
        reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        try:
            # Consume HTTP request headers + body so httpx moves to reading response headers.
            header_blob = await reader.readuntil(b"\r\n\r\n")
            content_length = 0
            for line in header_blob.decode("latin1").split("\r\n"):
                if line.lower().startswith("content-length:"):
                    content_length = int(line.split(":", 1)[1].strip())
            if content_length > 0:
                await reader.readexactly(content_length)

            writer.write(b"HTTP/1.1 200 OK\r\n")
            await writer.drain()
            # Trickle response headers every 100 ms for 2.5 seconds without completing
            # the header block (> 0.4s total timeout, while every gap 0.1s < 0.4s).
            for idx in range(25):
                writer.write(f"X-Drip-{idx}: x\r\n".encode("ascii"))
                await writer.drain()
                await asyncio.sleep(0.10)
            writer.write(b"Content-Length: 0\r\nConnection: close\r\n\r\n")
            await writer.drain()
        except (BrokenPipeError, ConnectionResetError, asyncio.CancelledError):
            pass
        finally:
            writer.close()

    server = await asyncio.start_server(_slow_drip_handler, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]

    stores = MemoryStores()
    sub = await stores.webhooks.create_subscription(
        input=__import__(
            "simp.abstractions", fromlist=["NewWebhookSubscription"]
        ).NewWebhookSubscription(
            events=["message.received"],
            delivery_url=f"http://127.0.0.1:{port}/hook",
            signing_secret="slow-drip-secret",
            is_active=True,
        )
    )
    await enqueue_webhook(stores.webhooks, "message.received", str(uuid.uuid4()))

    try:
        start = time.monotonic()
        delivered = await deliver_due_webhooks_once(
            stores.webhooks,
            timeout_seconds=0.40,
        )
        elapsed = time.monotonic() - start
    finally:
        server.close()
        await server.wait_closed()

    assert delivered == 0
    assert elapsed < 1.5, f"Slow-drip delivery took {elapsed:.2f}s (expected ~0.40s)"

    page = await stores.webhooks.list_notifications()
    assert len(page.data) == 1
    notif = page.data[0]
    assert notif.delivered_at is None
    assert notif.delivery_attempt_count == 1
    assert notif.next_delivery_attempt_at is not None

    updated_sub = await stores.webhooks.get_subscription(sub.id)
    assert updated_sub is not None
    assert updated_sub.delivery_attempt_count == 1
    assert updated_sub.delivery_failure_count == 1
    assert updated_sub.successful_delivery_count == 0


# ──────────────────────────────────────────────────────────────────────────
# 2. [MEDIUM] Honor caller-supplied http_client in files_pull/push/apps_install
# ──────────────────────────────────────────────────────────────────────────


async def test_custom_http_client_routed_for_files_pull_push_and_apps_install(
    tmp_path: Path,
) -> None:
    device_id = str(uuid.uuid4())
    pull_payload = b"hello-from-custom-transport-pull" * 4
    pull_sha = hashlib.sha256(pull_payload).hexdigest()

    commands: dict[str, dict[str, Any]] = {}
    stream_hits: list[tuple[str, str]] = []
    uploaded_bodies: dict[str, bytes] = {}

    async def _handler(request: httpx.Request) -> httpx.Response:
        path = request.url.path
        method = request.method
        if method == "POST" and path == f"/devices/{device_id}/commands":
            body = json.loads(request.content.decode("utf-8"))
            cmd_id = str(uuid.uuid4())
            rec = {
                "id": cmd_id,
                "type": body["type"],
                "params": body["params"],
                "status": "pending",
            }
            commands[cmd_id] = rec
            return httpx.Response(201, json={"data": rec})

        if method == "GET" and path.startswith(f"/devices/{device_id}/commands/"):
            cmd_id = path.rsplit("/", 1)[-1]
            return httpx.Response(200, json={"data": commands[cmd_id]})

        if method == "GET" and path.startswith(f"/devices/{device_id}/streams/"):
            stream_id = path.rsplit("/", 1)[-1]
            stream_hits.append((method, path))
            for rec in commands.values():
                if rec["params"].get("streamId") == stream_id:
                    rec["status"] = "succeeded"
                    rec["result"] = {
                        "size": len(pull_payload),
                        "sha256": pull_sha,
                    }
            return httpx.Response(
                200,
                headers={"Content-Type": "application/octet-stream"},
                content=pull_payload,
            )

        if method == "PUT" and path.startswith(f"/devices/{device_id}/streams/"):
            stream_id = path.rsplit("/", 1)[-1]
            stream_hits.append((method, path))
            raw = await request.aread()
            uploaded_bodies[stream_id] = raw
            for rec in commands.values():
                if rec["params"].get("streamId") == stream_id:
                    rec["status"] = "succeeded"
                    rec["result"] = {
                        "bytes": len(raw),
                        "sha256": hashlib.sha256(raw).hexdigest(),
                    }
            return httpx.Response(200, json={"data": {"bytes": len(raw)}})

        return httpx.Response(404, json={"error": f"unhandled {method} {path}"})

    transport = httpx.MockTransport(_handler)
    async with httpx.AsyncClient(transport=transport) as custom_http:
        client = AsyncSimpClient(
            "http://custom-transport.invalid",
            server_secret="test-secret",
            http_client=custom_http,
        )

        # files_pull
        out_file = tmp_path / "pulled.bin"
        pull_res = await client.files_pull(device_id, "/sdcard/a.bin", out_file)
        assert pull_res["bytes"] == len(pull_payload)
        assert pull_res["sha256"] == pull_sha
        assert out_file.read_bytes() == pull_payload

        # files_push
        push_src = tmp_path / "push.bin"
        push_data = b"pushed-bytes-via-custom-client"
        push_src.write_bytes(push_data)
        push_res = await client.files_push(device_id, push_src, "/sdcard/b.bin")
        assert push_res["bytes"] == len(push_data)
        assert uploaded_bodies[push_res["streamId"]] == push_data

        # apps_install
        apk_src = tmp_path / "app.apk"
        apk_data = b"PK\x03\x04fake-apk-bytes"
        apk_src.write_bytes(apk_data)
        install_res = await client.apps_install(device_id, apk_src)
        assert install_res["bytes"] == len(apk_data)
        assert uploaded_bodies[install_res["streamId"]] == apk_data

        await client.aclose()
        # Caller-owned http_client must remain open after client.aclose().
        assert not custom_http.is_closed

    assert [m for m, _ in stream_hits] == ["GET", "PUT", "PUT"]


def test_sync_simp_client_forwards_custom_http_client(tmp_path: Path) -> None:
    device_id = str(uuid.uuid4())
    commands: dict[str, dict[str, Any]] = {}
    stream_put_seen = False

    async def _handler(request: httpx.Request) -> httpx.Response:
        nonlocal stream_put_seen
        path = request.url.path
        if request.method == "POST" and path == f"/devices/{device_id}/commands":
            body = json.loads(request.content.decode("utf-8"))
            cmd_id = str(uuid.uuid4())
            rec = {
                "id": cmd_id,
                "type": body["type"],
                "params": body["params"],
                "status": "pending",
            }
            commands[cmd_id] = rec
            return httpx.Response(201, json={"data": rec})
        if request.method == "GET" and path.startswith(f"/devices/{device_id}/commands/"):
            cmd_id = path.rsplit("/", 1)[-1]
            return httpx.Response(200, json={"data": commands[cmd_id]})
        if request.method == "PUT" and path.startswith(f"/devices/{device_id}/streams/"):
            stream_put_seen = True
            stream_id = path.rsplit("/", 1)[-1]
            raw = await request.aread()
            for rec in commands.values():
                if rec["params"].get("streamId") == stream_id:
                    rec["status"] = "succeeded"
                    rec["result"] = {"bytes": len(raw)}
            return httpx.Response(200, json={"data": {"bytes": len(raw)}})
        return httpx.Response(404, json={"error": "not found"})

    custom_http = httpx.AsyncClient(transport=httpx.MockTransport(_handler))
    src = tmp_path / "sync-push.bin"
    src.write_bytes(b"sync-client-custom-transport")

    with SimpClient(
        "http://sync-custom.invalid",
        server_secret="sec",
        http_client=custom_http,
    ) as sync_client:
        res = sync_client.files_push(device_id, src, "/sdcard/sync.bin")
        assert res["bytes"] == len(b"sync-client-custom-transport")

    assert stream_put_seen


# ──────────────────────────────────────────────────────────────────────────
# 3. [MEDIUM] 3-Way Command Validator Convergence
# ──────────────────────────────────────────────────────────────────────────


def test_command_validator_json_schema_2020_12_integers_and_mms_size_cap() -> None:
    # Integral floats accepted for ttlMs, simNumber, _is_int_in_range, _is_non_neg_int
    assert (
        validate_command(
            {
                "type": "voice.dial",
                "idempotencyKey": "k-int-1",
                "ttlMs": 1000.0,
                "params": {
                    "number": "+15551234567",
                    "mode": "raw",
                    "simNumber": 2.0,
                },
            }
        )
        == "voice"
    )
    assert (
        validate_command(
            {
                "type": "signals.call_log",
                "idempotencyKey": "k-int-2",
                "ttlMs": 1e4,
                "params": {
                    "since": -0.0,
                    "until": 1e2,
                    "afterId": 0.0,
                    "limit": 10.0,
                },
            }
        )
        == "signals"
    )
    assert (
        validate_command(
            {
                "type": "ui.tap",
                "idempotencyKey": "k-int-3",
                "params": {"x": -0.0, "y": 1e2},
            }
        )
        == "ui"
    )

    # Fractional, boolean, non-finite, or > MAX_SAFE_INT rejected
    for bad_cmd in (
        {
            "type": "voice.dial",
            "idempotencyKey": "bad-ttl-frac",
            "ttlMs": 1000.5,
            "params": {"number": "+15551234567", "mode": "raw"},
        },
        {
            "type": "voice.dial",
            "idempotencyKey": "bad-sim-frac",
            "params": {"number": "+15551234567", "mode": "raw", "simNumber": 1.5},
        },
        {
            "type": "voice.dial",
            "idempotencyKey": "bad-sim-zero",
            "params": {"number": "+15551234567", "mode": "raw", "simNumber": -0.0},
        },
        {
            "type": "signals.call_log",
            "idempotencyKey": "bad-since-unsafe",
            "params": {"since": 9007199254740992},
        },
        {
            "type": "signals.call_log",
            "idempotencyKey": "bad-since-neg",
            "params": {"since": -1.0},
        },
        {
            "type": "signals.call_log",
            "idempotencyKey": "bad-since-bool",
            "params": {"since": True},
        },
        {
            "type": "signals.call_log",
            "idempotencyKey": "bad-since-inf",
            "params": {"since": float("inf")},
        },
    ):
        with pytest.raises(HttpError) as exc:
            validate_command(bad_cmd)
        assert exc.value.status == 400

    # mms.send attachments[i].size: accepts integral float & MAX_SAFE_INT, rejects MAX_SAFE_INT + 1
    att_id = str(uuid.uuid4())
    for good_size in (1, 1.0, 1e2, 9007199254740991):
        meta = {
            "id": att_id,
            "contentType": "image/png",
            "name": "a.png",
            "size": good_size,
        }
        assert is_attachment_metadata(meta)
        assert (
            validate_command(
                {
                    "type": "mms.send",
                    "idempotencyKey": f"mms-ok-{good_size}",
                    "params": {
                        "smsId": str(uuid.uuid4()),
                        "smsBatchId": str(uuid.uuid4()),
                        "message": "hi",
                        "recipients": ["+15551234567"],
                        "attachments": [meta],
                    },
                }
            )
            == "sms"
        )

    for bad_size in (0, -0.0, -1, 1.5, True, float("inf"), 9007199254740992, 9007199254740992.0):
        meta = {
            "id": att_id,
            "contentType": "image/png",
            "name": "a.png",
            "size": bad_size,
        }
        assert not is_attachment_metadata(meta)

    assert not is_attachment_metadata(
        MmsAttachment(
            id=att_id,
            content_type="image/png",
            name="a.png",
            size=9007199254740992,
        )
    )
    assert is_attachment_metadata(
        MmsAttachment(
            id=att_id,
            content_type="image/png",
            name="a.png",
            size=9007199254740991,
        )
    )


def test_command_validator_ecma262_whitespace_convergence() -> None:
    """BOM (\\ufeff) is blank per ECMA-262 \\s; NEL (\\x85) and FS (\\x1c) are NOT blank."""
    sms_id = str(uuid.uuid4())
    batch_id = str(uuid.uuid4())
    att = {
        "id": str(uuid.uuid4()),
        "contentType": "image/jpeg",
        "name": None,
        "size": 12,
    }

    def _commands_for_text(val: str) -> list[dict[str, Any]]:
        return [
            {
                "type": "notifications.dismiss",
                "idempotencyKey": "k-nd",
                "params": {"key": val},
            },
            {
                "type": "data.contacts.delete",
                "idempotencyKey": "k-cd",
                "params": {"lookupKey": val},
            },
            {
                "type": "notifications.action",
                "idempotencyKey": "k-na",
                "params": {"key": "ok-key", "actionIndex": 0, "replyText": val},
            },
            {
                "type": "data.contacts.upsert",
                "idempotencyKey": "k-cu",
                "params": {"displayName": val},
            },
            {
                "type": "sms.send",
                "idempotencyKey": "k-sms",
                "params": {
                    "smsId": sms_id,
                    "smsBatchId": batch_id,
                    "message": "hello",
                    "recipients": [val],
                },
            },
            {
                "type": "mms.send",
                "idempotencyKey": "k-mms",
                "params": {
                    "smsId": sms_id,
                    "smsBatchId": batch_id,
                    "message": "",
                    "recipients": [val],
                    "attachments": [att],
                },
            },
        ]

    # \ufeff (BOM) and space+\ufeff MUST be rejected as blank
    for blank in ("\ufeff", " \t\u3000\ufeff"):
        for cmd in _commands_for_text(blank):
            with pytest.raises(HttpError) as exc:
                validate_command(cmd)
            assert exc.value.status == 400, f"Expected 400 for {cmd['type']} with {blank!r}"

    # \x85 (NEL) and \x1c (ASCII FS) are NOT ECMA-262 \s, so MUST be accepted
    for non_blank in ("\x85", "\x1c"):
        for cmd in _commands_for_text(non_blank):
            assert validate_command(cmd) in ALL_SCOPES


# ──────────────────────────────────────────────────────────────────────────
# 4. [MEDIUM] HTTP Validation & Atomic Re-Enable Parity
# ──────────────────────────────────────────────────────────────────────────


async def test_devices_validation_non_negative_ints_and_nullable_fcm_token() -> None:
    stores = MemoryStores()

    # Reject negative appVersionCode and simCardCount on register
    for bad in ({"appVersionCode": -1}, {"simCardCount": -1}):
        with pytest.raises(HttpError) as exc:
            await register_device(stores.devices, {"fcmToken": "tok-1", **bad})
        assert exc.value.status == 400

    # Reject null / empty / whitespace fcmToken on register
    for bad_tok in (None, "", "   ", 123):
        with pytest.raises(HttpError) as exc:
            await register_device(stores.devices, {"fcmToken": bad_tok})
        assert exc.value.status == 400

    # 0 is allowed on register
    reg = await register_device(
        stores.devices,
        {"fcmToken": "tok-valid", "appVersionCode": 0, "simCardCount": 0},
    )
    assert reg.device.app_version_code == 0
    assert reg.device.sim_card_count == 0

    # Reject negative appVersionCode and simCardCount on update
    for bad in ({"appVersionCode": -1}, {"simCardCount": -1}):
        with pytest.raises(HttpError) as exc:
            await update_device(stores.devices, reg.device.id, bad)
        assert exc.value.status == 400

    # Allow {"fcmToken": None} on PATCH to clear fcm_token
    cleared = await update_device(stores.devices, reg.device.id, {"fcmToken": None})
    assert cleared.fcm_token is None

    # Allow UpdateDeviceInput(fcm_token=None) as well
    re_set = await update_device(
        stores.devices, reg.device.id, UpdateDeviceInput(fcm_token="tok-restored")
    )
    assert re_set.fcm_token == "tok-restored"
    cleared2 = await update_device(
        stores.devices, reg.device.id, UpdateDeviceInput(fcm_token=None)
    )
    assert cleared2.fcm_token is None

    # Still reject empty / whitespace / non-string fcmToken on PATCH
    for bad_tok in ("", "   ", 42, True, "bad\x00tok"):
        with pytest.raises(HttpError) as exc:
            await update_device(stores.devices, reg.device.id, {"fcmToken": bad_tok})
        assert exc.value.status == 400


async def test_receive_sms_strict_rfc3339_received_at() -> None:
    stores = MemoryStores()
    reg = await register_device(stores.devices, {"fcmToken": "tok-sms-ts"})

    async def _noop_notify(_ev: str, _sid: str) -> None:
        return None

    for bad_ts in (
        "20260101",
        "2026-01-01",
        "2026-01-01T00:00:00",
        "2026-01-01T00:00:00+0000",
        "2026-01-01T00:00:00Z\n",
        "٢٠٢٦-01-01T00:00:00Z",
        "2026-99-99T00:00:00Z",
        12345,
        True,
    ):
        with pytest.raises(HttpError) as exc:
            await receive_sms(
                stores.devices,
                stores.sms,
                _noop_notify,
                {
                    "deviceId": reg.device.id,
                    "sender": "+15550001111",
                    "message": "hi",
                    "receivedAt": bad_ts,
                },
            )
        assert exc.value.status == 400, f"Expected 400 for receivedAt={bad_ts!r}"

    for good_ts, expected in (
        ("2026-01-01T00:00:00Z", datetime(2026, 1, 1, 0, 0, 0, tzinfo=timezone.utc)),
        (
            "2026-01-01T02:00:00.250+02:00",
            datetime(2026, 1, 1, 0, 0, 0, 250000, tzinfo=timezone.utc),
        ),
        ("2026-01-01 00:00:00z", datetime(2026, 1, 1, 0, 0, 0, tzinfo=timezone.utc)),
    ):
        row = await receive_sms(
            stores.devices,
            stores.sms,
            _noop_notify,
            {
                "deviceId": reg.device.id,
                "sender": "+15550001111",
                "message": "ok",
                "receivedAt": good_ts,
            },
        )
        assert row.received_at == expected


async def test_control_complete_error_validation_before_lookup_and_null_allowed() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
    cp = ControlPlane(stores.devices, state)
    reg = await cp.register({"fcmToken": "tok-complete"}, ["ui"])

    # Invalid error types or invalid text MUST fail with 400 BEFORE command lookup
    missing_cmd_id = str(uuid.uuid4())
    for bad_err in (5, True, [], {}, "nul\x00err", "surr\ud800err"):
        with pytest.raises(HttpError) as exc:
            await cp.complete(
                reg.device.id,
                {
                    "commandId": missing_cmd_id,
                    "status": "failed",
                    "error": bad_err,
                },
            )
        assert exc.value.status == 400

    # Valid command with "error": None succeeds and omits error field
    cmd = await cp.submit(
        reg.device.id,
        {
            "type": "ui.global",
            "idempotencyKey": "k-null-err",
            "params": {"action": "home"},
        },
    )
    done = await cp.complete(
        reg.device.id,
        {
            "commandId": cmd["id"],
            "status": "succeeded",
            "result": {"ok": True},
            "error": None,
        },
    )
    assert done["status"] == "succeeded"
    assert "error" not in done


async def test_memory_store_atomic_reenable_rejects_revoked_device() -> None:
    stores = MemoryStores()
    reg = await register_device(stores.devices, {"fcmToken": "tok-race-mem"})
    await revoke_device(stores.devices, reg.device.id)

    # Even bypassing update_device's pre-check (simulating a race), store.update MUST raise 409
    with pytest.raises(HttpError) as exc:
        await stores.devices.update(reg.device.id, DeviceUpdate(enabled=True))
    assert exc.value.status == 409

    row = await stores.devices.get_by_id(reg.device.id)
    assert row is not None
    assert row.enabled is False
    assert row.api_key_hash is None


@pytest.mark.skipif(
    not os.environ.get("SIMP_TEST_DATABASE_URL"),
    reason="SIMP_TEST_DATABASE_URL not set",
)
async def test_postgres_atomic_reenable_for_update_prevents_revocation_race() -> None:
    dsn = os.environ["SIMP_TEST_DATABASE_URL"]
    pool, pg_stores, _state = await open_postgres_adapter(dsn, min_size=2, max_size=8)
    try:
        reg = await register_device(pg_stores.devices, {"fcmToken": "tok-pg-race"})
        # 1. Verify direct store.update(enabled=True) on a revoked device raises 409 atomically
        await revoke_device(pg_stores.devices, reg.device.id)
        with pytest.raises(HttpError) as exc:
            await pg_stores.devices.update(reg.device.id, DeviceUpdate(enabled=True))
        assert exc.value.status == 409
        row = await pg_stores.devices.get_by_id(reg.device.id)
        assert row is not None
        assert row.enabled is False
        assert row.api_key_hash is None

        # 2. Verify clearing fcmToken to NULL works on PostgreSQL
        reg2 = await register_device(
            pg_stores.devices, {"fcmToken": "tok-pg-clear"}
        )
        cleared = await update_device(
            pg_stores.devices, reg2.device.id, {"fcmToken": None}
        )
        assert cleared.fcm_token is None

        # 3. Concurrent revoke vs re-enable must NEVER leave enabled=True with api_key_hash=None
        for _ in range(5):
            r = await register_device(
                pg_stores.devices, {"fcmToken": "tok-pg-conc"}
            )
            results = await asyncio.gather(
                revoke_device(pg_stores.devices, r.device.id),
                pg_stores.devices.update(r.device.id, DeviceUpdate(enabled=True)),
                return_exceptions=True,
            )
            final = await pg_stores.devices.get_by_id(r.device.id)
            assert final is not None
            assert not (final.enabled and final.api_key_hash is None)
            # If the update saw the revoked row, it raised HttpError(409)
            if isinstance(results[1], HttpError):
                assert results[1].status == 409
    finally:
        await pool.close()


# ──────────────────────────────────────────────────────────────────────────
# 5. [LOW] ScreenClient bounded queue, inject_text 300B cap, gesture cancel
# ──────────────────────────────────────────────────────────────────────────


def test_scrcpy_inject_text_300_utf8_byte_cap() -> None:
    ser = ScrcpyControlSerializer()
    # Exact 300 ASCII bytes passes
    pkt_300 = ser.inject_text("a" * 300)
    assert pkt_300[0] == int(ScrcpyControlMessageType.INJECT_TEXT)
    assert struct.unpack(">I", pkt_300[1:5])[0] == 300

    # 301 ASCII bytes fails
    with pytest.raises(ValueError, match="300 UTF-8 bytes"):
        ser.inject_text("a" * 301)

    # 100 3-byte UTF-8 chars (300 bytes) passes; 101 (303 bytes) fails
    pkt_utf8 = ser.inject_text("€" * 100)
    assert struct.unpack(">I", pkt_utf8[1:5])[0] == 300
    with pytest.raises(ValueError, match="300 UTF-8 bytes"):
        ser.inject_text("€" * 101)


class _FakeBinaryWs:
    """Minimal in-memory AsyncBinarySocket for testing ScreenClient behavior."""

    def __init__(self) -> None:
        self.inbound: asyncio.Queue[bytes | None] = asyncio.Queue()
        self.sent: list[bytes] = []
        self.sent_event = asyncio.Event()
        self.closed = False

    async def send(self, message: bytes) -> None:
        self.sent.append(bytes(message))
        self.sent_event.set()

    async def recv(self) -> bytes:
        item = await self.inbound.get()
        if item is None:
            import websockets.exceptions
            from websockets.frames import Close

            raise websockets.exceptions.ConnectionClosedOK(
                Close(1000, "done"), None
            )
        return item

    async def close(self, code: int = 1000, reason: str = "") -> None:
        self.closed = True
        self.inbound.put_nowait(None)


async def test_screen_client_bounded_packet_queue_drops_oldest() -> None:
    ws = _FakeBinaryWs()
    with pytest.raises(ValueError):
        ScreenClient(ws, max_queued_packets=0)
    with pytest.raises(ValueError):
        ScreenClient(ws, max_queued_packets=True)

    client = ScreenClient(ws, max_queued_packets=4)
    try:
        header = build_video_header(device_name="Bounded", codec="h264", width=720, height=1280)
        ws.inbound.put_nowait(encode_screen_video_frame(header))
        for i in range(10):
            ws.inbound.put_nowait(
                encode_screen_video_frame(
                    build_video_packet(f"pkt-{i}".encode("ascii"), pts_us=i * 1000)
                )
            )
        ws.inbound.put_nowait(None)

        meta = await client.wait_video_metadata(timeout_s=2.0)
        assert meta.device_name == "Bounded"

        # Wait for reader loop to process all 10 frames and close
        await asyncio.wait_for(client.closed, timeout=2.0)

        received = [pkt.data for pkt in [p async for p in client.packets()]]
        assert received == [b"pkt-6", b"pkt-7", b"pkt-8", b"pkt-9"]
    finally:
        await client.close()


def _parse_touch_frame(raw: bytes) -> tuple[int, int, int]:
    """Decode tagged control frame (`0x02` + INJECT_TOUCH) -> (action, x, y)."""
    assert raw[0] == 0x02
    msg_type, action, _ptr, px, py = struct.unpack_from(">BBQii", raw, 1)
    assert msg_type == int(ScrcpyControlMessageType.INJECT_TOUCH)
    return action, px, py


async def test_screen_client_tap_and_swipe_cancellation_sends_touch_up() -> None:
    ws = _FakeBinaryWs()
    client = ScreenClient(ws, control=True)
    try:
        # 1. Cancel tap mid-hold -> must send ACTION_UP at (100, 200)
        tap_task = asyncio.create_task(
            client.tap(100, 200, 1080, 2400, duration_ms=5000)
        )
        await asyncio.wait_for(ws.sent_event.wait(), timeout=2.0)
        assert len(ws.sent) == 1
        assert _parse_touch_frame(ws.sent[0]) == (
            int(AndroidMotionEventAction.DOWN),
            100,
            200,
        )
        tap_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await tap_task

        assert len(ws.sent) == 2
        assert _parse_touch_frame(ws.sent[1]) == (
            int(AndroidMotionEventAction.UP),
            100,
            200,
        )

        # 2. Cancel swipe mid-drag -> must send ACTION_UP at last moved point
        ws.sent.clear()
        ws.sent_event.clear()
        swipe_task = asyncio.create_task(
            client.swipe(100, 200, 900, 1200, 1080, 2400, steps=10, duration_ms=5000)
        )
        await asyncio.wait_for(ws.sent_event.wait(), timeout=2.0)
        assert _parse_touch_frame(ws.sent[0]) == (
            int(AndroidMotionEventAction.DOWN),
            100,
            200,
        )
        swipe_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await swipe_task

        assert len(ws.sent) >= 2
        last_action, last_x, last_y = _parse_touch_frame(ws.sent[-1])
        assert last_action == int(AndroidMotionEventAction.UP)
        assert (last_x, last_y) == (100, 200)
    finally:
        await client.close()


async def test_gateway_http_patch_fcm_token_null_and_results_invalid_error() -> None:
    stores = MemoryStores()
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=MemoryStateStore(),
            server_secret="gw-opus-sec",
            fcm=FcmConfig(
                project_id="p",
                transport=_ok_fcm,
            ),
        )
    )
    reg = await gw.control.register({"fcmToken": "tok-gw-null"}, ["ui"])

    # Verify gateway HTTP layer accepts PATCH {"fcmToken": null} and rejects invalid error before lookup
    import socket
    import uvicorn

    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.listen(128)
    sock.setblocking(False)
    server = uvicorn.Server(
        uvicorn.Config(
            app=gw,
            host="127.0.0.1",
            port=port,
            log_level="critical",
            ws="websockets-sansio",
        )
    )
    task = asyncio.create_task(server.serve(sockets=[sock]))
    while not server.started:
        await asyncio.sleep(0.01)

    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}") as http:
            r_patch = await http.patch(
                f"/devices/{reg.device.id}",
                headers={"x-server-secret": "gw-opus-sec"},
                json={"fcmToken": None},
            )
            assert r_patch.status_code == 200
            assert r_patch.json()["data"]["fcmToken"] is None

            r_bad_neg = await http.patch(
                f"/devices/{reg.device.id}",
                headers={"x-server-secret": "gw-opus-sec"},
                json={"appVersionCode": -1},
            )
            assert r_bad_neg.status_code == 400

            r_bad_err = await http.post(
                f"/devices/{reg.device.id}/results",
                headers={"x-api-key": reg.api_key},
                json={
                    "commandId": str(uuid.uuid4()),
                    "status": "failed",
                    "error": 5,
                },
            )
            assert r_bad_err.status_code == 400

            r_bad_ts = await http.post(
                f"/devices/{reg.device.id}/receive-sms",
                headers={"x-api-key": reg.api_key},
                json={
                    "sender": "+15551234567",
                    "message": "hi",
                    "receivedAt": "2026-01-01T00:00:00",
                },
            )
            assert r_bad_ts.status_code == 400
    finally:
        gw.stop()
        server.should_exit = True
        await asyncio.wait_for(task, timeout=5.0)
