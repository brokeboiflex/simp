from __future__ import annotations

import asyncio
import base64
import json
from typing import Any
import uuid

import pytest

from simp import (
    ALL_SCOPES,
    COMMAND_TYPES,
     EVENT_TYPES,
    ControlPlane,
    HttpError,
    MemoryDeviceStore,
    MemoryStateStore,
    create_command_transport,
    hash_api_key,
    normalize_posix_path,
    register_device,
    scope_of,
    setup_link,
    validate_command,
    validate_scopes,
    verify_command_delivery,
    wake_message,
)


async def _make_fixture(
    clock: Any = None,
) -> tuple[MemoryDeviceStore, MemoryStateStore, ControlPlane, str, str]:
    devices = MemoryDeviceStore()
    state = MemoryStateStore()
    reg = await register_device(devices, {"fcmToken": "tok-ctrl"})
    cp = (
        ControlPlane(devices, state, now=clock)
        if clock is not None
        else ControlPlane(devices, state)
    )
    return devices, state, cp, reg.device.id, reg.api_key


def test_all_43_command_validators_positive_and_negative() -> None:
    assert len(COMMAND_TYPES) == 43
    assert ALL_SCOPES == (
        "sms",
        "voice",
        "notifications",
        "signals",
        "ui",
        "screen",
        "data",
    )
    assert EVENT_TYPES == (
        "voice.call",
        "voice.health",
        "notifications.posted",
        "notifications.removed",
        "signals.status",
        "screen.session",
    )

    sms_id = str(uuid.uuid4())
    batch_id = str(uuid.uuid4())
    media_id = str(uuid.uuid4())

    # Valid case for EVERY SINGLE ONE of the 42 command types
    valid_commands: dict[str, tuple[dict[str, Any], str]] = {
        # sms (2)
        "sms.send": (
            {
                "smsId": sms_id,
                "smsBatchId": batch_id,
                "message": "Hello!",
                "recipients": ["+48123456789"],
                "simNumber": 1,
            },
            "sms",
        ),
        "mms.send": (
            {
                "smsId": sms_id,
                "smsBatchId": batch_id,
                "message": "",
                "subject": "Photo",
                "recipients": ["+48123456789"],
                "attachments": [
                    {
                        "id": media_id,
                        "contentType": "image/jpeg",
                        "name": "a.jpg",
                        "size": 42,
                    }
                ],
            },
            "sms",
        ),
        "sms.unseal": (
            {
                "enabled": True,
                "maxCount": 999999,
                "intervalMs": 1,
                "reboot": False,
            },
            "sms",
        ),
        # voice (6)
        "voice.preflight": ({}, "voice"),
        "voice.configure": (
            {
                "host": "sip.example.com",
                "port": 5061,
                "username": "ext_100",
                "password": "secret",
                "inboundNumber": "100",
                "simNumber": 2,
            },
            "voice",
        ),
        "voice.dial": (
            {"number": "+48123456789", "mode": "raw", "simNumber": 1},
            "voice",
        ),
        "voice.answer": ({"callId": "call-1", "mode": "raw"}, "voice"),
        "voice.hangup": ({"callId": "call-1"}, "voice"),
        "voice.dtmf": ({"callId": "call-1", "digit": "#"}, "voice"),
        # notifications (4)
        "notifications.list": (
            {"packageName": "com.example.chat", "includeOngoing": False, "limit": 25},
            "notifications",
        ),
        "notifications.dismiss": ({"key": "0|com.example|1"}, "notifications"),
        "notifications.action": (
            {
                "key": "0|com.example|1",
                "actionIndex": 0,
                "replyText": "Multi\nline\r\nreply",
            },
            "notifications",
        ),
        "notifications.configure": (
            {
                "allowPackages": ["com.example.chat"],
                "denyPackages": ["com.spam.app"],
                "includeOngoing": True,
                "maxTextLength": 500,
            },
            "notifications",
        ),
        # signals (3)
        "signals.status": ({}, "signals"),
        "signals.call_log": (
            {
                "since": 0,
                "until": 5000,
                "afterId": 10,
                "type": "missed",
                "number": "+48123456789",
                "limit": 50,
                "order": "desc",
            },
            "signals",
        ),
        "signals.sms_log": (
            {
                "since": 100,
                "until": 200,
                "afterId": 1,
                "box": "inbox",
                "address": "Bank",
                "limit": 20,
                "order": "asc",
                "maxBodyLength": 500,
            },
            "signals",
        ),
        # ui (10)
        "ui.tree": (
            {
                "format": "compact",
                "singleWindow": False,
                "includeInvisible": False,
                "includeOccluded": False,
                "maxDepth": 30,
                "maxNodes": 250,
                "packageName": "com.example.app",
            },
            "ui",
        ),
        "ui.find": (
            {"text": "🌍" * 512, "clickable": True, "limit": 10},
            "ui",
        ),
        "ui.tap": (
            {"snapshotId": "snap-1", "nodeId": 42, "longPress": True, "durationMs": 600},
            "ui",
        ),
        "ui.type": (
            {"hint": "Search", "text": "🌍" * 4000, "mode": "replace", "submit": True},
            "ui",
        ),
        "ui.scroll": (
            {
                "direction": "down",
                "findTextContains": "Settings",
                "steps": 10,
                "durationMs": 300,
                "settleMs": 400,
                "timeoutMs": 15000,
            },
            "ui",
        ),
        "ui.gesture": (
            {
                "strokes": [
                    {
                        "points": [{"x": 10, "y": 20}, {"x": 100, "y": 200}],
                        "startTimeMs": 0,
                        "durationMs": 500,
                    }
                ]
            },
            "ui",
        ),
        "ui.global": ({"action": "wake"}, "ui"),
        "ui.wait": (
            {"state": "idle", "timeoutMs": 5000, "quietPeriodMs": 500},
            "ui",
        ),
        "ui.screenshot": (
            {"format": "webp", "maxDimension": 1024, "quality": 70, "maxBytes": 72000},
            "ui",
        ),
        "ui.service": ({"enabled": False}, "ui"),
        # screen (2)
        "screen.start": (
            {
                "sessionId": "scr_Session_01",
                "codec": "h264",
                "maxSize": 1280,
                "maxFps": 30,
                "bitRate": 4_000_000,
                "control": True,
                "wake": True,
            },
            "screen",
        ),
        "screen.stop": ({"sessionId": "scr_Session_01"}, "screen"),
        # data (15)
        "data.contacts.list": (
            {"query": "Alice", "phone": "+48", "limit": 50, "offset": 0},
            "data",
        ),
        "data.contacts.upsert": (
            {
                "displayName": "Alice Smith",
                "phones": [{"number": "+48123456789", "type": "mobile"}],
                "emails": [{"address": "alice@example.com", "type": "work"}],
                "organization": {"company": "Anytech", "title": "Engineer"},
                "note": "VIP",
            },
            "data",
        ),
        "data.contacts.delete": ({"lookupKey": "0r1-2A4C"}, "data"),
        "data.clipboard.get": ({}, "data"),
        "data.clipboard.set": ({"text": "Copied 🌍"}, "data"),
        "data.files.list": (
            {"path": "/sdcard/Download", "limit": 100, "offset": 0},
            "data",
        ),
        "data.files.stat": ({"path": "/sdcard/Download/doc.pdf"}, "data"),
        "data.files.mkdir": ({"path": "/sdcard/Download/sub", "parents": True}, "data"),
        "data.files.delete": (
            {"path": "/sdcard/Download/sub", "recursive": True},
            "data",
        ),
        "data.files.pull": (
            {"path": "/sdcard/Download/doc.pdf", "streamId": "stream_0123456789abcdef"},
            "data",
        ),
        "data.files.push": (
            {
                "path": "/sdcard/Download/doc.pdf",
                "streamId": "stream_0123456789abcdef",
                "mode": "overwrite",
                "parents": True,
            },
            "data",
        ),
        "data.apps.list": (
            {"includeSystem": False, "query": "simp", "limit": 50, "offset": 0},
            "data",
        ),
        "data.apps.launch": ({"packageName": "com.example.app"}, "data"),
        "data.apps.install": (
            {
                "streamId": "stream_0123456789abcdef",
                "allowDowngrade": False,
                "grantRuntimePermissions": True,
            },
            "data",
        ),
        "data.apps.uninstall": (
            {"packageName": "com.example.app", "keepData": False},
            "data",
        ),
    }

    assert set(valid_commands.keys()) == COMMAND_TYPES
    for cmd_type, (params, expected_scope) in valid_commands.items():
        max_ttl = 86400000 if cmd_type in ("sms.send", "mms.send") else 300000
        resolved = validate_command(
            {
                "type": cmd_type,
                "params": params,
                "idempotencyKey": f"ok-{cmd_type}",
                "ttlMs": max_ttl,
            }
        )
        assert resolved == expected_scope
        assert scope_of(cmd_type) == expected_scope

    # Integral float normalization in canonical idempotency JSON matches JS/Firestore/Go (500.0 == 500).
    async def _check_float_idem() -> None:
        _, _, cp_float, dev_float, _ = await _make_fixture()
        r_int = await cp_float.submit(
            dev_float,
            {
                "type": "sms.unseal",
                "params": {"maxCount": 500, "intervalMs": 10},
                "idempotencyKey": "float-idem-1",
            },
        )
        r_flt = await cp_float.submit(
            dev_float,
            {
                "type": "sms.unseal",
                "params": {"maxCount": 500.0, "intervalMs": 10},
                "idempotencyKey": "float-idem-1",
            },
        )
        assert r_flt["id"] == r_int["id"]

    asyncio.run(_check_float_idem())

    # Negative rejection cases across edge cases:
    invalid_cases: list[dict[str, Any]] = [
        # Unknown type & bad idempotencyKey & bad TTL
        {"type": "unknown.cmd", "params": {}, "idempotencyKey": "k"},
        {"type": "signals.status", "params": {}, "idempotencyKey": ""},
        {"type": "signals.status", "params": {}, "idempotencyKey": "k" * 129},
        {"type": "signals.status", "params": {}, "idempotencyKey": "k", "ttlMs": 999},
        {"type": "signals.status", "params": {}, "idempotencyKey": "k", "ttlMs": 300001},
        {"type": "sms.unseal", "params": {}, "idempotencyKey": "k", "ttlMs": 300001},
        {"type": "sms.unseal", "params": {"enabled": False, "maxCount": 100}, "idempotencyKey": "k"},
        {"type": "sms.unseal", "params": {"enabled": False, "intervalMs": 1}, "idempotencyKey": "k"},
        {"type": "sms.unseal", "params": {"maxCount": True}, "idempotencyKey": "k"},
        {"type": "sms.unseal", "params": {"maxCount": 0}, "idempotencyKey": "k"},
        {"type": "sms.unseal", "params": {"intervalMs": 86400001}, "idempotencyKey": "k"},
        {"type": "sms.unseal", "params": {"reboot": None}, "idempotencyKey": "k"},
        {"type": "signals.status", "params": {}, "idempotencyKey": "k", "ttlMs": None},
        {"type": "signals.status", "params": {"extra": 1}, "idempotencyKey": "k"},
        # Boolean passed as integer (`isinstance(True, int)` trap in Python!)
        {"type": "notifications.list", "params": {"limit": True}, "idempotencyKey": "k"},
        {"type": "ui.tap", "params": {"x": True, "y": 10}, "idempotencyKey": "k"},
        {"type": "screen.start", "params": {"sessionId": "abcdefgh", "maxFps": True}, "idempotencyKey": "k"},
        # Explicit None/null on optional fields rejected with 400
        {"type": "ui.tree", "params": {"format": None}, "idempotencyKey": "k"},
        {"type": "ui.tree", "params": {"maxDepth": None}, "idempotencyKey": "k"},
        {"type": "screen.start", "params": {"sessionId": "abcdefgh", "codec": None}, "idempotencyKey": "k"},
        {"type": "data.contacts.list", "params": {"query": None}, "idempotencyKey": "k"},
        {"type": "data.files.mkdir", "params": {"path": "/sdcard/a", "parents": None}, "idempotencyKey": "k"},
        {"type": "data.apps.install", "params": {"streamId": "stream_0123456789abcdef", "allowDowngrade": None}, "idempotencyKey": "k"},
        # NUL and lone UTF-16 surrogates rejected
        {"type": "data.clipboard.set", "params": {"text": "abc\x00def"}, "idempotencyKey": "k"},
        {"type": "data.clipboard.set", "params": {"text": "abc\ud800def"}, "idempotencyKey": "k"},
        {"type": "data.clipboard.set", "params": {"text": "abc\udfffdef"}, "idempotencyKey": "k"},
        {"type": "ui.find", "params": {"text": "\ud800"}, "idempotencyKey": "k"},
        # Unicode code-point limit (513 emoji > 512)
        {"type": "ui.find", "params": {"text": "🌍" * 513}, "idempotencyKey": "k"},
        {"type": "ui.type", "params": {"text": "🌍" * 4001}, "idempotencyKey": "k"},
        # Protected root deletion guard (including lexical traversal!)
        {"type": "data.files.delete", "params": {"path": "/"}, "idempotencyKey": "k"},
        {"type": "data.files.delete", "params": {"path": "/sdcard/.."}, "idempotencyKey": "k"},
        {"type": "data.files.delete", "params": {"path": "/sdcard", "recursive": True}, "idempotencyKey": "k"},
        {"type": "data.files.delete", "params": {"path": "/storage/emulated/0", "recursive": True}, "idempotencyKey": "k"},
        {"type": "data.files.delete", "params": {"path": "/storage/emulated/0/Download/..", "recursive": True}, "idempotencyKey": "k"},
        {"type": "data.files.delete", "params": {"path": "/data", "recursive": True}, "idempotencyKey": "k"},
        # UI mutual exclusion
        {"type": "ui.tap", "params": {}, "idempotencyKey": "k"},
        {"type": "ui.tap", "params": {"x": 10, "y": 20, "text": "OK"}, "idempotencyKey": "k"},
        {"type": "ui.tap", "params": {"x": 10, "y": 20, "fallbackToGesture": True}, "idempotencyKey": "k"},
        {"type": "ui.tap", "params": {"text": "OK", "longPress": True, "doubleTap": True}, "idempotencyKey": "k"},
        {"type": "ui.type", "params": {"mode": "clear", "text": "nope"}, "idempotencyKey": "k"},
        {"type": "ui.type", "params": {"text": "nope", " snapshotId": "s"}, "idempotencyKey": "k"},
        {"type": "ui.wait", "params": {"state": "idle", "text": "OK"}, "idempotencyKey": "k"},
        {"type": "ui.wait", "params": {"state": "present"}, "idempotencyKey": "k"},
        {"type": "ui.gesture", "params": {"strokes": [{"points": [{"x": 1, "y": 1}], "startTimeMs": 6000, "durationMs": 10000}]}, "idempotencyKey": "k"},
        # Voice emergency / non-E164 / bad DTMF
        {"type": "voice.dial", "params": {"number": "911", "mode": "raw"}, "idempotencyKey": "k"},
        {"type": "voice.dial", "params": {"number": "112", "mode": "raw"}, "idempotencyKey": "k"},
        {"type": "voice.dtmf", "params": {"callId": "c1", "digit": "Z"}, "idempotencyKey": "k"},
        # Notifications duplicate packages
        {"type": "notifications.configure", "params": {"allowPackages": ["com.a", "com.a"]}, "idempotencyKey": "k"},
        # Strict app package name
        {"type": "data.apps.launch", "params": {"packageName": "singleword"}, "idempotencyKey": "k"},
        {"type": "data.apps.uninstall", "params": {"packageName": "com.1bad.pkg"}, "idempotencyKey": "k"},
        # 32 KiB UTF-8 byte limit on multi-byte CJK (< 32768 code points, > 32768 UTF-8 bytes!)
        {
            "type": "sms.send",
            "params": {
                "smsId": sms_id,
                "smsBatchId": batch_id,
                "message": "中" * 11000,
                "recipients": ["+48123456789"],
            },
            "idempotencyKey": "utf8-cjk-over",
        },
    ]

    for bad in invalid_cases:
        with pytest.raises(HttpError) as err:
            validate_command(bad)
        assert err.value.status == 400

    assert normalize_posix_path("/storage/emulated/0/Download/../..") == "/storage/emulated"


