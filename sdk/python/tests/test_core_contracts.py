from __future__ import annotations

import base64
from datetime import datetime, timezone
import json
import subprocess
import sys
from typing import Any
import uuid

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
import httpx
import pytest

from simp import (
    API_KEY_RE,
    BACKOFF_SECONDS,
    FcmClient,
    FcmConfig,
    FcmErrorInfo,
    FcmSendResponse,
    FcmSingleResponse,
    HttpError,
    MemoryStateStore,
    MemoryStores,
    SenderConfig,
    WebhookEvent,
    create_sender,
    deliver_due_webhooks_once,
    enqueue_device_event_webhook,
    generate_api_key,
    hash_api_key,
    public_data,
    require_device_access,
    require_server,
    resolve_device_by_api_key,
    revoke_device,
    sign_webhook_payload,
    update_device,
    update_sms_status,
    verify_api_key,
    verify_server_secret,
    verify_webhook_signature,
    wake_message,
)
from simp.abstractions import WebhookNotificationUpdate, WebhookSubscriptionUpdate


def test_core_imports_zero_psycopg() -> None:
    proc = subprocess.run(
        [
            sys.executable,
            "-c",
            (
                "import sys, simp; "
                "bad = [m for m in sys.modules if m == 'psycopg' or m.startswith('psycopg.') or m.startswith('psycopg_pool')]; "
                "assert not bad, f'Core imported psycopg modules: {bad}'"
            ),
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    assert proc.returncode == 0


async def test_auth_keys_and_revocation() -> None:
    stores = MemoryStores()
    key = generate_api_key()
    assert API_KEY_RE.fullmatch(key)
    key_hash = hash_api_key(key)
    assert len(key_hash) == 64
    assert verify_api_key(key, key_hash)
    assert not verify_api_key(key + "x", key_hash)
    assert not verify_api_key(key, None)

    assert verify_server_secret({"x-server-secret": "top-secret"}, "top-secret")
    assert verify_server_secret(
        {"Authorization": "Bearer top-secret"}, "top-secret"
    )
    assert not verify_server_secret({"x-server-secret": "wrong"}, "top-secret")
    assert require_server({"x-server-secret": "top-secret"}, "top-secret").kind == "server"

    with pytest.raises(HttpError) as exc_info:
        require_server({}, "top-secret")
    assert exc_info.value.status == 401

    sender = create_sender(
        SenderConfig(
            stores=stores,
            server_secret="top-secret",
            fcm=FcmConfig(project_id="test"),
        )
    )
    reg = await sender.register_device({"fcmToken": "fcm-1", "model": "Pixel 8"})
    assert API_KEY_RE.fullmatch(reg.api_key)

    # public_data strips apiKeyHash and signingSecret recursively
    wire = public_data(
        {
            "device": reg.device,
            "nested": [{"signingSecret": "s3cr3t", "keep": 1}],
        }
    )
    assert "apiKeyHash" not in wire["device"]
    assert wire["nested"] == [{"keep": 1}]

    resolved = await resolve_device_by_api_key(stores.devices, reg.api_key)
    assert resolved == reg.device.id

    ident_dev = await require_device_access(
        stores.devices, {"x-api-key": reg.api_key}, reg.device.id.upper(), "top-secret"
    )
    assert ident_dev.kind == "device"
    assert ident_dev.device_id == reg.device.id

    # Cross-device API key rejected with 403
    with pytest.raises(HttpError) as cross_err:
        await require_device_access(
            stores.devices,
            {"x-api-key": reg.api_key},
            str(uuid.uuid4()),
            "top-secret",
        )
    assert cross_err.value.status == 403

    # Phone pausing itself keeps api_key_hash and can re-enable itself
    paused = await update_device(stores.devices, reg.device.id, {"enabled": False})
    assert paused.enabled is False
    assert paused.api_key_hash is not None
    resumed = await update_device(stores.devices, reg.device.id, {"enabled": True})
    assert resumed.enabled is True

    # Admin revoke sets enabled=False and api_key_hash=None; re-enabling returns 409
    revoked = await revoke_device(stores.devices, reg.device.id)
    assert revoked.enabled is False
    assert revoked.api_key_hash is None
    assert await resolve_device_by_api_key(stores.devices, reg.api_key) is None

    with pytest.raises(HttpError) as reenable_err:
        await update_device(stores.devices, reg.device.id, {"enabled": True})
    assert reenable_err.value.status == 409


async def test_sms_mms_lifecycle_and_invariants() -> None:
    stores = MemoryStores()
    dispatched: list[dict[str, Any]] = []

    class FakeLegacyTransport:
        supports_mms = False

        async def send_each(
            self, messages: list[dict[str, Any]], device_id: str | None = None
        ) -> FcmSendResponse:
            dispatched.extend(messages)
            return FcmSendResponse(
                success_count=len(messages),
                failure_count=0,
                responses=[
                    FcmSingleResponse(success=True, message_id=f"m-{i}")
                    for i in range(len(messages))
                ],
            )

    class FakeCommandTransport:
        supports_mms = True

        async def send_each(
            self, messages: list[dict[str, Any]], device_id: str | None = None
        ) -> FcmSendResponse:
            dispatched.extend(messages)
            return FcmSendResponse(
                success_count=len(messages),
                failure_count=0,
                responses=[
                    FcmSingleResponse(success=True, message_id=f"cmd-{i}")
                    for i in range(len(messages))
                ],
            )

    events_seen: list[tuple[str, str]] = []
    legacy_sender = create_sender(
        SenderConfig(
            stores=stores,
            server_secret="sec",
            fcm=FcmConfig(project_id="test"),
            sms_transport=FakeLegacyTransport(),
            on_event=lambda ev, row: events_seen.append((ev, row.status)),
        )
    )
    reg = await legacy_sender.register_device({"fcmToken": "tok-1"})
    dev_id = reg.device.id

    # Legacy transport rejects MMS attachments with 400 before storing anything
    b64_png = base64.b64encode(b"\x89PNG\r\n\x1a\n").decode("ascii")
    with pytest.raises(HttpError) as mms_legacy_err:
        await legacy_sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48123456789"],
                "attachments": [{"contentType": "image/png", "data": b64_png}],
            }
        )
    assert mms_legacy_err.value.status == 400

    # Command transport supports MMS (up to 20 attachments, 5 MiB total, 256-char subject)
    sender = create_sender(
        SenderConfig(
            stores=stores,
            server_secret="sec",
            fcm=FcmConfig(project_id="test"),
            sms_transport=FakeCommandTransport(),
            on_event=lambda ev, row: events_seen.append((ev, row.status)),
        )
    )
    mms_res = await sender.send_sms(
        {
            "deviceId": dev_id,
            "recipients": ["+48 111 222 333", "+48444555666"],
            "message": "",
            "subject": "S" * 256,
            "simNumber": 2,
            "attachments": [
                {"contentType": "Image/PNG", "name": "pic.png", "data": b64_png}
            ],
        }
    )
    assert len(mms_res.sms_ids) == 2
    s1 = await sender.get_sms(dev_id, mms_res.sms_ids[0])
    s2 = await sender.get_sms(dev_id, mms_res.sms_ids[1])
    assert s1.attachments is not None and s2.attachments is not None
    # Stored once, shared media id across recipients
    assert s1.attachments[0].id == s2.attachments[0].id
    assert s1.attachments[0].content_type == "image/png"
    media = await sender.get_media(dev_id, s1.attachments[0].id)
    assert media.data == b64_png

    # Invalid MMS validations: application/smil, unpadded base64, >256 subject, >5 MiB, subject without attachments
    for bad_send in [
        {
            "deviceId": dev_id,
            "recipients": ["+48123"],
            "message": "hi",
            "subject": "No attachments",
        },
        {
            "deviceId": dev_id,
            "recipients": ["+48123"],
            "attachments": [{"contentType": "application/smil", "data": b64_png}],
        },
        {
            "deviceId": dev_id,
            "recipients": ["+48123"],
            "attachments": [{"contentType": "image/png", "data": "abc"}],
        },
        {
            "deviceId": dev_id,
            "recipients": ["+48123"],
            "subject": "S" * 257,
            "attachments": [{"contentType": "image/png", "data": b64_png}],
        },
        {
            "deviceId": dev_id,
            "recipients": ["+48123,+48456"],
            "message": "comma joined",
        },
    ]:
        with pytest.raises(HttpError) as bad_err:
            await sender.send_sms(bad_send)
        assert bad_err.value.status == 400

    # send_bulk_sms validates all entries upfront and rejects MMS
    before_stats = await sender.get_stats()
    with pytest.raises(HttpError) as bulk_mms_err:
        await sender.send_bulk_sms(
            {
                "deviceId": dev_id,
                "messageTemplate": "Promo",
                "messages": [
                    {"message": "Valid first", "recipients": ["+48111111111"]},
                    {
                        "message": "Invalid second with attachment",
                        "recipients": ["+48222222222"],
                        "attachments": [
                            {"contentType": "image/png", "data": b64_png}
                        ],
                    },
                ],
            }
        )
    assert bulk_mms_err.value.status == 400
    after_stats = await sender.get_stats()
    assert after_stats.total_sent_sms_count == before_stats.total_sent_sms_count

    # receive_sms: receivedAtInMillis=0 Unix epoch is preserved, and empty message allowed with MMS
    inbound_mms = await sender.receive_sms(
        {
            "deviceId": dev_id,
            "sender": "+48999888777",
            "message": "",
            "receivedAtInMillis": 0,
            "attachments": [{"contentType": "image/jpeg", "data": b64_png}],
        }
    )
    assert inbound_mms.received_at == datetime(1970, 1, 1, tzinfo=timezone.utc)
    assert inbound_mms.type == "RECEIVED"
    assert inbound_mms.status == "received"

    # Forward-only status lifecycle: batch starts "pending", late sent after delivered fills missing sent_at, first terminal wins
    batch_res = await sender.send_sms(
        {
            "deviceId": dev_id,
            "recipients": ["+48100200300", "+48100200301"],
            "message": "Lifecycle test",
        }
    )
    msg_a, msg_b = batch_res.sms_ids
    initial_batch = await sender.get_sms_batch(dev_id, batch_res.sms_batch_id)
    assert initial_batch.batch.status == "pending"

    await update_sms_status(
        stores.sms,
        lambda _e, _id: _noop(),
        {
            "deviceId": dev_id,
            "smsId": msg_a,
            "smsBatchId": batch_res.sms_batch_id,
            "status": "delivered",
            "deliveredAtInMillis": 2000,
        },
    )
    # Late "sent" keeps "delivered" and fills sent_at!
    await update_sms_status(
        stores.sms,
        lambda _e, _id: _noop(),
        {
            "deviceId": dev_id,
            "smsId": msg_a,
            "smsBatchId": batch_res.sms_batch_id,
            "status": "sent",
            "sentAtInMillis": 1000,
        },
    )
    # Conflicting terminal "failed" after "delivered" is ignored!
    await update_sms_status(
        stores.sms,
        lambda _e, _id: _noop(),
        {
            "deviceId": dev_id,
            "smsId": msg_a,
            "smsBatchId": batch_res.sms_batch_id,
            "status": "failed",
            "failedAtInMillis": 3000,
        },
    )
    row_a = await sender.get_sms(dev_id, msg_a)
    assert row_a.status == "delivered"
    assert row_a.sent_at == datetime.fromtimestamp(1.0, tz=timezone.utc)
    assert row_a.delivered_at == datetime.fromtimestamp(2.0, tz=timezone.utc)
    assert row_a.failed_at is None

    # Complete sibling msg_b -> batch rolls up to "completed"
    await sender.update_sms_status(
        {
            "deviceId": dev_id,
            "smsId": msg_b,
            "smsBatchId": batch_res.sms_batch_id,
            "status": "delivered",
            "deliveredAtInMillis": 2500,
        }
    )
    batch_full = await sender.get_sms_batch(dev_id, batch_res.sms_batch_id)
    assert batch_full.batch.status == "completed"