async def test_control_plane_reads_signatures_idempotency_events_and_enrollment() -> None:
    now_ms = 1_000_000
    devices, state, cp, dev_id, api_key = await _make_fixture(clock=lambda: now_ms)

    # Read-only view never writes back derived expiry
    writes = 0
    orig_tx = state.transact

    async def _counting_tx(key: str, fn: Any) -> Any:
        nonlocal writes
        writes += 1
        return await orig_tx(key, fn)

    state.transact = _counting_tx  # type: ignore[method-assign]

    cmd = await cp.submit(
        dev_id,
        {
            "type": "sms.send",
            "params": {
                "smsId": str(uuid.uuid4()),
                "smsBatchId": str(uuid.uuid4()),
                "message": "hi",
                "recipients": ["+48123456789"],
            },
            "idempotencyKey": "k-read",
            "ttlMs": 1000,
        },
    )
    writes = 0
    deliveries = await cp.pending(dev_id)
    assert len(deliveries) == 1
    decoded_env = verify_command_delivery(deliveries[0], hash_api_key(api_key))
    assert decoded_env["id"] == cmd["id"]
    with pytest.raises(ValueError):
        verify_command_delivery(deliveries[0], hash_api_key("sk_" + "a" * 32))

    now_ms += 1001
    assert await cp.pending(dev_id) == []
    assert (await cp.command(dev_id, cmd["id"]))["status"] == "expired"
    assert writes == 0

    # Durable idempotency: canonicalized key order matches; different params -> 409
    await cp.grant(dev_id, list(ALL_SCOPES))
    c1 = await cp.submit(
        dev_id,
        {
            "type": "ui.tap",
            "params": {"x": 10, "y": 20},
            "idempotencyKey": "idem-tap",
        },
    )
    c2 = await cp.submit(
        dev_id,
        {
            "type": "ui.tap",
            "params": {"y": 20, "x": 10},
            "idempotencyKey": "idem-tap",
        },
    )
    assert c1["id"] == c2["id"]
    with pytest.raises(HttpError) as conflict_err:
        await cp.submit(
            dev_id,
            {
                "type": "ui.tap",
                "params": {"x": 10, "y": 21},
                "idempotencyKey": "idem-tap",
            },
        )
    assert conflict_err.value.status == 409

    # Events: all 6 event types, case-insensitive UUID dedup, on_event once
    observed: list[dict[str, Any]] = []
    cp.on_event = lambda _d, ev: observed.append(ev)

    ev_id = str(uuid.uuid4()).upper()
    e1 = await cp.event(
        dev_id,
        {
            "id": ev_id,
            "type": "screen.session",
            "data": {"sessionId": "scr_12345678", "state": "active", "codec": "h264"},
        },
    )
    now_ms += 500
    e1_dup = await cp.event(
        dev_id,
        {
            "id": ev_id.lower(),
            "type": "screen.session",
            "data": {"sessionId": "scr_12345678", "state": "active", "codec": "h264"},
        },
    )
    assert e1["id"] == ev_id.lower()
    assert e1_dup == e1
    assert len(observed) == 1

    # All remaining 5 event types validate and increment shared sequence
    more_events = [
        ("voice.call", {"callId": "c1", "state": "ringing", "mode": "raw"}),
        ("voice.health", {"enabled": True, "status": "ready"}),
        (
            "notifications.posted",
            {"key": "0|com.a|1", "packageName": "com.a", "postTime": 10},
        ),
        (
            "notifications.removed",
            {"key": "0|com.a|1", "packageName": "com.a", "removedAt": 20, "reason": "click"},
        ),
        (
            "signals.status",
            {
                "collectedAt": 30,
                "reason": "battery",
                "battery": {"level": 80},
                "network": {"connected": True},
                "sims": [],
            },
        ),
    ]
    for ev_type, ev_data in more_events:
        await cp.event(dev_id, {"id": str(uuid.uuid4()), "type": ev_type, "data": ev_data})

    all_evs = await cp.events(dev_id)
    assert [e["sequence"] for e in all_evs] == [1, 2, 3, 4, 5, 6]
    assert len(observed) == 6
    filtered = await cp.events(dev_id, 0, "signals.status")
    assert [e["sequence"] for e in filtered] == [6]

    with pytest.raises(HttpError) as bad_filter:
        await cp.events(dev_id, 0, "signals.*")
    assert bad_filter.value.status == 400

    # One-use 15-min enrollment + setup_link RFC 3986 %20 encoding
    enr = await cp.enrollment(["sms", "data"], metadata={"tenant": "t1"})
    outcomes = await asyncio.gather(
        cp.consume_enrollment(enr["token"]),
        cp.consume_enrollment(enr["token"]),
        return_exceptions=True,
    )
    ok_outcomes = [o for o in outcomes if isinstance(o, dict)]
    err_outcomes = [o for o in outcomes if isinstance(o, HttpError)]
    assert len(ok_outcomes) == 1
    assert ok_outcomes[0]["metadata"] == {"tenant": "t1"}
    assert len(err_outcomes) == 1 and err_outcomes[0].status == 403

    enr2 = await cp.enrollment(["sms"])
    now_ms += 900_001
    with pytest.raises(HttpError) as exp_err:
        await cp.consume_enrollment(enr2["token"])
    assert exp_err.value.status == 403

    assert (
        setup_link(url="https://crm.example/api/v1/sender/", token="a+b c")
        == "simp://setup?url=https%3A%2F%2Fcrm.example%2Fapi%2Fv1%2Fsender%2F&token=a%2Bb%20c"
    )
    assert wake_message("fcm-tok") == {
        "token": "fcm-tok",
        "data": {"simpWake": "1"},
        "android": {"priority": "high"},
    }

    # Command transport idempotency
    transport = create_command_transport(cp)
    sms_payload = {
        "smsId": str(uuid.uuid4()),
        "smsBatchId": str(uuid.uuid4()),
        "message": "Durable hello",
        "recipients": ["+48123456789"],
    }
    fcm_msg = {"token": "t", "data": {"smsData": json.dumps(sms_payload)}}
    r1 = await transport.send_each([fcm_msg], dev_id)
    r2 = await transport.send_each([fcm_msg], dev_id)
    assert r1.success_count == 1
    assert r1.responses[0].message_id == r2.responses[0].message_id


async def test_compaction_preserves_events_and_newest_completed_command_and_429_guard() -> None:
    now_ms = 1_000_000
    _devices, state, cp, dev_id, _key = await _make_fixture(clock=lambda: now_ms)
    await cp.grant(dev_id, ["sms", "notifications", "ui"])

    # Store 10 notifications.posted events
    ev_ids: list[str] = []
    for i in range(10):
        ev = await cp.event(
            dev_id,
            {
                "id": str(uuid.uuid4()),
                "type": "notifications.posted",
                "data": {
                    "key": f"n-{i}",
                    "packageName": "com.chat",
                    "postTime": 1000 + i,
                    "title": f"Hello {i}",
                },
            },
        )
        ev_ids.append(ev["id"])

    # Complete 20 x 90 KB screenshots -> completed commands pruned <= 262144B BEFORE any event is evicted!
    shot_b64 = base64.b64encode(b"\x55" * 90_000).decode("ascii")
    newest_id = ""
    for i in range(20):
        now_ms += 10
        cmd = await cp.submit(
            dev_id,
            {
                "type": "ui.screenshot",
                "params": {"format": "webp", "maxBytes": 90000},
                "idempotencyKey": f"shot-{i}",
            },
        )
        newest_id = cmd["id"]
        await cp.complete(
            dev_id,
            {
                "commandId": newest_id,
                "status": "succeeded",
                "result": {"format": "webp", "byteLength": 90000, "data": shot_b64},
            },
        )

    retained_events = await cp.events(dev_id)
    assert [e["id"] for e in retained_events] == ev_ids
    newest_cmd = await cp.command(dev_id, newest_id)
    assert newest_cmd["status"] == "succeeded"
    assert newest_cmd["result"]["data"] == shot_b64

    # 105 simultaneously expiring commands never evict newest completed screenshot
    for i in range(105):
        await cp.submit(
            dev_id,
            {
                "type": "ui.tap",
                "params": {"x": i, "y": 10},
                "idempotencyKey": f"exp-tap-{i}",
                "ttlMs": 1000,
            },
        )
    now_ms += 2000
    await cp.submit(
        dev_id,
        {"type": "ui.tree", "params": {}, "idempotencyKey": "trigger-expire"},
    )
    still_there = await cp.command(dev_id, newest_id)
    assert still_there["status"] == "succeeded"

    # Pending queue saturation returns 429 before exceeding 900 KB state cap
    big_msg = "m" * 30_000
    hit_429 = False
    for i in range(40):
        try:
            await cp.submit(
                dev_id,
                {
                    "type": "sms.send",
                    "params": {
                        "smsId": str(uuid.uuid4()),
                        "smsBatchId": str(uuid.uuid4()),
                        "message": big_msg,
                        "recipients": ["+48123456789"],
                    },
                    "idempotencyKey": f"big-sms-{i}",
                    "ttlMs": 86400000,
                },
            )
        except HttpError as err:
            assert err.status == 429
            hit_429 = True
            break
    assert hit_429
    doc_len = await state.read(
        f"device:{dev_id}",
        lambda s: len(json.dumps(s, separators=(",", ":"), ensure_ascii=False).encode("utf-8")),
    )
    assert doc_len <= 900_000