async def _noop() -> None:
    return None


async def test_webhooks_hmac_backoff_and_inactive_skip() -> None:
    assert set(e.value for e in WebhookEvent) == {
        "message.received",
        "message.sent",
        "message.delivered",
        "message.failed",
        "message.status",
        "notifications.posted",
        "notifications.removed",
        "signals.status",
        "voice.call",
        "voice.health",
        "screen.session",
    }
    assert BACKOFF_SECONDS == (30, 120, 600, 3600, 21600)

    stores = MemoryStores()
    secret = "whsec_super_secret_signing_key"
    sub = await stores.webhooks.create_subscription(
        input=_new_sub(["notifications.posted", "message.received"], secret)
    )
    dev_id = str(uuid.uuid4()).upper()
    ev = {
        "id": str(uuid.uuid4()),
        "sequence": 7,
        "type": "notifications.posted",
        "data": {"key": "0|com.app|1", "packageName": "com.app", "postTime": 123},
        "createdAt": 1700000000000,
    }
    await enqueue_device_event_webhook(stores.webhooks, dev_id, ev)
    page = await stores.webhooks.list_notifications()
    assert page.meta.total == 1
    notif = page.data[0]
    assert notif.sms_id is None
    assert notif.payload["deviceId"] == dev_id.lower()

    # Simulate 6 consecutive 500 failures -> aborts on 6th attempt
    attempts_received: list[tuple[bytes, str, str]] = []

    def _fail_handler(request: httpx.Request) -> httpx.Response:
        attempts_received.append(
            (
                request.content,
                request.headers["X-Anytech-Signature"],
                request.headers["X-Anytech-Event"],
            )
        )
        return httpx.Response(503, text="unavailable")

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(_fail_handler)
    ) as mock_http:
        for attempt_idx in range(1, 7):
            await deliver_due_webhooks_once(stores.webhooks, http_client=mock_http)
            updated = (await stores.webhooks.list_notifications()).data[0]
            assert updated.delivery_attempt_count == attempt_idx
            if attempt_idx < 6:
                assert updated.next_delivery_attempt_at is not None
                assert updated.delivery_attempt_aborted_at is None
                # Fast-forward next_delivery_attempt_at so we can test the next retry immediately
                await stores.webhooks.update_notification(
                    updated.id,
                    WebhookNotificationUpdate(
                        next_delivery_attempt_at=datetime.now(timezone.utc)
                    ),
                )
            else:
                assert updated.delivery_attempt_aborted_at is not None
                assert updated.next_delivery_attempt_at is None

    assert len(attempts_received) == 6
    raw_body, sig_hdr, ev_hdr = attempts_received[0]
    assert ev_hdr == "notifications.posted"
    assert verify_webhook_signature(secret, raw_body, sig_hdr)
    assert sign_webhook_payload(secret, raw_body) == sig_hdr
    assert not verify_webhook_signature("wrong", raw_body, sig_hdr)

    # Inactive subscription skip sets next_delivery_attempt_at = None without POSTing
    await enqueue_device_event_webhook(
        stores.webhooks,
        dev_id,
        {**ev, "id": str(uuid.uuid4()), "sequence": 8},
    )
    await stores.webhooks.update_subscription(
        sub.id, WebhookSubscriptionUpdate(is_active=False)
    )
    called = False

    def _unexpected_handler(_req: httpx.Request) -> httpx.Response:
        nonlocal called
        called = True
        return httpx.Response(200)

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(_unexpected_handler)
    ) as mock_http:
        await deliver_due_webhooks_once(stores.webhooks, http_client=mock_http)
    assert not called
    latest_notif = (await stores.webhooks.list_notifications()).data[0]
    assert latest_notif.next_delivery_attempt_at is None
    assert latest_notif.delivered_at is None


def _new_sub(events: list[str], secret: str) -> Any:
    from simp.abstractions import NewWebhookSubscription

    return NewWebhookSubscription(
        events=events,
        delivery_url="https://hooks.example.test/simp",
        signing_secret=secret,
        is_active=True,
    )


async def test_fcm_client_jwt_and_http_v1() -> None:
    private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    pem = private_key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    ).decode("utf-8")

    requests_log: list[httpx.Request] = []

    def _fcm_handler(req: httpx.Request) -> httpx.Response:
        requests_log.append(req)
        if req.url.host == "oauth2.googleapis.com":
            return httpx.Response(
                200,
                json={"access_token": "ya29.mock-token", "expires_in": 3600},
            )
        assert req.headers["Authorization"] == "Bearer ya29.mock-token"
        payload = json.loads(req.content.decode("utf-8"))
        if payload["message"]["token"] == "bad-token":
            return httpx.Response(
                404,
                json={
                    "error": {
                        "status": "UNREGISTERED",
                        "message": "Requested entity was not found.",
                    }
                },
            )
        return httpx.Response(
            200, json={"name": "projects/demo-proj/messages/12345"}
        )

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(_fcm_handler)
    ) as mock_http:
        fcm = FcmClient(
            FcmConfig(
                project_id="demo-proj",
                client_email="firebase-adminsdk@demo-proj.iam.gserviceaccount.com",
                private_key=pem,
                http_client=mock_http,
            )
        )
        res = await fcm.send_each(
            [wake_message("good-token"), wake_message("bad-token")]
        )
        assert res.success_count == 1
        assert res.failure_count == 1
        assert res.responses[0].message_id == "projects/demo-proj/messages/12345"
        assert res.responses[1].error == FcmErrorInfo(
            code="UNREGISTERED", message="Requested entity was not found."
        )
        assert len(requests_log) == 3  # 1 token exchange + 2 message sends
