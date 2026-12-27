from __future__ import annotations

import asyncio
import base64
import binascii
from collections.abc import AsyncIterator, Awaitable, Callable, Mapping, Sequence
from contextlib import asynccontextmanager
import copy
import hashlib
import hmac
import inspect
import math
import os
import re
import time
from typing import Any, Literal, Union, cast
import urllib.parse
import uuid

from .abstractions import (
    UNSET,
    DeviceStore,
    SmsStore,
    StateStore,
    WebhookStore,
    _UnsetType,
)
from .auth import hash_api_key
from .devices import RegisterDeviceInput, register_device
from .domain import (
    MAX_SIM_NUMBER,
    Device,
    RegisteredDevice,
    canonical_id,
    compact_json_dumps,
    has_invalid_text,
    is_int,
    is_uuid,
    strict_json_loads,
    validate_json_value,
)
from .errors import (
    HttpError,
    IndeterminateDispatchError,
    bad_request,
    forbidden,
    not_found,
)
from .fcm import FcmErrorInfo, FcmSendResponse, FcmSingleResponse, SmsTransport, wake_message
from .mms import MAX_MMS_ATTACHMENTS, MAX_MMS_SUBJECT, is_attachment_metadata
from .webhooks import enqueue_device_event_webhook

ALL_SCOPES: tuple[str, ...] = (
    "sms",
    "voice",
    "notifications",
    "signals",
    "ui",
    "screen",
    "data",
)
CAPABILITY_SCOPES = ALL_SCOPES
Scope = Literal["sms", "voice", "notifications", "signals", "ui", "screen", "data"]

EVENT_TYPES: tuple[str, ...] = (
    "voice.call",
    "voice.health",
    "notifications.posted",
    "notifications.removed",
    "signals.status",
    "screen.session",
)
DeviceEventType = Literal[
    "voice.call",
    "voice.health",
    "notifications.posted",
    "notifications.removed",
    "signals.status",
    "screen.session",
]

COMMAND_TYPES: frozenset[str] = frozenset(
    {
        "sms.send",
        "mms.send",
        "sms.unseal",
        "voice.preflight",
        "voice.configure",
        "voice.dial",
        "voice.answer",
        "voice.hangup",
        "voice.dtmf",
        "notifications.list",
        "notifications.dismiss",
        "notifications.action",
        "notifications.configure",
        "signals.status",
        "signals.call_log",
        "signals.sms_log",
        "ui.tree",
        "ui.find",
        "ui.tap",
        "ui.type",
        "ui.scroll",
        "ui.gesture",
        "ui.global",
        "ui.wait",
        "ui.screenshot",
        "ui.service",
        "screen.start",
        "screen.stop",
        "data.contacts.list",
        "data.contacts.upsert",
        "data.contacts.delete",
        "data.clipboard.get",
        "data.clipboard.set",
        "data.files.list",
        "data.files.stat",
        "data.files.mkdir",
        "data.files.delete",
        "data.files.pull",
        "data.files.push",
        "data.apps.list",
        "data.apps.launch",
        "data.apps.install",
        "data.apps.uninstall",
    }
)

MAX_COMMAND_BYTES = 32768
MAX_RESULT_BYTES = 131072
MAX_HEALTH_BYTES = 16384
MAX_EVENT_BYTES = 8192
MAX_PENDING_BYTES = 700000
MAX_COMPLETED_COMMAND_BYTES = 262144
DISPATCHED_L1_SPILL_THRESHOLD = 200
DISPATCHED_SPILL_CHUNK = 150
DISPATCHED_MAX_SPILL_CHUNKS_PER_PASS = 30
DISPATCHED_PAGE_TTL_MS = 72 * 3600 * 1000
MAX_DISPATCHED_PAGES = 2000
DISPATCHED_L1_HARD_CAP = 4000
_MAX_DISPATCHED_SMS_IDS = DISPATCHED_L1_HARD_CAP
_EMERGENCY_DISPATCHED_PAGES = 500
_MAX_EVICTED_COMMANDS = 300
_EMERGENCY_EVICTED_COMMANDS = 100
_MAX_EXPIRED_SMS_BACKLOG = 2000
_EMERGENCY_EXPIRED_SMS_BACKLOG = 500
_STATE_SOFT_LIMIT_BYTES = 700000
MAX_SAFE_INT = 9007199254740991  # 2**53 - 1 (IEEE-754 / JS Number.MAX_SAFE_INTEGER)

SCREEN_SESSION_ID_RE = re.compile(r"\A[A-Za-z0-9_-]{8,64}\Z")
DATA_STREAM_ID_RE = re.compile(r"\A[A-Za-z0-9_-]{16,64}\Z")
ENROLLMENT_TOKEN_RE = re.compile(r"\A[A-Za-z0-9_-]{43,256}\Z")
DATA_APP_PACKAGE_RE = re.compile(
    r"\A[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+\Z"
)
PACKAGE_RE = re.compile(r"\A[a-zA-Z0-9._-]{1,256}\Z")
_E164_RE = re.compile(r"\A\+[1-9][0-9]{6,14}\Z")
_DTMF_RE = re.compile(r"\A[0-9*#A-D]\Z")
_SIP_HOST_RE = re.compile(r"\A[a-zA-Z0-9.-]+\Z")
_SIP_IDENTITY_RE = re.compile(r"\A[a-zA-Z0-9+_.-]+\Z")
_HEX_64_RE = re.compile(r"\A[a-f0-9]{64}\Z")
_BASE64URL_NOPAD_RE = re.compile(r"\A[A-Za-z0-9_-]+\Z")
_LONE_SURROGATE_RE = re.compile(r"[\ud800-\udfff]")
_CLEAN_BAD_RE = re.compile(r"[\r\n\x00]")
_JSON_SCHEMA_BLANK_RE = re.compile(
    r"\A[ \f\n\r\t\v\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]*\Z"
)

PROTECTED_DELETE_ROOTS: frozenset[str] = frozenset(
    {
        "/",
        "/data",
        "/system",
        "/vendor",
        "/proc",
        "/sys",
        "/dev",
        "/storage",
        "/sdcard",
        "/storage/emulated",
        "/storage/emulated/0",
    }
)

_SCOPE_SET = frozenset(ALL_SCOPES)
_EVENT_SET = frozenset(EVENT_TYPES)
_CONTACT_PHONE_TYPES = frozenset({"mobile", "home", "work", "main", "other"})
_CONTACT_EMAIL_TYPES = frozenset({"home", "work", "other"})
_DATA_FILE_PUSH_MODES = frozenset({"overwrite", "append", "create_new"})
_SCREEN_CODECS = frozenset({"h264", "h265"})
_SCREEN_SESSION_STATES = frozenset({"active", "ended", "failed"})
_CALL_LOG_TYPES = frozenset(
    {"incoming", "outgoing", "missed", "rejected", "blocked", "voicemail", "all"}
)
_SMS_LOG_BOXES = frozenset({"inbox", "sent", "draft", "outbox", "failed", "all"})
_NOTIFICATION_REMOVED_REASONS = frozenset(
    {
        "click",
        "cancel",
        "cancel_all",
        "app_cancel",
        "timeout",
        "listener_cancel",
        "other",
    }
)
_SIGNAL_STATUS_REASONS = frozenset(
    {"initial", "battery", "network", "sim", "periodic"}
)
_UI_TREE_FORMATS = frozenset({"compact", "text", "json"})
_UI_DIRECTIONS = frozenset({"up", "down", "left", "right"})
_UI_TYPE_MODES = frozenset({"replace", "append", "clear"})
_UI_WAIT_STATES = frozenset({"present", "gone", "idle"})
_UI_SCREENSHOT_FORMATS = frozenset({"webp", "jpeg"})
_UI_GLOBAL_ACTIONS = frozenset(
    {
        "back",
        "home",
        "recents",
        "notifications",
        "quick_settings",
        "power_dialog",
        "lock_screen",
        "dismiss_notification_shade",
        "toggle_split_screen",
        "wake",
    }
)

_UI_SELECTOR_TEXT_KEYS = (
    "text",
    "textContains",
    "description",
    "descriptionContains",
    "hint",
)
_UI_SELECTOR_CLEAN_KEYS = ("resourceId", "className")
_UI_SELECTOR_BOOL_KEYS = (
    "clickable",
    "editable",
    "scrollable",
    "focused",
    "checked",
    "enabled",
)
_UI_SELECTOR_KEYS: tuple[str, ...] = (
    *_UI_SELECTOR_TEXT_KEYS,
    *_UI_SELECTOR_CLEAN_KEYS,
    "packageName",
    *_UI_SELECTOR_BOOL_KEYS,
)
_UI_TYPE_SELECTOR_KEYS: tuple[str, ...] = tuple(
    k for k in _UI_SELECTOR_KEYS if k != "text"
)


def _is_plain_object(value: Any) -> bool:
    return isinstance(value, Mapping)


def require_object(value: Any) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise bad_request("Expected object")
    return value


def validate_scopes(value: Any) -> list[str]:
    if not isinstance(value, list) or any(
        not isinstance(v, str) or v not in _SCOPE_SET for v in value
    ):
        raise bad_request(
            "scopes must contain only sms, voice, notifications, signals, ui, screen, and/or data"
        )
    if len(set(value)) != len(value):
        raise bad_request("scopes must not repeat a scope")
    return list(value)


# Alias matching JS `scopes(...)`
scopes = validate_scopes


def scope_of(type_name: str) -> str | None:
    if not isinstance(type_name, str):
        return None
    if type_name.startswith("sms.") or type_name.startswith("mms."):
        return "sms"
    if type_name.startswith("voice."):
        return "voice"
    if type_name.startswith("notifications."):
        return "notifications"
    if type_name.startswith("signals."):
        return "signals"
    if type_name.startswith("ui."):
        return "ui"
    if type_name.startswith("screen."):
        return "screen"
    if type_name.startswith("data."):
        return "data"
    return None


def normalize_posix_path(raw_path: str) -> str:
    segments: list[str] = []
    for part in raw_path.split("/"):
        if not part or part == ".":
            continue
        if part == "..":
            if segments:
                segments.pop()
        else:
            segments.append(part)
    return "/" + "/".join(segments)


def _has_surrogate(text: str) -> bool:
    return bool(_LONE_SURROGATE_RE.search(text))


def _is_package_name(value: Any) -> bool:
    return (
        isinstance(value, str)
        and not _has_surrogate(value)
        and bool(PACKAGE_RE.fullmatch(value))
    )


def _is_clean_string(value: Any, min_len: int, max_len: int) -> bool:
    return (
        isinstance(value, str)
        and min_len <= len(value) <= max_len
        and not _has_surrogate(value)
        and not _CLEAN_BAD_RE.search(value)
    )


def _is_non_blank_json_schema(value: str) -> bool:
    return not _JSON_SCHEMA_BLANK_RE.fullmatch(value)


def _is_non_blank_clean_string(value: Any, max_len: int) -> bool:
    return _is_clean_string(value, 1, max_len) and _is_non_blank_json_schema(value)


def _is_no_nul_string(value: Any, min_len: int, max_len: int) -> bool:
    return (
        isinstance(value, str)
        and min_len <= len(value) <= max_len
        and "\x00" not in value
        and not _has_surrogate(value)
    )


def _is_data_single_line_non_blank(value: Any, min_len: int, max_len: int) -> bool:
    return (
        _is_no_nul_string(value, min_len, max_len)
        and "\r" not in value
        and "\n" not in value
        and _is_non_blank_json_schema(value)
    )


def _is_data_path(value: Any) -> bool:
    return _is_no_nul_string(value, 1, 4096) and str(value).startswith("/")


def _is_strict_app_package_name(value: Any) -> bool:
    return (
        isinstance(value, str)
        and len(value) <= 255
        and not _has_surrogate(value)
        and bool(DATA_APP_PACKAGE_RE.fullmatch(value))
    )


def _as_json_int(value: Any) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if abs(value) <= MAX_SAFE_INT else None
    if isinstance(value, float):
        if (
            math.isfinite(value)
            and value.is_integer()
            and abs(value) <= MAX_SAFE_INT
        ):
            return int(value)
        return None
    return None


def _is_non_neg_int(value: Any) -> bool:
    iv = _as_json_int(value)
    return iv is not None and 0 <= iv <= MAX_SAFE_INT


def _is_int_in_range(value: Any, min_val: int, max_val: int) -> bool:
    iv = _as_json_int(value)
    return iv is not None and min_val <= iv <= max_val


def _compact_json_bytes(value: Any) -> bytes:
    try:
        return compact_json_dumps(value).encode("utf-8")
    except (UnicodeEncodeError, TypeError, ValueError) as exc:
        raise bad_request("Payload contains invalid UTF-8 or JSON value") from exc


def _utf8_bytes(value: Any) -> int:
    return len(_compact_json_bytes(value))


def _allowed_keys(obj: Mapping[str, Any], keys: Sequence[str], label: str) -> None:
    allowed = set(keys)
    for key in obj.keys():
        if key not in allowed:
            raise bad_request(f"Unknown {label} parameter: {key}")


require_allowed_keys = _allowed_keys


def _has_ui_selector(
    p: Mapping[str, Any], keys: Sequence[str] = _UI_SELECTOR_KEYS
) -> bool:
    return any(key in p for key in keys)


def _validate_ui_selector(p: Mapping[str, Any], allow_text: bool = True) -> None:
    for key in _UI_SELECTOR_TEXT_KEYS:
        if not allow_text and key == "text":
            continue
        if key in p and not _is_no_nul_string(p[key], 1, 512):
            raise bad_request(f"Invalid {key}")
    for key in _UI_SELECTOR_CLEAN_KEYS:
        if key in p and not _is_non_blank_clean_string(p[key], 256):
            raise bad_request(f"Invalid {key}")
    if "packageName" in p and not _is_package_name(p["packageName"]):
        raise bad_request("Invalid packageName")
    for key in _UI_SELECTOR_BOOL_KEYS:
        if key in p and not isinstance(p[key], bool):
            raise bad_request(f"Invalid {key}")


def _has_ui_node_ref(p: Mapping[str, Any]) -> bool:
    has_snap = "snapshotId" in p
    has_node = "nodeId" in p
    if has_snap != has_node:
        raise bad_request("snapshotId and nodeId must be provided together")
    if not has_snap:
        return False
    if not _is_non_blank_clean_string(p["snapshotId"], 128):
        raise bad_request("Invalid snapshotId")
    if not _is_int_in_range(p["nodeId"], 1, 100000):
        raise bad_request("Invalid nodeId")
    return True


def _validate_log_window(p: Mapping[str, Any]) -> None:
    if "since" in p and not _is_non_neg_int(p["since"]):
        raise bad_request("Invalid since")
    if "until" in p and not _is_non_neg_int(p["until"]):
        raise bad_request("Invalid until")
    if "since" in p and "until" in p and p["since"] > p["until"]:
        raise bad_request("since must be <= until")
    if "afterId" in p and not _is_non_neg_int(p["afterId"]):
        raise bad_request("Invalid afterId")
    if "limit" in p and not _is_int_in_range(p["limit"], 1, 100):
        raise bad_request("Invalid limit")
    if "order" in p and p["order"] not in ("asc", "desc"):
        raise bad_request("Invalid order")


def validate_command(input: Mapping[str, Any]) -> str:
    """Validate all 43 SIMP v1 command types and return the resolved scope."""
    require_object(input)
    _allowed_keys(input, ("type", "params", "idempotencyKey", "ttlMs"), "command")
    p = require_object(input.get("params"))
    cmd_type = input.get("type")
    if not isinstance(cmd_type, str) or cmd_type not in COMMAND_TYPES:
        raise bad_request("Unknown command type")

    idem = input.get("idempotencyKey")
    if (
        not isinstance(idem, str)
        or len(idem) < 1
        or len(idem) > 128
        or has_invalid_text(idem)
    ):
        raise bad_request("idempotencyKey is required (1-128 characters)")

    scope = scope_of(cmd_type)
    assert scope is not None
    max_ttl = 86400000 if cmd_type in ("sms.send", "mms.send") else 300000
    if "ttlMs" in input and input["ttlMs"] is not None:
        ttl = input["ttlMs"]
        if not _is_int_in_range(ttl, 1000, max_ttl):
            raise bad_request("Invalid command TTL")
    elif "ttlMs" in input and input["ttlMs"] is None:
        raise bad_request("Invalid command TTL")

    def text_field(key: str, max_len: int = 256) -> None:
        if key not in p or not _is_clean_string(p[key], 1, max_len):
            raise bad_request(f"Invalid {key}")

    if "simNumber" in p:
        sim = p["simNumber"]
        if not _is_int_in_range(sim, 1, MAX_SIM_NUMBER):
            raise bad_request("Invalid SIM slot")

    # ── voice.* (6 commands) ───────────────────────────────────────────
    if cmd_type == "voice.preflight":
        _allowed_keys(p, (), cmd_type)
    elif cmd_type == "voice.dial":
        _allowed_keys(p, ("number", "mode", "sipTarget", "simNumber"), cmd_type)
        text_field("number", 16)
        if not _E164_RE.fullmatch(p["number"]):
            raise bad_request("Use an international phone number")
        if p.get("mode") not in ("sip", "raw"):
            raise bad_request("mode must be sip or raw")
        if "sipTarget" in p:
            text_field("sipTarget", 128)
    elif cmd_type == "voice.answer":
        _allowed_keys(p, ("callId", "mode"), cmd_type)
        if not _is_non_blank_clean_string(p.get("callId"), 128):
            raise bad_request("Invalid callId")
        if p.get("mode") != "raw":
            raise bad_request("Explicit answers use raw mode")
    elif cmd_type == "voice.hangup":
        _allowed_keys(p, ("callId",), cmd_type)
        if not _is_non_blank_clean_string(p.get("callId"), 128):
            raise bad_request("Invalid callId")
    elif cmd_type == "voice.dtmf":
        _allowed_keys(p, ("callId", "digit"), cmd_type)
        if not _is_non_blank_clean_string(p.get("callId"), 128):
            raise bad_request("Invalid callId")
        digit = p.get("digit")
        if not isinstance(digit, str) or not _DTMF_RE.fullmatch(digit):
            raise bad_request("Invalid DTMF digit")
    elif cmd_type == "voice.configure":
        _allowed_keys(
            p,
            ("host", "port", "username", "password", "inboundNumber", "simNumber"),
            cmd_type,
        )
        for key in ("host", "username", "password", "inboundNumber"):
            text_field(key)
        if not _SIP_HOST_RE.fullmatch(p["host"]):
            raise bad_request("Invalid SIP host")
        if not _SIP_IDENTITY_RE.fullmatch(
            p["username"]
        ) or not _SIP_IDENTITY_RE.fullmatch(p["inboundNumber"]):
            raise bad_request("Invalid SIP identity")
        if "port" in p and not _is_int_in_range(p["port"], 1, 65535):
            raise bad_request("Invalid SIP port")

    # ── sms.send / mms.send (2 commands) ───────────────────────────────
    elif cmd_type == "sms.send":
        _allowed_keys(
            p,
            ("smsId", "smsBatchId", "message", "recipients", "simNumber"),
            cmd_type,
        )
        rcpts = p.get("recipients")
        msg = p.get("message")
        if (
            not is_uuid(p.get("smsId"))
            or not is_uuid(p.get("smsBatchId"))
            or not isinstance(msg, str)
            or not msg
            or has_invalid_text(msg)
            or not isinstance(rcpts, list)
            or len(rcpts) != 1
            or not isinstance(rcpts[0], str)
            or not rcpts[0]
            or not _is_non_blank_json_schema(rcpts[0])
            or has_invalid_text(rcpts[0])
        ):
            raise bad_request("Invalid SMS command")
    elif cmd_type == "mms.send":
        _allowed_keys(
            p,
            (
                "smsId",
                "smsBatchId",
                "message",
                "recipients",
                "subject",
                "attachments",
                "simNumber",
            ),
            cmd_type,
        )
        rcpts = p.get("recipients")
        msg = p.get("message")
        atts = p.get("attachments")
        subj_ok = True
        if "subject" in p and p["subject"] is not None:
            subj = p["subject"]
            if (
                not isinstance(subj, str)
                or not subj
                or has_invalid_text(subj)
                or len(subj) > MAX_MMS_SUBJECT
            ):
                subj_ok = False
        elif "subject" in p and p["subject"] is None:
            subj_ok = False
        if (
            not is_uuid(p.get("smsId"))
            or not is_uuid(p.get("smsBatchId"))
            or not isinstance(msg, str)
            or has_invalid_text(msg)
            or not isinstance(rcpts, list)
            or len(rcpts) != 1
            or not isinstance(rcpts[0], str)
            or not rcpts[0]
            or not _is_non_blank_json_schema(rcpts[0])
            or has_invalid_text(rcpts[0])
            or not subj_ok
            or not isinstance(atts, list)
            or len(atts) == 0
            or len(atts) > MAX_MMS_ATTACHMENTS
            or not all(is_attachment_metadata(a) for a in atts)
        ):
            raise bad_request("Invalid MMS command")
    elif cmd_type == "sms.unseal":
        _allowed_keys(p, ("enabled", "maxCount", "intervalMs", "reboot"), cmd_type)
        if "enabled" in p and not isinstance(p["enabled"], bool):
            raise bad_request("Invalid enabled")
        if "maxCount" in p and not _is_int_in_range(p["maxCount"], 1, 2147483647):
            raise bad_request("Invalid maxCount")
        if "intervalMs" in p and not _is_int_in_range(p["intervalMs"], 1, 86400000):
            raise bad_request("Invalid intervalMs")
        if "reboot" in p and not isinstance(p["reboot"], bool):
            raise bad_request("Invalid reboot")
        if p.get("enabled") is False and ("maxCount" in p or "intervalMs" in p):
            raise bad_request(
                "maxCount and intervalMs must be omitted when enabled is false"
            )

    # ── notifications.* (4 commands) ───────────────────────────────────
    elif cmd_type == "notifications.list":
        _allowed_keys(p, ("packageName", "includeOngoing", "limit"), cmd_type)
        if "packageName" in p and not _is_package_name(p["packageName"]):
            raise bad_request("Invalid packageName")
        if "includeOngoing" in p and not isinstance(p["includeOngoing"], bool):
            raise bad_request("Invalid includeOngoing")
        if "limit" in p and not _is_int_in_range(p["limit"], 1, 100):
            raise bad_request("Invalid limit")
    elif cmd_type == "notifications.dismiss":
        _allowed_keys(p, ("key",), cmd_type)
        if not _is_non_blank_clean_string(p.get("key"), 512):
            raise bad_request("Invalid key")
    elif cmd_type == "notifications.action":
        _allowed_keys(p, ("key", "actionIndex", "replyText"), cmd_type)
        if not _is_non_blank_clean_string(p.get("key"), 512):
            raise bad_request("Invalid key")
        if not _is_int_in_range(p.get("actionIndex"), 0, 19):
            raise bad_request("Invalid actionIndex")
        if "replyText" in p:
            rt = p["replyText"]
            if (
                not isinstance(rt, str)
                or len(rt) < 1
                or len(rt) > 2000
                or not _is_non_blank_json_schema(rt)
                or "\x00" in rt
                or _has_surrogate(rt)
            ):
                raise bad_request("Invalid replyText")
    elif cmd_type == "notifications.configure":
        _allowed_keys(
            p,
            ("allowPackages", "denyPackages", "includeOngoing", "maxTextLength"),
            cmd_type,
        )
        if not any(
            k in p
            for k in (
                "allowPackages",
                "denyPackages",
                "includeOngoing",
                "maxTextLength",
            )
        ):
            raise bad_request("notifications.configure requires at least one setting")
        for field_name in ("allowPackages", "denyPackages"):
            if field_name in p:
                pkgs = p[field_name]
                if (
                    not isinstance(pkgs, list)
                    or len(pkgs) > 100
                    or not all(_is_package_name(x) for x in pkgs)
                ):
                    raise bad_request(f"Invalid {field_name}")
                if len(set(pkgs)) != len(pkgs):
                    raise bad_request(f"Duplicate package name in {field_name}")
        if "includeOngoing" in p and not isinstance(p["includeOngoing"], bool):
            raise bad_request("Invalid includeOngoing")
        if "maxTextLength" in p and not _is_int_in_range(
            p["maxTextLength"], 64, 2000
        ):
            raise bad_request("Invalid maxTextLength")

    # ── signals.* (3 commands) ─────────────────────────────────────────
    elif cmd_type == "signals.status":
        _allowed_keys(p, (), cmd_type)
    elif cmd_type == "signals.call_log":
        _allowed_keys(
            p,
            ("since", "until", "afterId", "type", "number", "limit", "order"),
            cmd_type,
        )
        _validate_log_window(p)
        if "type" in p and (
            not isinstance(p["type"], str) or p["type"] not in _CALL_LOG_TYPES
        ):
            raise bad_request("Invalid call log type")
        if "number" in p and not _is_clean_string(p["number"], 1, 64):
            raise bad_request("Invalid number")
    elif cmd_type == "signals.sms_log":
        _allowed_keys(
            p,
            (
                "since",
                "until",
                "afterId",
                "box",
                "address",
                "limit",
                "order",
                "maxBodyLength",
            ),
            cmd_type,
        )
        _validate_log_window(p)
        if "box" in p and (
            not isinstance(p["box"], str) or p["box"] not in _SMS_LOG_BOXES
        ):
            raise bad_request("Invalid SMS log box")
        if "address" in p and not _is_clean_string(p["address"], 1, 64):
            raise bad_request("Invalid address")
        if "maxBodyLength" in p and not _is_int_in_range(
            p["maxBodyLength"], 0, 2000
        ):
            raise bad_request("Invalid maxBodyLength")

    # ── ui.* (10 commands) ─────────────────────────────────────────────
    elif cmd_type == "ui.tree":
        _allowed_keys(
            p,
            (
                "format",
                "singleWindow",
                "includeInvisible",
                "includeOccluded",
                "maxDepth",
                "maxNodes",
                "packageName",
            ),
            cmd_type,
        )
        if "format" in p and (
            not isinstance(p["format"], str) or p["format"] not in _UI_TREE_FORMATS
        ):
            raise bad_request("Invalid format")
        for bkey in ("singleWindow", "includeInvisible", "includeOccluded"):
            if bkey in p and not isinstance(p[bkey], bool):
                raise bad_request(f"Invalid {bkey}")
        if "maxDepth" in p and not _is_int_in_range(p["maxDepth"], 1, 50):
            raise bad_request("Invalid maxDepth")
        if "maxNodes" in p and not _is_int_in_range(p["maxNodes"], 1, 500):
            raise bad_request("Invalid maxNodes")
        if "packageName" in p and not _is_package_name(p["packageName"]):
            raise bad_request("Invalid packageName")
    elif cmd_type == "ui.find":
        _allowed_keys(
            p,
            (
                *_UI_SELECTOR_KEYS,
                "singleWindow",
                "includeInvisible",
                "includeOccluded",
                "limit",
            ),
            cmd_type,
        )
        _validate_ui_selector(p)
        if not _has_ui_selector(p):
            raise bad_request("ui.find requires at least one selector field")
        for bkey in ("singleWindow", "includeInvisible", "includeOccluded"):
            if bkey in p and not isinstance(p[bkey], bool):
                raise bad_request(f"Invalid {bkey}")
        if "limit" in p and not _is_int_in_range(p["limit"], 1, 100):
            raise bad_request("Invalid limit")
    elif cmd_type == "ui.tap":
        _allowed_keys(
            p,
            (
                "snapshotId",
                "nodeId",
                *_UI_SELECTOR_KEYS,
                "index",
                "x",
                "y",
                "longPress",
                "doubleTap",
                "durationMs",
                "fallbackToGesture",
            ),
            cmd_type,
        )
        node_ref = _has_ui_node_ref(p)
        has_x = "x" in p
        has_y = "y" in p
        if has_x != has_y:
            raise bad_request("x and y must be provided together")
        coords = has_x
        if coords and (
            not _is_int_in_range(p["x"], 0, 32767)
            or not _is_int_in_range(p["y"], 0, 32767)
        ):
            raise bad_request("Invalid coordinates")
        _validate_ui_selector(p)
        selector = _has_ui_selector(p)
        modes = int(node_ref) + int(coords) + int(selector)
        if modes != 1:
            raise bad_request(
                "ui.tap requires exactly one of snapshotId+nodeId, x+y, or selector"
            )
        if "index" in p:
            if not selector:
                raise bad_request("index requires a selector")
            if not _is_int_in_range(p["index"], 0, 499):
                raise bad_request("Invalid index")
        if "longPress" in p and not isinstance(p["longPress"], bool):
            raise bad_request("Invalid longPress")
        if "doubleTap" in p and not isinstance(p["doubleTap"], bool):
            raise bad_request("Invalid doubleTap")
        if p.get("longPress") is True and p.get("doubleTap") is True:
            raise bad_request("longPress and doubleTap cannot both be true")
        if "durationMs" in p:
            if p.get("doubleTap") is True:
                raise bad_request("durationMs cannot be used with doubleTap")
            min_dur = 400 if p.get("longPress") is True else 1
            if not _is_int_in_range(p["durationMs"], min_dur, 10000):
                raise bad_request("Invalid durationMs")
        if "fallbackToGesture" in p:
            if not isinstance(p["fallbackToGesture"], bool):
                raise bad_request("Invalid fallbackToGesture")
            if coords:
                raise bad_request("fallbackToGesture cannot be used with coordinates")
    elif cmd_type == "ui.type":
        _allowed_keys(
            p,
            (
                "snapshotId",
                "nodeId",
                *_UI_TYPE_SELECTOR_KEYS,
                "index",
                "text",
                "mode",
                "submit",
            ),
            cmd_type,
        )
        node_ref = _has_ui_node_ref(p)
        _validate_ui_selector(p, allow_text=False)
        selector = _has_ui_selector(p, _UI_TYPE_SELECTOR_KEYS)
        if node_ref and selector:
            raise bad_request(
                "ui.type cannot combine snapshotId+nodeId with selector fields"
            )
        if "index" in p:
            if not selector:
                raise bad_request("index requires a selector")
            if not _is_int_in_range(p["index"], 0, 499):
                raise bad_request("Invalid index")
        if "mode" in p and (
            not isinstance(p["mode"], str) or p["mode"] not in _UI_TYPE_MODES
        ):
            raise bad_request("Invalid mode")
        mode = p["mode"] if "mode" in p else "replace"
        if mode == "clear":
            if "text" in p:
                raise bad_request("text must be omitted when mode is clear")
        else:
            min_len = 1 if mode == "append" else 0
            if "text" not in p or not _is_no_nul_string(p["text"], min_len, 4000):
                raise bad_request("Invalid text")
        if "submit" in p and not isinstance(p["submit"], bool):
            raise bad_request("Invalid submit")
    elif cmd_type == "ui.scroll":
        _allowed_keys(
            p,
            (
                "direction",
                "snapshotId",
                "nodeId",
                "steps",
                "durationMs",
                "settleMs",
                "timeoutMs",
                "findTextContains",
                "findDescriptionContains",
                "findResourceId",
            ),
            cmd_type,
        )
        if (
            not isinstance(p.get("direction"), str)
            or p["direction"] not in _UI_DIRECTIONS
        ):
            raise bad_request("Invalid direction")
        _has_ui_node_ref(p)
        if "findTextContains" in p and not _is_no_nul_string(
            p["findTextContains"], 1, 512
        ):
            raise bad_request("Invalid findTextContains")
        if "findDescriptionContains" in p and not _is_no_nul_string(
            p["findDescriptionContains"], 1, 512
        ):
            raise bad_request("Invalid findDescriptionContains")
        if "findResourceId" in p and not _is_non_blank_clean_string(
            p["findResourceId"], 256
        ):
            raise bad_request("Invalid findResourceId")
        if "steps" in p and not _is_int_in_range(p["steps"], 1, 20):
            raise bad_request("Invalid steps")
        if "durationMs" in p and not _is_int_in_range(p["durationMs"], 100, 2000):
            raise bad_request("Invalid durationMs")
        if "settleMs" in p and not _is_int_in_range(p["settleMs"], 100, 2000):
            raise bad_request("Invalid settleMs")
        if "timeoutMs" in p and not _is_int_in_range(p["timeoutMs"], 1000, 30000):
            raise bad_request("Invalid timeoutMs")
    elif cmd_type == "ui.gesture":
        _allowed_keys(p, ("strokes",), cmd_type)
        strokes = p.get("strokes")
        if not isinstance(strokes, list) or not (1 <= len(strokes) <= 10):
            raise bad_request("Invalid strokes")
        for stroke in strokes:
            if not _is_plain_object(stroke):
                raise bad_request("Invalid stroke")
            _allowed_keys(
                stroke, ("points", "startTimeMs", "durationMs"), "ui.gesture stroke"
            )
            pts = stroke.get("points")
            if not isinstance(pts, list) or not (1 <= len(pts) <= 64):
                raise bad_request("Invalid stroke points")
            for pt in pts:
                if not _is_plain_object(pt):
                    raise bad_request("Invalid stroke point")
                _allowed_keys(pt, ("x", "y"), "ui.gesture point")
                if not _is_int_in_range(pt.get("x"), 0, 32767) or not _is_int_in_range(
                    pt.get("y"), 0, 32767
                ):
                    raise bad_request("Invalid stroke point coordinates")
            if "startTimeMs" in stroke and not _is_int_in_range(
                stroke["startTimeMs"], 0, 10000
            ):
                raise bad_request("Invalid startTimeMs")
            start_ms = stroke["startTimeMs"] if "startTimeMs" in stroke else 0
            if not _is_int_in_range(stroke.get("durationMs"), 1, 10000):
                raise bad_request("Invalid durationMs")
            if start_ms + stroke["durationMs"] > 15000:
                raise bad_request("Gesture duration exceeds 15000 ms")
    elif cmd_type == "ui.global":
        _allowed_keys(p, ("action",), cmd_type)
        if (
            not isinstance(p.get("action"), str)
            or p["action"] not in _UI_GLOBAL_ACTIONS
        ):
            raise bad_request("Invalid global action")
    elif cmd_type == "ui.wait":
        _allowed_keys(
            p,
            (
                "state",
                *_UI_SELECTOR_KEYS,
                "timeoutMs",
                "pollIntervalMs",
                "quietPeriodMs",
            ),
            cmd_type,
        )
        if "state" in p and (
            not isinstance(p["state"], str) or p["state"] not in _UI_WAIT_STATES
        ):
            raise bad_request("Invalid state")
        state = p["state"] if "state" in p else "present"
        _validate_ui_selector(p)
        selector = _has_ui_selector(p)
        if "timeoutMs" in p and not _is_int_in_range(p["timeoutMs"], 100, 30000):
            raise bad_request("Invalid timeoutMs")
        timeout_ms = p["timeoutMs"] if "timeoutMs" in p else 5000
        if state == "idle":
            if selector:
                raise bad_request("Selector fields cannot be used when state is idle")
            if "pollIntervalMs" in p:
                raise bad_request("pollIntervalMs cannot be used when state is idle")
            if "quietPeriodMs" in p and not _is_int_in_range(
                p["quietPeriodMs"], 100, 5000
            ):
                raise bad_request("Invalid quietPeriodMs")
            quiet_ms = p["quietPeriodMs"] if "quietPeriodMs" in p else 500
            if quiet_ms > timeout_ms:
                raise bad_request("quietPeriodMs must be <= timeoutMs")
        else:
            if not selector:
                raise bad_request("ui.wait requires at least one selector field")
            if "quietPeriodMs" in p:
                raise bad_request("quietPeriodMs can only be used when state is idle")
            if "pollIntervalMs" in p and not _is_int_in_range(
                p["pollIntervalMs"], 100, 2000
            ):
                raise bad_request("Invalid pollIntervalMs")
    elif cmd_type == "ui.screenshot":
        _allowed_keys(p, ("format", "maxDimension", "quality", "maxBytes"), cmd_type)
        if "format" in p and (
            not isinstance(p["format"], str)
            or p["format"] not in _UI_SCREENSHOT_FORMATS
        ):
            raise bad_request("Invalid format")
        if "maxDimension" in p and not _is_int_in_range(
            p["maxDimension"], 160, 2048
        ):
            raise bad_request("Invalid maxDimension")
        if "quality" in p and not _is_int_in_range(p["quality"], 10, 95):
            raise bad_request("Invalid quality")
        if "maxBytes" in p and not _is_int_in_range(p["maxBytes"], 4096, 90000):
            raise bad_request("Invalid maxBytes")
    elif cmd_type == "ui.service":
        _allowed_keys(p, ("enabled",), cmd_type)
        if not isinstance(p.get("enabled"), bool):
            raise bad_request("Invalid enabled")

    # ── screen.* (2 commands) ──────────────────────────────────────────
    elif cmd_type == "screen.start":
        _allowed_keys(
            p,
            ("sessionId", "codec", "maxSize", "maxFps", "bitRate", "control", "wake"),
            cmd_type,
        )
        sid = p.get("sessionId")
        if not isinstance(sid, str) or not SCREEN_SESSION_ID_RE.fullmatch(sid):
            raise bad_request("Invalid sessionId")
        if "codec" in p and (
            not isinstance(p["codec"], str) or p["codec"] not in _SCREEN_CODECS
        ):
            raise bad_request("Invalid codec")
        if "maxSize" in p and not _is_int_in_range(p["maxSize"], 240, 4096):
            raise bad_request("Invalid maxSize")
        if "maxFps" in p and not _is_int_in_range(p["maxFps"], 1, 120):
            raise bad_request("Invalid maxFps")
        if "bitRate" in p and not _is_int_in_range(p["bitRate"], 100000, 50000000):
            raise bad_request("Invalid bitRate")
        if "control" in p and not isinstance(p["control"], bool):
            raise bad_request("Invalid control")
        if "wake" in p and not isinstance(p["wake"], bool):
            raise bad_request("Invalid wake")
    elif cmd_type == "screen.stop":
        _allowed_keys(p, ("sessionId",), cmd_type)
        sid = p.get("sessionId")
        if not isinstance(sid, str) or not SCREEN_SESSION_ID_RE.fullmatch(sid):
            raise bad_request("Invalid sessionId")

    # ── data.* (15 commands) ───────────────────────────────────────────
    elif cmd_type == "data.contacts.list":
        _allowed_keys(p, ("query", "phone", "limit", "offset"), cmd_type)
        if "query" in p and not _is_no_nul_string(p["query"], 1, 200):
            raise bad_request("Invalid query")
        if "phone" in p and not _is_no_nul_string(p["phone"], 1, 64):
            raise bad_request("Invalid phone")
        if "limit" in p and not _is_int_in_range(p["limit"], 1, 200):
            raise bad_request("Invalid limit")
        if "offset" in p and not _is_int_in_range(p["offset"], 0, 10000):
            raise bad_request("Invalid offset")
    elif cmd_type == "data.contacts.upsert":
        _allowed_keys(
            p,
            ("lookupKey", "displayName", "phones", "emails", "organization", "note"),
            cmd_type,
        )
        if "lookupKey" in p and not _is_data_single_line_non_blank(
            p["lookupKey"], 1, 256
        ):
            raise bad_request("Invalid lookupKey")
        dn = p.get("displayName")
        if not _is_no_nul_string(dn, 1, 200) or not _is_non_blank_json_schema(str(dn)):
            raise bad_request("Invalid displayName")
        if "phones" in p:
            phones = p["phones"]
            if not isinstance(phones, list) or len(phones) > 20:
                raise bad_request("Invalid phones")
            for item in phones:
                if not _is_plain_object(item):
                    raise bad_request("Invalid phone entry")
                _allowed_keys(
                    item, ("number", "type", "label"), "data.contacts.upsert phone"
                )
                if not _is_data_single_line_non_blank(item.get("number"), 1, 64):
                    raise bad_request("Invalid phone number")
                if "type" in item and (
                    not isinstance(item["type"], str)
                    or item["type"] not in _CONTACT_PHONE_TYPES
                ):
                    raise bad_request("Invalid phone type")
                if "label" in item and not _is_no_nul_string(item["label"], 1, 64):
                    raise bad_request("Invalid phone label")
        if "emails" in p:
            emails = p["emails"]
            if not isinstance(emails, list) or len(emails) > 20:
                raise bad_request("Invalid emails")
            for item in emails:
                if not _is_plain_object(item):
                    raise bad_request("Invalid email entry")
                _allowed_keys(
                    item, ("address", "type", "label"), "data.contacts.upsert email"
                )
                if not _is_data_single_line_non_blank(item.get("address"), 1, 254):
                    raise bad_request("Invalid email address")
                if "type" in item and (
                    not isinstance(item["type"], str)
                    or item["type"] not in _CONTACT_EMAIL_TYPES
                ):
                    raise bad_request("Invalid email type")
                if "label" in item and not _is_no_nul_string(item["label"], 1, 64):
                    raise bad_request("Invalid email label")
        if "organization" in p:
            org = p["organization"]
            if not _is_plain_object(org):
                raise bad_request("Invalid organization")
            _allowed_keys(
                org, ("company", "title"), "data.contacts.upsert organization"
            )
            if "company" in org and not _is_no_nul_string(org["company"], 1, 200):
                raise bad_request("Invalid organization company")
            if "title" in org and not _is_no_nul_string(org["title"], 1, 200):
                raise bad_request("Invalid organization title")
        if "note" in p and not _is_no_nul_string(p["note"], 0, 2000):
            raise bad_request("Invalid note")
    elif cmd_type == "data.contacts.delete":
        _allowed_keys(p, ("lookupKey",), cmd_type)
        if not _is_data_single_line_non_blank(p.get("lookupKey"), 1, 256):
            raise bad_request("Invalid lookupKey")
    elif cmd_type == "data.clipboard.get":
        _allowed_keys(p, (), cmd_type)
    elif cmd_type == "data.clipboard.set":
        _allowed_keys(p, ("text",), cmd_type)
        if "text" not in p or not _is_no_nul_string(p["text"], 0, 32000):
            raise bad_request("Invalid text")
    elif cmd_type == "data.files.list":
        _allowed_keys(p, ("path", "limit", "offset"), cmd_type)
        if not _is_data_path(p.get("path")):
            raise bad_request("Invalid path")
        if "limit" in p and not _is_int_in_range(p["limit"], 1, 500):
            raise bad_request("Invalid limit")
        if "offset" in p and not _is_int_in_range(p["offset"], 0, 50000):
            raise bad_request("Invalid offset")
    elif cmd_type == "data.files.stat":
        _allowed_keys(p, ("path",), cmd_type)
        if not _is_data_path(p.get("path")):
            raise bad_request("Invalid path")
    elif cmd_type == "data.files.mkdir":
        _allowed_keys(p, ("path", "parents"), cmd_type)
        if not _is_data_path(p.get("path")):
            raise bad_request("Invalid path")
        if "parents" in p and not isinstance(p["parents"], bool):
            raise bad_request("Invalid parents")
    elif cmd_type == "data.files.delete":
        _allowed_keys(p, ("path", "recursive"), cmd_type)
        if not _is_data_path(p.get("path")):
            raise bad_request("Invalid path")
        if "recursive" in p and not isinstance(p["recursive"], bool):
            raise bad_request("Invalid recursive")
        normalized = normalize_posix_path(p["path"])
        if normalized == "/" or (
            p.get("recursive") is True and normalized in PROTECTED_DELETE_ROOTS
        ):
            raise bad_request("Refusing to delete protected root path")
    elif cmd_type == "data.files.pull":
        _allowed_keys(p, ("path", "streamId"), cmd_type)
        if not _is_data_path(p.get("path")):
            raise bad_request("Invalid path")
        sid = p.get("streamId")
        if not isinstance(sid, str) or not DATA_STREAM_ID_RE.fullmatch(sid):
            raise bad_request("Invalid streamId")
    elif cmd_type == "data.files.push":
        _allowed_keys(p, ("path", "streamId", "mode", "parents"), cmd_type)
        if not _is_data_path(p.get("path")):
            raise bad_request("Invalid path")
        sid = p.get("streamId")
        if not isinstance(sid, str) or not DATA_STREAM_ID_RE.fullmatch(sid):
            raise bad_request("Invalid streamId")
        if "mode" in p and (
            not isinstance(p["mode"], str) or p["mode"] not in _DATA_FILE_PUSH_MODES
        ):
            raise bad_request("Invalid mode")
        if "parents" in p and not isinstance(p["parents"], bool):
            raise bad_request("Invalid parents")
    elif cmd_type == "data.apps.list":
        _allowed_keys(p, ("includeSystem", "query", "limit", "offset"), cmd_type)
        if "includeSystem" in p and not isinstance(p["includeSystem"], bool):
            raise bad_request("Invalid includeSystem")
        if "query" in p and not _is_no_nul_string(p["query"], 1, 200):
            raise bad_request("Invalid query")
        if "limit" in p and not _is_int_in_range(p["limit"], 1, 500):
            raise bad_request("Invalid limit")
        if "offset" in p and not _is_int_in_range(p["offset"], 0, 10000):
            raise bad_request("Invalid offset")
    elif cmd_type == "data.apps.launch":
        _allowed_keys(p, ("packageName",), cmd_type)
        if not _is_strict_app_package_name(p.get("packageName")):
            raise bad_request("Invalid packageName")
    elif cmd_type == "data.apps.install":
        _allowed_keys(
            p, ("streamId", "allowDowngrade", "grantRuntimePermissions"), cmd_type
        )
        sid = p.get("streamId")
        if not isinstance(sid, str) or not DATA_STREAM_ID_RE.fullmatch(sid):
            raise bad_request("Invalid streamId")
        if "allowDowngrade" in p and not isinstance(p["allowDowngrade"], bool):
            raise bad_request("Invalid allowDowngrade")
        if "grantRuntimePermissions" in p and not isinstance(
            p["grantRuntimePermissions"], bool
        ):
            raise bad_request("Invalid grantRuntimePermissions")
    elif cmd_type == "data.apps.uninstall":
        _allowed_keys(p, ("packageName", "keepData"), cmd_type)
        if not _is_strict_app_package_name(p.get("packageName")):
            raise bad_request("Invalid packageName")
        if "keepData" in p and not isinstance(p["keepData"], bool):
            raise bad_request("Invalid keepData")

    validate_json_value(p, "command params")
    if _utf8_bytes(input) > MAX_COMMAND_BYTES:
        raise bad_request("Command too large")
    return scope


def _canonical_json(value: Any) -> str:
    try:
        return _canonical_json_inner(value)
    except RecursionError as exc:
        raise ValueError("JSON nesting too deep") from exc


def _canonical_json_inner(value: Any) -> str:
    if (
        isinstance(value, float)
        and math.isfinite(value)
        and value.is_integer()
        and -MAX_SAFE_INT <= value <= MAX_SAFE_INT
    ):
        return str(int(value))
    if isinstance(value, (list, tuple)):
        parts: list[str] = []
        for v in value:
            parts.append(_canonical_json_inner(v))
        return "[" + ",".join(parts) + "]"
    if isinstance(value, Mapping):
        items: list[str] = []
        for k in sorted(value.keys(), key=str):
            items.append(
                f"{compact_json_dumps(str(k))}:{_canonical_json_inner(value[k])}"
            )
        return "{" + ",".join(items) + "}"
    return compact_json_dumps(value)


def _state_defaults(s: dict[str, Any]) -> dict[str, Any]:
    s.setdefault("grants", ["sms"])
    s.setdefault("capabilities", [])
    s.setdefault("health", {})
    s.setdefault("commands", [])
    s.setdefault("events", [])
    s.setdefault("sequence", 0)
    return s


def _expire_stale(s: dict[str, Any], now_ms: int) -> dict[str, Any]:
    grants = s.get("grants", [])
    for c in s.get("commands", []):
        if c.get("status") == "pending" and (
            c.get("expiresAt", 0) <= now_ms or c.get("scope") not in grants
        ):
            c["status"] = "expired"
    return s


def _b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _public_command_record(record: Mapping[str, Any]) -> dict[str, Any]:
    out = copy.deepcopy(dict(record))
    out.pop("smsExpiredReconciled", None)
    out.pop("smsDispatchedRecorded", None)
    out.pop("hasIdemKeyRecord", None)
    return out


def _public_event_record(record: Mapping[str, Any]) -> dict[str, Any]:
    out = copy.deepcopy(dict(record))
    out.pop("webhooksEnqueued", None)
    return out


def _needs_expired_sms_reconcile(record: Mapping[str, Any]) -> bool:
    return (
        record.get("type") in ("sms.send", "mms.send")
        and record.get("status") in ("expired", "indeterminate", "failed")
        and not record.get("smsExpiredReconciled")
    )


def _is_evicted_command_expired(entry: Mapping[str, Any], now_ms: int) -> bool:
    exp = entry.get("expiresAt")
    if isinstance(exp, (int, float)) and not isinstance(exp, bool):
        return exp <= now_ms
    return False


def _append_dispatched_sms_ids(
    raw: dict[str, Any],
    sms_ids: Sequence[str],
    *,
    cap: int = DISPATCHED_L1_HARD_CAP,
) -> None:
    if cap <= 0:
        raw.pop("dispatchedSmsIds", None)
        return
    existing_dispatched = raw.get("dispatchedSmsIds")
    if not sms_ids and isinstance(existing_dispatched, list):
        if not existing_dispatched:
            raw.pop("dispatchedSmsIds", None)
            return
        if len(existing_dispatched) <= cap and all(
            isinstance(x, str) for x in existing_dispatched
        ):
            return
    fifo: dict[str, None] = {}
    if isinstance(existing_dispatched, list):
        for sid in existing_dispatched:
            if isinstance(sid, str) and is_uuid(sid):
                fifo[canonical_id(sid)] = None
    for sid in sms_ids:
        if isinstance(sid, str) and is_uuid(sid):
            csid = canonical_id(sid)
            fifo.pop(csid, None)
            fifo[csid] = None
    if fifo:
        raw["dispatchedSmsIds"] = list(fifo.keys())[-cap:]
    else:
        raw.pop("dispatchedSmsIds", None)


def _normalize_dispatched_pages(
    raw_pages: Any,
    now_ms: int,
    *,
    cap: int = MAX_DISPATCHED_PAGES,
) -> tuple[list[dict[str, int]], list[int]]:
    if not isinstance(raw_pages, list):
        return [], []
    cutoff_ms = now_ms - DISPATCHED_PAGE_TTL_MS
    by_page: dict[int, int] = {}
    pruned: list[int] = []
    for item in raw_pages:
        if not isinstance(item, Mapping):
            continue
        p_val = _as_json_int(item.get("page"))
        if p_val is None or p_val < 1:
            continue
        c_val = _as_json_int(item.get("createdAt"))
        created_at = c_val if c_val is not None else now_ms
        if created_at <= cutoff_ms:
            pruned.append(p_val)
            by_page.pop(p_val, None)
            continue
        prev = by_page.get(p_val)
        by_page[p_val] = max(prev, created_at) if prev is not None else created_at
    ordered = [
        {"page": p_num, "createdAt": by_page[p_num]}
        for p_num in sorted(by_page.keys())
    ]
    if cap <= 0:
        pruned.extend(entry["page"] for entry in ordered)
        return [], pruned
    if len(ordered) > cap:
        pruned.extend(entry["page"] for entry in ordered[:-cap])
        ordered = ordered[-cap:]
    return ordered, pruned


def _record_evicted_commands(
    raw: dict[str, Any],
    evicted: Sequence[Mapping[str, Any]],
    now_ms: int,
    *,
    dispatched_cap: int = _MAX_DISPATCHED_SMS_IDS,
    evicted_cap: int = _MAX_EVICTED_COMMANDS,
    backlog_cap: int = _MAX_EXPIRED_SMS_BACKLOG,
) -> None:
    if not evicted:
        return
    evicted_backlog_refs: list[dict[str, Any]] = []
    evicted_dispatched_ids: list[str] = []
    evicted_cmd_summaries: list[dict[str, Any]] = []

    for c in evicted:
        if not isinstance(c, Mapping):
            continue
        raw_id = c.get("id")
        raw_ik = c.get("idempotencyKey")
        raw_type = c.get("type")
        if (
            isinstance(raw_id, str)
            and is_uuid(raw_id)
            and isinstance(raw_ik, str)
            and raw_ik
            and isinstance(raw_type, str)
            and raw_type
        ):
            raw_scope = c.get("scope")
            resolved_scope = (
                raw_scope
                if isinstance(raw_scope, str) and raw_scope
                else (scope_of(raw_type) or "")
            )
            raw_status = c.get("status")
            ev_status = (
                raw_status
                if raw_status
                in ("succeeded", "failed", "indeterminate", "expired")
                else "succeeded"
            )
            raw_err = c.get("error")
            short_err = (
                raw_err[:256]
                if ev_status in ("failed", "indeterminate")
                and isinstance(raw_err, str)
                and raw_err
                else None
            )
            summary: dict[str, Any] = {
                "id": canonical_id(raw_id),
                "idempotencyKey": raw_ik,
                "type": raw_type,
                "scope": resolved_scope,
                "paramsHash": hash_api_key(_canonical_json(c.get("params"))),
                "createdAt": c.get("createdAt"),
                "expiresAt": c.get("expiresAt"),
                "status": ev_status,
                **(
                    {"finishedAt": c["finishedAt"]}
                    if "finishedAt" in c and c["finishedAt"] is not None
                    else {}
                ),
                **({"error": short_err} if short_err is not None else {}),
            }
            evicted_cmd_summaries.append(summary)

        if c.get("type") not in ("sms.send", "mms.send"):
            continue
        params = c.get("params")
        if not isinstance(params, Mapping):
            continue
        raw_sms_id = params.get("smsId")
        if not isinstance(raw_sms_id, str) or not is_uuid(raw_sms_id):
            continue
        sms_id = canonical_id(raw_sms_id)

        if _needs_expired_sms_reconcile(c):
            raw_cmd_id = c.get("id")
            if isinstance(raw_cmd_id, str) and is_uuid(raw_cmd_id):
                cmd_id = canonical_id(raw_cmd_id)
                cmd_status = c.get("status")
                is_failed = cmd_status == "failed"
                is_indet = cmd_status == "indeterminate"
                raw_err = c.get("error")
                err_msg = (
                    (raw_err if isinstance(raw_err, str) else "").strip()
                    or (
                        "Device failed to execute SMS command"
                        if is_failed
                        else "SMS command outcome was indeterminate and no status was reported before expiry"
                        if is_indet
                        else "SMS command expired before device dispatch"
                    )
                )
                try:
                    exp_at = int(
                        c.get("finishedAt", now_ms)
                        if is_failed
                        else c.get("expiresAt", now_ms)
                    )
                except (TypeError, ValueError):
                    exp_at = now_ms
                ref: dict[str, Any] = {
                    "commandId": cmd_id,
                    "smsId": sms_id,
                    "expiresAt": exp_at,
                    "reason": (
                        "COMMAND_FAILED"
                        if is_failed
                        else "COMMAND_INDETERMINATE"
                        if is_indet
                        else "COMMAND_EXPIRED"
                    ),
                    "errorMessage": err_msg,
                }
                raw_batch_id = params.get("smsBatchId")
                if isinstance(raw_batch_id, str) and is_uuid(raw_batch_id):
                    ref["smsBatchId"] = canonical_id(raw_batch_id)
                evicted_backlog_refs.append(ref)
                continue

        if not c.get("smsDispatchedRecorded"):
            evicted_dispatched_ids.append(sms_id)

    if evicted_backlog_refs:
        existing_backlog = (
            list(raw["expiredSmsBacklog"])
            if isinstance(raw.get("expiredSmsBacklog"), list)
            else []
        )
        seen_backlog: set[str] = {
            canonical_id(str(item.get("commandId") or item.get("id")))
            for item in existing_backlog
            if isinstance(item, Mapping)
            and is_uuid(item.get("commandId") or item.get("id"))
        }
        for ref in evicted_backlog_refs:
            if ref["commandId"] not in seen_backlog:
                seen_backlog.add(ref["commandId"])
                existing_backlog.append(ref)
        if backlog_cap <= 0:
            raw.pop("expiredSmsBacklog", None)
        elif existing_backlog:
            raw["expiredSmsBacklog"] = existing_backlog[-backlog_cap:]
        else:
            raw.pop("expiredSmsBacklog", None)

    if evicted_dispatched_ids:
        _append_dispatched_sms_ids(
            raw, evicted_dispatched_ids, cap=dispatched_cap
        )

    if evicted_cmd_summaries:
        if evicted_cap <= 0:
            raw.pop("evictedCommands", None)
        else:
            by_idem: dict[str, dict[str, Any]] = {}
            existing_evicted = raw.get("evictedCommands")
            if isinstance(existing_evicted, list):
                for entry in existing_evicted:
                    if isinstance(
                        entry, Mapping
                    ) and not _is_evicted_command_expired(entry, now_ms):
                        ik = entry.get("idempotencyKey")
                        if isinstance(ik, str) and ik:
                            by_idem.pop(ik, None)
                            by_idem[ik] = dict(entry)
            for summary in evicted_cmd_summaries:
                if _is_evicted_command_expired(summary, now_ms):
                    continue
                ik = summary["idempotencyKey"]
                by_idem.pop(ik, None)
                by_idem[ik] = summary
            if by_idem:
                raw["evictedCommands"] = list(by_idem.values())[-evicted_cap:]
            else:
                raw.pop("evictedCommands", None)


_record_evicted_sms_commands = _record_evicted_commands


def sign_command_envelope(envelope: Mapping[str, Any], api_key_hash: str) -> dict[str, str]:
    """Create `{kind: "command", payload, signature}` delivery from an envelope."""
    clean_env = {
        k: v
        for k, v in envelope.items()
        if k
        not in (
            "status",
            "result",
            "error",
            "finishedAt",
            "smsExpiredReconciled",
            "smsDispatchedRecorded",
            "hasIdemKeyRecord",
        )
    }
    payload = _b64url_encode(_compact_json_bytes(clean_env))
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


def verify_command_delivery(
    delivery: Mapping[str, Any],
    api_key_hash: str,
) -> dict[str, Any]:
    """Verify a signed `{kind: "command", payload, signature}` delivery and decode its envelope."""
    if not isinstance(delivery, Mapping) or delivery.get("kind") != "command":
        raise ValueError("Invalid command delivery kind")
    payload = delivery.get("payload")
    signature = delivery.get("signature")
    if (
        not isinstance(payload, str)
        or not payload
        or not _BASE64URL_NOPAD_RE.fullmatch(payload)
        or len(payload) % 4 == 1
        or not isinstance(signature, str)
        or not _HEX_64_RE.fullmatch(signature)
    ):
        raise ValueError("Malformed command delivery payload or signature")
    if not api_key_hash:
        raise ValueError("Missing api_key_hash")

    expected = hmac.new(
        api_key_hash.encode("utf-8"),
        payload.encode("ascii"),
        hashlib.sha256,
    ).hexdigest()
    if not hmac.compare_digest(expected.encode("ascii"), signature.encode("ascii")):
        raise ValueError("Command signature verification failed")

    padded = payload + ("=" * ((-len(payload)) % 4))
    try:
        raw_bytes = base64.urlsafe_b64decode(padded.encode("ascii"))
        if _b64url_encode(raw_bytes) != payload:
            raise ValueError("Non-canonical base64url command payload")
        envelope = strict_json_loads(raw_bytes)
    except (ValueError, binascii.Error, UnicodeDecodeError) as exc:
        raise ValueError("Invalid command payload encoding") from exc

    cmd_type = envelope.get("type") if isinstance(envelope, dict) else None
    resolved_scope = scope_of(cmd_type) if isinstance(cmd_type, str) else None
    if (
        not isinstance(envelope, dict)
        or not is_int(envelope.get("version"))
        or envelope.get("version") != 1
        or not is_uuid(envelope.get("id"))
        or not is_uuid(envelope.get("deviceId"))
        or not isinstance(cmd_type, str)
        or cmd_type not in COMMAND_TYPES
        or resolved_scope is None
        or envelope.get("scope") != resolved_scope
    ):
        raise ValueError("Invalid command envelope structure")
    return envelope


def setup_link(
    input_or_none: Mapping[str, Any] | None = None,
    *,
    url: str | None = None,
    token: str | None = None,
    device: str | None = None,
    key: str | None = None,
) -> str:
    """Build a `simp://setup?...` QR link using RFC 3986 percent-encoding (`%20` for spaces)."""
    if input_or_none is not None:
        url = input_or_none.get("url")
        token = input_or_none.get("token")
        device = input_or_none.get("device")
        key = input_or_none.get("key")

    pairs: list[tuple[str, str]] = []
    if url is not None:
        pairs.append(("url", str(url)))
    if token is not None:
        pairs.append(("token", str(token)))
    else:
        if device is None or key is None:
            raise ValueError("setup_link requires either token or both device and key")
        pairs.append(("device", str(device)))
        pairs.append(("key", str(key)))

    # Match JS encodeURIComponent unescaped character set (`-_.!~*'()`).
    safe_chars = "-_.!~*'()"
    encoded = [
        f"{name}={urllib.parse.quote(val, safe=safe_chars)}"
        for name, val in pairs
    ]
    return "simp://setup?" + "&".join(encoded)


def _default_now_ms() -> int:
    return int(time.time() * 1000)


class _ReadOnlyRollback(Exception):
    """Internal sentinel used to abort a locked StateStore read-back without writing."""


OnQueuedCallback = Union[
    Callable[[str], Awaitable[None] | None],
    Callable[[str, list[dict[str, Any]] | None], Awaitable[None] | None],
    None,
]


class ControlPlane:
    """SIMP v1 durable command & event control plane."""

    def __init__(
        self,
        devices: DeviceStore,
        store: StateStore,
        now: Callable[[], int] = _default_now_ms,
        *,
        webhooks: WebhookStore | None = None,
    ) -> None:
        self.devices = devices
        self.store = store
        self.webhooks: WebhookStore | None = webhooks
        self._now = now
        self._submit_locks: dict[str, list[Any]] = {}  # dev_id -> [asyncio.Lock, refcount]
        self._spill_locks: dict[str, list[Any]] = {}  # dev_id -> [asyncio.Lock, refcount]
        self._webhooks_enqueued_in_tx: set[tuple[str, str]] = set()
        self.on_queued: OnQueuedCallback = self._noop_async
        self.on_committed: Callable[[dict[str, Any], bool], None] = (
            self._noop_committed
        )
        self.on_completed: (
            Callable[[str, dict[str, Any]], Awaitable[None] | None] | None
        ) = None
        self.on_grants_changed: Callable[[str, list[str]], None] = self._noop_grants
        self.on_event: Callable[
            [str, dict[str, Any]], Awaitable[None] | None
        ] = self._noop_event

    def now(self) -> int:
        return int(self._now())

    def is_event_webhook_enqueued_in_tx(
        self, device_id: str, event_id: str
    ) -> bool:
        return (
            canonical_id(device_id),
            canonical_id(event_id),
        ) in self._webhooks_enqueued_in_tx

    @staticmethod
    async def _noop_async(
        _device_id: str,
        _deliveries: list[dict[str, Any]] | None = None,
    ) -> None:
        return None

    async def _notify_queued(
        self,
        dev_id: str,
        deliveries: list[dict[str, Any]] | None = None,
    ) -> None:
        cb = self.on_queued
        if cb is None or cb is self._noop_async:
            return
        try:
            accepts_deliveries = False
            try:
                sig = inspect.signature(cb)
                pos_count = 0
                for param in sig.parameters.values():
                    if param.kind == inspect.Parameter.VAR_POSITIONAL:
                        accepts_deliveries = True
                        break
                    if param.kind in (
                        inspect.Parameter.POSITIONAL_ONLY,
                        inspect.Parameter.POSITIONAL_OR_KEYWORD,
                    ):
                        pos_count += 1
                if pos_count >= 2:
                    accepts_deliveries = True
            except (TypeError, ValueError):
                accepts_deliveries = False

            if accepts_deliveries:
                res = cast(Any, cb)(dev_id, deliveries)
            else:
                res = cast(Any, cb)(dev_id)
            if inspect.isawaitable(res):
                await res
        except Exception:
            pass

    @staticmethod
    def _noop_committed(_record: dict[str, Any], _was_replay: bool) -> None:
        return None

    @staticmethod
    def _noop_grants(_device_id: str, _grants: list[str]) -> None:
        return None

    @staticmethod
    def _noop_event(_device_id: str, _event: dict[str, Any]) -> None:
        return None

    def _apply_device_tx_compaction(
        self,
        raw: dict[str, Any],
        s: dict[str, Any],
        *,
        preserve_box: dict[str, str] | None = None,
    ) -> None:
        s["events"] = s["events"][-500:]
        done_all = [c for c in s["commands"] if c.get("status") != "pending"]
        pending = [c for c in s["commands"] if c.get("status") == "pending"]

        latest_completed: dict[str, Any] | None = None
        for c in done_all:
            if c.get("status") == "expired":
                continue
            if latest_completed is None or (c.get("finishedAt") or 0) >= (
                latest_completed.get("finishedAt") or 0
            ):
                latest_completed = c

        preserve_cmd_id = (
            preserve_box.get("commandId") if preserve_box is not None else None
        )
        preserve_evt_id = (
            preserve_box.get("eventId") if preserve_box is not None else None
        )
        keep_command_id = (
            preserve_cmd_id
            or (latest_completed["id"] if latest_completed is not None else None)
            or (done_all[-1]["id"] if done_all else None)
        )

        if preserve_cmd_id:
            others = [c for c in done_all if c["id"] != preserve_cmd_id][-99:]
            preserved = [c for c in done_all if c["id"] == preserve_cmd_id]
            done = [*others, *preserved]
        elif len(done_all) <= 100:
            done = done_all
        else:
            tail = done_all[-100:]
            if keep_command_id and not any(
                c["id"] == keep_command_id for c in tail
            ):
                kept = next(
                    (c for c in done_all if c["id"] == keep_command_id), None
                )
                done = [kept, *done_all[-99:]] if kept is not None else tail
            else:
                done = tail

        if len(done) < len(done_all):
            done_ids = {c["id"] for c in done}
            unreconciled = [
                c
                for c in done_all
                if c["id"] not in done_ids
                and _needs_expired_sms_reconcile(c)
            ]
            if unreconciled:
                done = [*unreconciled, *done]

        done_bytes = _utf8_bytes(done)
        if done_bytes > MAX_COMPLETED_COMMAND_BYTES and len(done) > 1:
            dropped_done: set[str] = set()
            kept_done = len(done)
            for c in done:
                if done_bytes <= MAX_COMPLETED_COMMAND_BYTES or kept_done <= 1:
                    break
                if c["id"] == keep_command_id or _needs_expired_sms_reconcile(
                    c
                ):
                    continue
                done_bytes -= _utf8_bytes(c) + 1
                dropped_done.add(c["id"])
                kept_done -= 1
            if dropped_done:
                done = [c for c in done if c["id"] not in dropped_done]

        s["commands"] = [*done, *pending]
        now_for_evict = self._now()
        retained_after_ring = {
            canonical_id(str(c["id"]))
            for c in s["commands"]
            if isinstance(c.get("id"), str) and is_uuid(c.get("id"))
        }
        evicted_ring = [
            c
            for c in done_all
            if not (
                isinstance(c.get("id"), str)
                and is_uuid(c.get("id"))
                and canonical_id(str(c["id"])) in retained_after_ring
            )
        ]
        if evicted_ring:
            _record_evicted_commands(
                raw,
                evicted_ring,
                now_for_evict,
                dispatched_cap=DISPATCHED_L1_HARD_CAP,
                evicted_cap=_MAX_EVICTED_COMMANDS,
            )

        # Normal metadata hygiene: prune expired evictedCommands & cap at 300,
        # bound L1 dispatchedSmsIds at hard cap, and prune expired spillover page refs.
        raw_evicted = raw.get("evictedCommands")
        if isinstance(raw_evicted, list):
            by_idem_clean: dict[str, dict[str, Any]] = {}
            for entry in raw_evicted:
                if isinstance(
                    entry, Mapping
                ) and not _is_evicted_command_expired(entry, now_for_evict):
                    ik = entry.get("idempotencyKey")
                    if isinstance(ik, str) and ik:
                        by_idem_clean.pop(ik, None)
                        by_idem_clean[ik] = dict(entry)
            if by_idem_clean:
                raw["evictedCommands"] = list(by_idem_clean.values())[
                    -_MAX_EVICTED_COMMANDS:
                ]
            else:
                raw.pop("evictedCommands", None)
        elif "evictedCommands" in raw:
            raw.pop("evictedCommands", None)

        if "dispatchedSmsIds" in raw:
            if isinstance(raw.get("dispatchedSmsIds"), list):
                _append_dispatched_sms_ids(raw, (), cap=DISPATCHED_L1_HARD_CAP)
            else:
                raw.pop("dispatchedSmsIds", None)

        if "dispatchedSmsPages" in raw:
            clean_pages, _ = _normalize_dispatched_pages(
                raw.get("dispatchedSmsPages"),
                now_for_evict,
                cap=MAX_DISPATCHED_PAGES,
            )
            if clean_pages:
                raw["dispatchedSmsPages"] = clean_pages
            else:
                raw.pop("dispatchedSmsPages", None)

        if "expiredSmsBacklog" in raw:
            raw_backlog = raw.get("expiredSmsBacklog")
            if isinstance(raw_backlog, list) and raw_backlog:
                raw["expiredSmsBacklog"] = raw_backlog[
                    -_MAX_EXPIRED_SMS_BACKLOG:
                ]
            else:
                raw.pop("expiredSmsBacklog", None)

        total_bytes = _utf8_bytes(s)
        if total_bytes > _STATE_SOFT_LIMIT_BYTES:
            # 1. Trim internal metadata FIRST before pruning completed commands or events.
            # NEVER trim unspilled `dispatchedSmsIds` here — L1 is bounded only by
            # `DISPATCHED_L1_HARD_CAP` and drained durably by `spill_dispatched_sms_ids`.
            evicted_list_pre = raw.get("evictedCommands")
            if (
                isinstance(evicted_list_pre, list)
                and len(evicted_list_pre) > _EMERGENCY_EVICTED_COMMANDS
            ):
                raw["evictedCommands"] = evicted_list_pre[
                    -_EMERGENCY_EVICTED_COMMANDS:
                ]
                total_bytes = _utf8_bytes(s)

            if total_bytes > _STATE_SOFT_LIMIT_BYTES:
                pages_list = raw.get("dispatchedSmsPages")
                if (
                    isinstance(pages_list, list)
                    and len(pages_list) > _EMERGENCY_DISPATCHED_PAGES
                ):
                    raw["dispatchedSmsPages"] = pages_list[
                        -_EMERGENCY_DISPATCHED_PAGES:
                    ]
                    total_bytes = _utf8_bytes(s)

            if total_bytes > _STATE_SOFT_LIMIT_BYTES:
                backlog_list = raw.get("expiredSmsBacklog")
                if (
                    isinstance(backlog_list, list)
                    and len(backlog_list) > _EMERGENCY_EXPIRED_SMS_BACKLOG
                ):
                    raw["expiredSmsBacklog"] = backlog_list[
                        -_EMERGENCY_EXPIRED_SMS_BACKLOG:
                    ]
                    total_bytes = _utf8_bytes(s)

            # 2. Only if still > 700 KB, prune older completed commands before events.
            if total_bytes > _STATE_SOFT_LIMIT_BYTES:
                dropped_cmds: set[str] = set()
                dropped_cmd_objs: list[Mapping[str, Any]] = []
                kept_cmds = len(s["commands"])
                for c in s["commands"]:
                    if total_bytes <= _STATE_SOFT_LIMIT_BYTES:
                        break
                    if (
                        c.get("status") == "pending"
                        or c["id"] == keep_command_id
                        or _needs_expired_sms_reconcile(c)
                    ):
                        continue
                    total_bytes -= _utf8_bytes(c) + (
                        1 if kept_cmds > 1 else 0
                    )
                    dropped_cmds.add(c["id"])
                    dropped_cmd_objs.append(c)
                    kept_cmds -= 1
                if dropped_cmds:
                    s["commands"] = [
                        c
                        for c in s["commands"]
                        if c["id"] not in dropped_cmds
                    ]
                    _record_evicted_commands(
                        raw,
                        dropped_cmd_objs,
                        now_for_evict,
                        dispatched_cap=DISPATCHED_L1_HARD_CAP,
                        evicted_cap=_EMERGENCY_EVICTED_COMMANDS,
                        backlog_cap=_EMERGENCY_EXPIRED_SMS_BACKLOG,
                    )
                    total_bytes = _utf8_bytes(s)

            # 3. Only if still > 700 KB after completed commands were pruned, prune older events.
            if total_bytes > _STATE_SOFT_LIMIT_BYTES:
                dropped_events: set[str] = set()
                kept_events = len(s["events"])
                for e in s["events"]:
                    if total_bytes <= _STATE_SOFT_LIMIT_BYTES:
                        break
                    if e["id"] == preserve_evt_id:
                        continue
                    total_bytes -= _utf8_bytes(e) + (
                        1 if kept_events > 1 else 0
                    )
                    dropped_events.add(e["id"])
                    kept_events -= 1
                if dropped_events:
                    s["events"] = [
                        e
                        for e in s["events"]
                        if e["id"] not in dropped_events
                    ]
                    total_bytes = _utf8_bytes(s)

            # 4. Hard 900 KB safety valve (never trimming unspilled `dispatchedSmsIds`).
            if total_bytes > 900000:
                kept_cmds = len(s["commands"])
                emergency_drop: set[str] = set()
                emergency_drop_objs: list[Mapping[str, Any]] = []
                for c in s["commands"]:
                    if total_bytes <= 890000:
                        break
                    if c.get("status") == "pending":
                        continue
                    total_bytes -= _utf8_bytes(c) + (
                        1 if kept_cmds > 1 else 0
                    )
                    emergency_drop.add(c["id"])
                    emergency_drop_objs.append(c)
                    kept_cmds -= 1
                if emergency_drop:
                    s["commands"] = [
                        c
                        for c in s["commands"]
                        if c["id"] not in emergency_drop
                    ]
                    _record_evicted_commands(
                        raw,
                        emergency_drop_objs,
                        now_for_evict,
                        dispatched_cap=DISPATCHED_L1_HARD_CAP,
                        evicted_cap=0,
                        backlog_cap=_EMERGENCY_EXPIRED_SMS_BACKLOG,
                    )
                total_bytes = _utf8_bytes(s)
                if total_bytes > 900000 and "evictedCommands" in raw:
                    raw.pop("evictedCommands", None)
                    total_bytes = _utf8_bytes(s)
                if total_bytes > 900000 and "dispatchedSmsPages" in raw:
                    raw.pop("dispatchedSmsPages", None)
                    total_bytes = _utf8_bytes(s)
                if total_bytes > 900000 and "expiredSmsBacklog" in raw:
                    raw.pop("expiredSmsBacklog", None)
                    total_bytes = _utf8_bytes(s)

        if total_bytes > 900000:
            raise HttpError(429, "Device queue is full")

    async def _tx(
        self,
        device_id: str,
        fn: Callable[[dict[str, Any]], Any],
        *,
        preserve_box: dict[str, str] | None = None,
        spill_box: list[bool] | None = None,
    ) -> Any:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_key = f"device:{canonical_id(device_id)}"

        def _mutator(raw: dict[str, Any]) -> Any:
            s = _state_defaults(raw)
            result = fn(s)
            self._apply_device_tx_compaction(
                raw, s, preserve_box=preserve_box
            )
            if spill_box is not None:
                dispatched = raw.get("dispatchedSmsIds")
                spill_box[0] = (
                    isinstance(dispatched, list)
                    and len(dispatched) >= DISPATCHED_L1_SPILL_THRESHOLD
                )
            return result

        return await self.store.transact(dev_key, _mutator)

    async def _tx_with_event_webhook(
        self,
        device_id: str,
        fn: Callable[[dict[str, Any]], tuple[Any, dict[str, Any] | None]],
        *,
        preserve_box: dict[str, str] | None = None,
        spill_box: list[bool] | None = None,
    ) -> Any:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_key = f"device:{canonical_id(device_id)}"
        transact_wh_fn = getattr(
            self.store, "transact_with_device_event_webhook", None
        )
        store_dict = getattr(self.store, "__dict__", {})
        cls_tx_wh = getattr(
            type(self.store), "transact_with_device_event_webhook", None
        )
        inst_tx_wh = store_dict.get("transact_with_device_event_webhook")
        has_custom_inst_tx = "transact" in store_dict
        has_custom_inst_tx_wh = inst_tx_wh is not None and (
            cls_tx_wh is None
            or getattr(inst_tx_wh, "__func__", inst_tx_wh) is not cls_tx_wh
        )
        use_atomic_wh = (
            self.webhooks is not None
            and callable(transact_wh_fn)
            and not (has_custom_inst_tx and not has_custom_inst_tx_wh)
        )
        if use_atomic_wh:
            def _mutator_wh(
                raw: dict[str, Any],
            ) -> tuple[Any, dict[str, Any] | None]:
                s = _state_defaults(raw)
                result, wh_req = fn(s)
                self._apply_device_tx_compaction(
                    raw, s, preserve_box=preserve_box
                )
                if spill_box is not None:
                    dispatched = raw.get("dispatchedSmsIds")
                    spill_box[0] = (
                        isinstance(dispatched, list)
                        and len(dispatched) >= DISPATCHED_L1_SPILL_THRESHOLD
                    )
                return result, wh_req

            return await cast(Any, transact_wh_fn)(
                dev_key, self.webhooks, _mutator_wh
            )

        def _fallback_fn(s: dict[str, Any]) -> Any:
            result, _ = fn(s)
            return result

        return await self._tx(
            device_id,
            _fallback_fn,
            preserve_box=preserve_box,
            spill_box=spill_box,
        )

    async def _view(
        self,
        device_id: str,
        fn: Callable[[dict[str, Any]], Any],
    ) -> Any:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        now_ms = self._now()
        dev_key = f"device:{canonical_id(device_id)}"
        return await self.store.read(
            dev_key,
            lambda raw: fn(_expire_stale(_state_defaults(copy.deepcopy(raw)), now_ms)),
        )

    async def require_enabled(self, device_id: str) -> Device:
        dev_id = canonical_id(device_id)
        if not is_uuid(dev_id):
            raise bad_request("Invalid device id")
        device = await self.devices.get_by_id(dev_id)
        if device is None or not device.enabled:
            raise forbidden("Device is missing or disabled")
        return device

    @asynccontextmanager
    async def _hold_submit_lock(self, dev_id: str) -> AsyncIterator[None]:
        entry = self._submit_locks.get(dev_id)
        if entry is None:
            entry = [asyncio.Lock(), 0]
            self._submit_locks[dev_id] = entry
        entry[1] += 1
        lock: asyncio.Lock = entry[0]
        try:
            async with lock:
                yield
        finally:
            entry[1] -= 1
            if entry[1] <= 0 and self._submit_locks.get(dev_id) is entry:
                self._submit_locks.pop(dev_id, None)

    _submit_lock_for = _hold_submit_lock

    @asynccontextmanager
    async def _hold_spill_lock(self, dev_id: str) -> AsyncIterator[None]:
        entry = self._spill_locks.get(dev_id)
        if entry is None:
            entry = [asyncio.Lock(), 0]
            self._spill_locks[dev_id] = entry
        entry[1] += 1
        lock: asyncio.Lock = entry[0]
        try:
            async with lock:
                yield
        finally:
            entry[1] -= 1
            if entry[1] <= 0 and self._spill_locks.get(dev_id) is entry:
                self._spill_locks.pop(dev_id, None)

    async def spill_dispatched_sms_ids(self, device_id: str) -> int:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        spilled_chunks = 0

        async with self._hold_spill_lock(dev_id):
            for _ in range(DISPATCHED_MAX_SPILL_CHUNKS_PER_PASS):
                def _read_candidate(
                    raw: dict[str, Any],
                ) -> tuple[list[str], int] | None:
                    raw_ids = raw.get("dispatchedSmsIds")
                    if not isinstance(raw_ids, list):
                        return None
                    valid_ids: list[str] = []
                    seen_ids: set[str] = set()
                    for sid in raw_ids:
                        if isinstance(sid, str) and is_uuid(sid):
                            csid = canonical_id(sid)
                            if csid not in seen_ids:
                                seen_ids.add(csid)
                                valid_ids.append(csid)
                    if len(valid_ids) < DISPATCHED_L1_SPILL_THRESHOLD:
                        return None
                    chunk_ids = valid_ids[:DISPATCHED_SPILL_CHUNK]
                    next_val = _as_json_int(raw.get("dispatchedSmsNextPage"))
                    page_num = (
                        next_val
                        if next_val is not None and next_val >= 1
                        else 1
                    )
                    raw_pages = raw.get("dispatchedSmsPages")
                    if isinstance(raw_pages, list):
                        for p in raw_pages:
                            if isinstance(p, Mapping):
                                p_num = _as_json_int(p.get("page"))
                                if p_num is not None and p_num >= page_num:
                                    page_num = p_num + 1
                    return chunk_ids, page_num

                candidate = await self.store.read(
                    f"device:{dev_id}", _read_candidate
                )
                if candidate is None:
                    break
                chunk, page_num = candidate
                now_ms = self._now()

                def _persist_page(
                    page_raw: dict[str, Any],
                    chunk_to_write: list[str] = chunk,
                    ts_ms: int = now_ms,
                ) -> None:
                    merged: dict[str, None] = {}
                    existing_ids = page_raw.get("ids")
                    if isinstance(existing_ids, list):
                        for sid in existing_ids:
                            if isinstance(sid, str) and is_uuid(sid):
                                merged[canonical_id(sid)] = None
                    for sid in chunk_to_write:
                        merged[sid] = None
                    page_raw.clear()
                    page_raw["createdAt"] = ts_ms
                    page_raw["ids"] = list(merged.keys())

                await self.store.transact(
                    f"sms_dispatched:{dev_id}:{page_num}", _persist_page
                )

                chunk_set = frozenset(chunk)

                def _commit_device_spill(
                    raw: dict[str, Any],
                    spilled_set: frozenset[str] = chunk_set,
                    committed_page: int = page_num,
                    ts_ms: int = now_ms,
                ) -> tuple[bool, list[int]]:
                    cur_ids = raw.get("dispatchedSmsIds")
                    remaining: list[str] = []
                    if isinstance(cur_ids, list):
                        seen_rem: set[str] = set()
                        for sid in cur_ids:
                            if isinstance(sid, str) and is_uuid(sid):
                                csid = canonical_id(sid)
                                if (
                                    csid not in spilled_set
                                    and csid not in seen_rem
                                ):
                                    seen_rem.add(csid)
                                    remaining.append(csid)
                    if remaining:
                        raw["dispatchedSmsIds"] = remaining[
                            -DISPATCHED_L1_HARD_CAP:
                        ]
                    else:
                        raw.pop("dispatchedSmsIds", None)

                    existing_pages = (
                        list(raw["dispatchedSmsPages"])
                        if isinstance(raw.get("dispatchedSmsPages"), list)
                        else []
                    )
                    existing_pages.append(
                        {"page": committed_page, "createdAt": ts_ms}
                    )
                    kept_pages, pruned_pages = _normalize_dispatched_pages(
                        existing_pages, ts_ms, cap=MAX_DISPATCHED_PAGES
                    )
                    if kept_pages:
                        raw["dispatchedSmsPages"] = kept_pages
                    else:
                        raw.pop("dispatchedSmsPages", None)

                    cur_next_val = _as_json_int(
                        raw.get("dispatchedSmsNextPage")
                    )
                    cur_next = (
                        cur_next_val
                        if cur_next_val is not None and cur_next_val >= 1
                        else 1
                    )
                    max_kept_page = max(
                        (p["page"] for p in kept_pages),
                        default=committed_page,
                    )
                    raw["dispatchedSmsNextPage"] = max(
                        committed_page + 1, cur_next, max_kept_page + 1
                    )
                    return (
                        len(remaining) >= DISPATCHED_L1_SPILL_THRESHOLD,
                        pruned_pages,
                    )

                still_above, pruned_pages = await self.store.transact(
                    f"device:{dev_id}", _commit_device_spill
                )
                spilled_chunks += 1

                for old_page in set(pruned_pages):
                    if old_page == page_num:
                        continue
                    try:
                        await self.store.transact(
                            f"sms_dispatched:{dev_id}:{old_page}",
                            lambda d: d.clear(),
                        )
                    except Exception:
                        pass

                if not still_above:
                    break

        return spilled_chunks

    async def submit(
        self,
        device_id: str,
        input: Mapping[str, Any],
        *,
        _skip_on_queued: bool = False,
    ) -> dict[str, Any]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        scope = validate_command(input)

        idem_key = str(input["idempotencyKey"])
        ttl_ms = int(input["ttlMs"]) if "ttlMs" in input else 120000
        cmd_type = str(input["type"])
        params_copy = copy.deepcopy(dict(input["params"]))
        params_canonical = _canonical_json(params_copy)
        params_hash = hash_api_key(params_canonical)
        idem_store_key = f"idempotency:{dev_id}:{hash_api_key(idem_key)}"

        async with self._hold_submit_lock(dev_id):
            device = await self.require_enabled(dev_id)
            api_key_hash = device.api_key_hash
            now_ms = self._now()
            cmd_id = str(uuid.uuid4())

            def _idem_tx(s: dict[str, Any]) -> tuple[dict[str, Any], bool]:
                existing = s.get("command")
                if existing is not None:
                    if (
                        existing.get("type") != cmd_type
                        or _canonical_json(existing.get("params"))
                        != params_canonical
                    ):
                        raise HttpError(
                            409, "Idempotency key has different parameters"
                        )
                    return dict(existing), False
                command = {
                    "version": 1,
                    "id": cmd_id,
                    "deviceId": dev_id,
                    "type": cmd_type,
                    "scope": scope,
                    "params": copy.deepcopy(params_copy),
                    "idempotencyKey": idem_key,
                    "createdAt": now_ms,
                    "expiresAt": now_ms + ttl_ms,
                }
                s["command"] = command
                return dict(command), True

            envelope, created_idem = await self.store.transact(
                idem_store_key, _idem_tx
            )

            async def _rollback_created_idem() -> None:
                if not created_idem:
                    return

                def _rollback_idem(s: dict[str, Any]) -> None:
                    cur = s.get("command")
                    if isinstance(cur, Mapping) and cur.get("id") == cmd_id:
                        s.pop("command", None)

                try:
                    rb_task = asyncio.create_task(
                        self.store.transact(idem_store_key, _rollback_idem)
                    )
                    rb_task.add_done_callback(
                        lambda fut: None
                        if fut.cancelled()
                        else fut.exception()
                    )
                    await asyncio.shield(rb_task)
                except Exception:
                    pass

            def _device_tx(s: dict[str, Any]) -> tuple[dict[str, Any], bool]:
                if scope not in s["grants"]:
                    raise forbidden(f"Device has no {scope} grant")
                if s["capabilities"] and scope not in s["capabilities"]:
                    raise bad_request(f"Device does not provide {scope}")
                for c in s["commands"]:
                    if (
                        c.get("status") == "pending"
                        and c.get("expiresAt", 0) <= now_ms
                    ):
                        c["status"] = "expired"
                prior = next(
                    (c for c in s["commands"] if c.get("idempotencyKey") == idem_key),
                    None,
                )
                if prior is not None:
                    if (
                        prior.get("type") != cmd_type
                        or _canonical_json(prior.get("params"))
                        != params_canonical
                    ):
                        raise HttpError(
                            409, "Idempotency key has different parameters"
                        )
                    return copy.deepcopy(prior), True

                evicted_list = s.get("evictedCommands")
                evicted = (
                    next(
                        (
                            e
                            for e in evicted_list
                            if isinstance(e, Mapping)
                            and e.get("idempotencyKey") == idem_key
                        ),
                        None,
                    )
                    if isinstance(evicted_list, list)
                    else None
                )
                if evicted is not None:
                    if (
                        evicted.get("type") != cmd_type
                        or evicted.get("paramsHash") != params_hash
                    ):
                        raise HttpError(
                            409, "Idempotency key has different parameters"
                        )
                    ev_st = evicted.get("status")
                    resolved_ev_st = (
                        ev_st
                        if ev_st
                        in ("succeeded", "failed", "indeterminate", "expired")
                        else (
                            "expired"
                            if int(evicted.get("expiresAt", 0)) <= now_ms
                            else "succeeded"
                        )
                    )
                    reconstructed: dict[str, Any] = {
                        "version": 1,
                        "id": evicted["id"],
                        "deviceId": dev_id,
                        "type": cmd_type,
                        "scope": evicted.get("scope") or scope,
                        "params": copy.deepcopy(params_copy),
                        "idempotencyKey": idem_key,
                        "createdAt": evicted["createdAt"],
                        "expiresAt": evicted["expiresAt"],
                        "status": resolved_ev_st,
                        **(
                            {"finishedAt": evicted["finishedAt"]}
                            if "finishedAt" in evicted
                            and evicted["finishedAt"] is not None
                            else {}
                        ),
                        **(
                            {"error": evicted["error"]}
                            if isinstance(evicted.get("error"), str)
                            and evicted["error"]
                            else {}
                        ),
                    }
                    return reconstructed, True

                if not created_idem:
                    if envelope.get("status") in (
                        "succeeded",
                        "failed",
                        "indeterminate",
                        "expired",
                    ):
                        return copy.deepcopy(envelope), True
                    if int(envelope.get("expiresAt", 0)) <= now_ms:
                        expired_replay = copy.deepcopy(envelope)
                        expired_replay["params"] = copy.deepcopy(params_copy)
                        expired_replay["status"] = "expired"
                        return expired_replay, True

                pending = [c for c in s["commands"] if c.get("status") == "pending"]
                if len(pending) >= 500:
                    raise HttpError(429, "Device queue is full")

                record: dict[str, Any] = {
                    **copy.deepcopy(envelope),
                    "hasIdemKeyRecord": True,
                    "status": "expired"
                    if envelope["expiresAt"] <= now_ms
                    else "pending",
                }
                next_pending = (
                    [*pending, record]
                    if record["status"] == "pending"
                    else pending
                )
                if _utf8_bytes(next_pending) > MAX_PENDING_BYTES:
                    raise HttpError(429, "Device queue is full")

                done_cmds = [c for c in s["commands"] if c.get("status") != "pending"]
                if cmd_type in ("sms.send", "mms.send"):
                    raw_param_sid = params_copy.get("smsId")
                    if isinstance(raw_param_sid, str) and is_uuid(
                        raw_param_sid
                    ):
                        record["smsDispatchedRecorded"] = True
                        _append_dispatched_sms_ids(
                            s, [canonical_id(raw_param_sid)]
                        )
                s["commands"] = [*done_cmds, *pending, record]
                return copy.deepcopy(record), False

            spill_box = [False]
            try:
                result, was_replay = await self._tx(
                    dev_id, _device_tx, spill_box=spill_box
                )
            except BaseException as exc:
                if isinstance(exc, HttpError):
                    if exc.status in (400, 403, 409, 429):
                        await _rollback_created_idem()
                    raise

                # Indeterminate storage error (e.g. lost COMMIT reply on device:<dev_id>):
                # verify under lock whether envelope["id"] actually committed!
                probe_succeeded = False
                recovered_record: dict[str, Any] | None = None
                target_cid = canonical_id(str(envelope["id"]))

                def _inspect_committed(raw: dict[str, Any]) -> None:
                    nonlocal recovered_record
                    dispatched_probe = raw.get("dispatchedSmsIds")
                    spill_box[0] = (
                        isinstance(dispatched_probe, list)
                        and len(dispatched_probe)
                        >= DISPATCHED_L1_SPILL_THRESHOLD
                    )
                    cmds = raw.get("commands")
                    if isinstance(cmds, list):
                        for c in cmds:
                            if (
                                isinstance(c, Mapping)
                                and isinstance(c.get("id"), str)
                                and canonical_id(c["id"]) == target_cid
                            ):
                                recovered_record = copy.deepcopy(dict(c))
                                if (
                                    recovered_record.get("status") == "pending"
                                    and int(
                                        recovered_record.get("expiresAt", 0)
                                    )
                                    <= self._now()
                                ):
                                    recovered_record["status"] = "expired"
                                raise _ReadOnlyRollback()
                    evicted_cmds = raw.get("evictedCommands")
                    if isinstance(evicted_cmds, list):
                        for e in evicted_cmds:
                            if (
                                isinstance(e, Mapping)
                                and isinstance(e.get("id"), str)
                                and canonical_id(e["id"]) == target_cid
                            ):
                                recovered_record = {
                                    "version": 1,
                                    "id": e["id"],
                                    "deviceId": dev_id,
                                    "type": cmd_type,
                                    "scope": e.get("scope") or scope,
                                    "params": copy.deepcopy(params_copy),
                                    "idempotencyKey": idem_key,
                                    "createdAt": e["createdAt"],
                                    "expiresAt": e["expiresAt"],
                                    "status": e["status"],
                                    **(
                                        {"finishedAt": e["finishedAt"]}
                                        if "finishedAt" in e
                                        and e["finishedAt"] is not None
                                        else {}
                                    ),
                                    **(
                                        {"error": e["error"]}
                                        if isinstance(e.get("error"), str)
                                        and e["error"]
                                        else {}
                                    ),
                                }
                                raise _ReadOnlyRollback()
                    raise _ReadOnlyRollback()

                if not isinstance(exc, asyncio.CancelledError):
                    for attempt in range(2):
                        try:
                            await self.store.transact(
                                f"device:{dev_id}", _inspect_committed
                            )
                            probe_succeeded = True
                            break
                        except _ReadOnlyRollback:
                            probe_succeeded = True
                            break
                        except Exception:
                            if attempt == 0:
                                await asyncio.sleep(0.025)
                                continue
                            break

                if probe_succeeded and recovered_record is not None:
                    result, was_replay = recovered_record, False
                else:
                    if probe_succeeded and recovered_record is None:
                        await _rollback_created_idem()
                    raise

            try:
                self.on_committed(result, was_replay)
            except Exception:
                pass

        if not _skip_on_queued and result.get("status") == "pending":
            deliveries: list[dict[str, Any]] | None = (
                [dict(sign_command_envelope(result, api_key_hash))]
                if api_key_hash
                else None
            )
            await self._notify_queued(dev_id, deliveries)
        if spill_box[0]:
            try:
                await self.spill_dispatched_sms_ids(dev_id)
            except Exception:
                pass
        return _public_command_record(result)

    async def submit_batch(
        self,
        device_id: str,
        inputs: Sequence[Mapping[str, Any]],
    ) -> list[tuple[dict[str, Any] | None, str | None]]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        if not inputs:
            await self.require_enabled(dev_id)
            return []

        prepared_items: list[
            tuple[int, str, str, dict[str, Any], str, str, int, str]
        ] = []
        outcomes: list[tuple[dict[str, Any] | None, str | None]] = [
            (None, None)
        ] * len(inputs)

        for idx, item in enumerate(inputs):
            try:
                scope = validate_command(item)
                cmd_type = str(item["type"])
                params_copy = copy.deepcopy(dict(item["params"]))
                canonical_params = _canonical_json(params_copy)
                idem_key = str(item["idempotencyKey"])
                ttl_ms = int(item["ttlMs"]) if "ttlMs" in item else 120000
                cmd_id = str(uuid.uuid4())
                prepared_items.append(
                    (
                        idx,
                        scope,
                        cmd_type,
                        params_copy,
                        canonical_params,
                        idem_key,
                        ttl_ms,
                        cmd_id,
                    )
                )
            except Exception as exc:
                outcomes[idx] = (None, str(exc) or "Invalid command")

        committed_notifications: list[tuple[dict[str, Any], bool]] = []
        pending_records: list[dict[str, Any]] = []
        api_key_hash: str | None = None

        async with self._submit_lock_for(dev_id):
            device = await self.require_enabled(dev_id)
            api_key_hash = device.api_key_hash
            if not prepared_items:
                return outcomes
            now_ms = self._now()

            def _batch_tx(
                s: dict[str, Any],
            ) -> tuple[
                list[tuple[int, dict[str, Any] | None, str | None]],
                list[tuple[dict[str, Any], bool]],
            ]:
                for c in s["commands"]:
                    if (
                        c.get("status") == "pending"
                        and c.get("expiresAt", 0) <= now_ms
                    ):
                        c["status"] = "expired"

                done_cmds = [
                    c for c in s["commands"] if c.get("status") != "pending"
                ]
                pending = [
                    c for c in s["commands"] if c.get("status") == "pending"
                ]
                pending_bytes = _utf8_bytes(pending) if pending else 2

                by_idem: dict[str, dict[str, Any]] = {}
                active_sms_ids: set[str] = set()
                for c in s["commands"]:
                    ik = c.get("idempotencyKey")
                    if isinstance(ik, str) and ik not in by_idem:
                        by_idem[ik] = c
                    if c.get("type") in ("sms.send", "mms.send"):
                        c_params = c.get("params")
                        if isinstance(c_params, Mapping):
                            raw_active_sid = c_params.get("smsId")
                            if isinstance(raw_active_sid, str) and is_uuid(
                                raw_active_sid
                            ):
                                active_sms_ids.add(
                                    canonical_id(raw_active_sid)
                                )

                evicted_by_idem: dict[str, Mapping[str, Any]] = {}
                raw_evicted_cmds = s.get("evictedCommands")
                if isinstance(raw_evicted_cmds, list):
                    for ev_entry in raw_evicted_cmds:
                        if isinstance(ev_entry, Mapping):
                            ik = ev_entry.get("idempotencyKey")
                            if isinstance(ik, str) and ik:
                                evicted_by_idem[ik] = ev_entry

                evicted_by_sms_id: dict[str, tuple[str, str, int]] = {}
                backlog = s.get("expiredSmsBacklog")
                if isinstance(backlog, list):
                    for b_item in backlog:
                        if not isinstance(b_item, Mapping):
                            continue
                        raw_sid = b_item.get("smsId")
                        if not (isinstance(raw_sid, str) and is_uuid(raw_sid)):
                            b_params = b_item.get("params")
                            if isinstance(b_params, Mapping):
                                raw_sid = b_params.get("smsId")
                        if not (isinstance(raw_sid, str) and is_uuid(raw_sid)):
                            continue
                        sid = canonical_id(raw_sid)
                        raw_cid = b_item.get("commandId") or b_item.get("id")
                        ev_cid = (
                            canonical_id(raw_cid)
                            if isinstance(raw_cid, str) and is_uuid(raw_cid)
                            else str(
                                uuid.uuid5(
                                    uuid.NAMESPACE_OID,
                                    f"simp-sms-cmd:{dev_id}:{sid}",
                                )
                            )
                        )
                        is_failed_b = (
                            b_item.get("reason") == "COMMAND_FAILED"
                            or b_item.get("status") == "failed"
                        )
                        is_indet_b = (
                            b_item.get("reason") == "COMMAND_INDETERMINATE"
                            or b_item.get("status") == "indeterminate"
                        )
                        ev_status = (
                            "failed"
                            if is_failed_b
                            else "indeterminate"
                            if is_indet_b
                            else "expired"
                        )
                        try:
                            ev_exp = int(b_item.get("expiresAt", now_ms))
                        except (TypeError, ValueError):
                            ev_exp = now_ms
                        evicted_by_sms_id[sid] = (ev_cid, ev_status, ev_exp)

                dispatched = s.get("dispatchedSmsIds")
                if isinstance(dispatched, list):
                    for raw_sid in dispatched:
                        if isinstance(raw_sid, str) and is_uuid(raw_sid):
                            sid = canonical_id(raw_sid)
                            if (
                                sid not in evicted_by_sms_id
                                and sid not in active_sms_ids
                            ):
                                synth_cid = str(
                                    uuid.uuid5(
                                        uuid.NAMESPACE_OID,
                                        f"simp-sms-cmd:{dev_id}:{sid}",
                                    )
                                )
                                evicted_by_sms_id[sid] = (
                                    synth_cid,
                                    "succeeded",
                                    now_ms,
                                )

                grants = s.get("grants", [])
                caps = s.get("capabilities", [])
                tx_results: list[
                    tuple[int, dict[str, Any] | None, str | None]
                ] = []
                tx_committed: list[tuple[dict[str, Any], bool]] = []
                newly_dispatched_sms_ids: list[str] = []

                for (
                    idx,
                    scope,
                    cmd_type,
                    params_copy,
                    canonical_params,
                    idem_key,
                    ttl_ms,
                    cmd_id,
                ) in prepared_items:
                    if scope not in grants:
                        tx_results.append(
                            (idx, None, f"Device has no {scope} grant")
                        )
                        continue
                    if caps and scope not in caps:
                        tx_results.append(
                            (idx, None, f"Device does not provide {scope}")
                        )
                        continue

                    prior = by_idem.get(idem_key)
                    if prior is not None:
                        if (
                            prior.get("type") != cmd_type
                            or _canonical_json(prior.get("params"))
                            != canonical_params
                        ):
                            tx_results.append(
                                (
                                    idx,
                                    None,
                                    "Idempotency key has different parameters",
                                )
                            )
                        else:
                            clean_prior = copy.deepcopy(prior)
                            tx_results.append((idx, clean_prior, None))
                            tx_committed.append((clean_prior, True))
                        continue

                    evicted_cmd = evicted_by_idem.get(idem_key)
                    if evicted_cmd is not None:
                        if evicted_cmd.get("type") != cmd_type or evicted_cmd.get(
                            "paramsHash"
                        ) != hash_api_key(canonical_params):
                            tx_results.append(
                                (
                                    idx,
                                    None,
                                    "Idempotency key has different parameters",
                                )
                            )
                        else:
                            ev_st_batch = evicted_cmd.get("status")
                            resolved_ev_st_batch = (
                                ev_st_batch
                                if ev_st_batch
                                in (
                                    "succeeded",
                                    "failed",
                                    "indeterminate",
                                    "expired",
                                )
                                else (
                                    "expired"
                                    if int(evicted_cmd.get("expiresAt", 0))
                                    <= now_ms
                                    else "succeeded"
                                )
                            )
                            reconstructed_batch_rec: dict[str, Any] = {
                                "version": 1,
                                "id": evicted_cmd["id"],
                                "deviceId": dev_id,
                                "type": cmd_type,
                                "scope": evicted_cmd.get("scope") or scope,
                                "params": copy.deepcopy(params_copy),
                                "idempotencyKey": idem_key,
                                "createdAt": evicted_cmd["createdAt"],
                                "expiresAt": evicted_cmd["expiresAt"],
                                "status": resolved_ev_st_batch,
                                **(
                                    {"finishedAt": evicted_cmd["finishedAt"]}
                                    if "finishedAt" in evicted_cmd
                                    and evicted_cmd["finishedAt"] is not None
                                    else {}
                                ),
                                **(
                                    {"error": evicted_cmd["error"]}
                                    if isinstance(
                                        evicted_cmd.get("error"), str
                                    )
                                    and evicted_cmd["error"]
                                    else {}
                                ),
                            }
                            tx_results.append(
                                (idx, reconstructed_batch_rec, None)
                            )
                            tx_committed.append(
                                (reconstructed_batch_rec, True)
                            )
                        continue

                    if cmd_type in ("sms.send", "mms.send"):
                        raw_param_sid = params_copy.get("smsId")
                        if isinstance(raw_param_sid, str) and is_uuid(
                            raw_param_sid
                        ):
                            evicted_match = evicted_by_sms_id.get(
                                canonical_id(raw_param_sid)
                            )
                            if evicted_match is not None:
                                ev_cid, ev_status, ev_exp = evicted_match
                                synthetic_rec: dict[str, Any] = {
                                    "version": 1,
                                    "id": ev_cid,
                                    "deviceId": dev_id,
                                    "type": cmd_type,
                                    "scope": scope,
                                    "params": copy.deepcopy(params_copy),
                                    "idempotencyKey": idem_key,
                                    "createdAt": now_ms,
                                    "expiresAt": ev_exp,
                                    "status": ev_status,
                                }
                                tx_results.append((idx, synthetic_rec, None))
                                tx_committed.append((synthetic_rec, True))
                                continue

                    expires_at = now_ms + ttl_ms
                    status = "expired" if expires_at <= now_ms else "pending"
                    record: dict[str, Any] = {
                        "version": 1,
                        "id": cmd_id,
                        "deviceId": dev_id,
                        "type": cmd_type,
                        "scope": scope,
                        "params": copy.deepcopy(params_copy),
                        "idempotencyKey": idem_key,
                        "createdAt": now_ms,
                        "expiresAt": expires_at,
                        "status": status,
                    }

                    if status == "pending":
                        if len(pending) >= 500:
                            tx_results.append(
                                (idx, None, "Device queue is full")
                            )
                            continue
                        rec_bytes = _utf8_bytes(record)
                        next_pending_bytes = (
                            (2 + rec_bytes)
                            if not pending
                            else (pending_bytes + 1 + rec_bytes)
                        )
                        if next_pending_bytes > MAX_PENDING_BYTES:
                            tx_results.append(
                                (idx, None, "Device queue is full")
                            )
                            continue
                        pending.append(record)
                        pending_bytes = next_pending_bytes
                    else:
                        done_cmds.append(record)

                    by_idem[idem_key] = record
                    if cmd_type in ("sms.send", "mms.send"):
                        raw_param_sid = params_copy.get("smsId")
                        if isinstance(raw_param_sid, str) and is_uuid(
                            raw_param_sid
                        ):
                            record["smsDispatchedRecorded"] = True
                            csid = canonical_id(raw_param_sid)
                            active_sms_ids.add(csid)
                            newly_dispatched_sms_ids.append(csid)
                    rec_copy = copy.deepcopy(record)
                    tx_results.append((idx, rec_copy, None))
                    tx_committed.append((rec_copy, False))

                s["commands"] = [*done_cmds, *pending]
                if newly_dispatched_sms_ids:
                    _append_dispatched_sms_ids(s, newly_dispatched_sms_ids)
                return tx_results, tx_committed

            spill_box = [False]
            tx_results, committed_notifications = await self._tx(
                dev_id, _batch_tx, spill_box=spill_box
            )

            seen_pending_ids: set[str] = set()
            for idx, rec, err in tx_results:
                if rec is not None and err is None:
                    outcomes[idx] = (_public_command_record(rec), None)
                    if rec.get("status") == "pending":
                        rid = str(rec["id"])
                        if rid not in seen_pending_ids:
                            seen_pending_ids.add(rid)
                            pending_records.append(rec)
                else:
                    outcomes[idx] = (None, err or "Queue failed")

            for rec, was_replay in committed_notifications:
                try:
                    self.on_committed(rec, was_replay)
                except Exception:
                    pass

        if pending_records:
            deliveries: list[dict[str, Any]] | None = (
                [
                    dict(sign_command_envelope(r, api_key_hash))
                    for r in pending_records
                ]
                if api_key_hash
                else None
            )
            await self._notify_queued(dev_id, deliveries)
        if spill_box[0]:
            try:
                await self.spill_dispatched_sms_ids(dev_id)
            except Exception:
                pass
        return outcomes

    async def recover_committed_sms_commands(
        self,
        device_id: str,
        sms_ids: Sequence[str],
    ) -> dict[str, str]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        target_sms_ids = {
            canonical_id(sid)
            for sid in sms_ids
            if isinstance(sid, str) and is_uuid(sid)
        }
        if not target_sms_ids:
            return {}

        committed: dict[str, str] = {}
        has_pending = False
        page_nums_desc: list[int] = []

        def _inspect_and_abort(raw: dict[str, Any]) -> None:
            nonlocal committed, has_pending, page_nums_desc
            now_ms = self._now()
            found: dict[str, str] = {}
            any_pending = False

            commands = raw.get("commands")
            if isinstance(commands, list):
                for c in commands:
                    if not isinstance(c, Mapping):
                        continue
                    if c.get("type") not in ("sms.send", "mms.send"):
                        continue
                    params = c.get("params")
                    if not isinstance(params, Mapping):
                        continue
                    raw_sid = params.get("smsId")
                    if not (isinstance(raw_sid, str) and is_uuid(raw_sid)):
                        continue
                    cid = canonical_id(raw_sid)
                    if cid not in target_sms_ids:
                        continue
                    raw_cmd_id = c.get("id")
                    cmd_id = (
                        canonical_id(raw_cmd_id)
                        if isinstance(raw_cmd_id, str) and is_uuid(raw_cmd_id)
                        else str(
                            uuid.uuid5(
                                uuid.NAMESPACE_OID,
                                f"simp-sms-cmd:{dev_id}:{cid}",
                            )
                        )
                    )
                    found[cid] = cmd_id
                    if c.get("status") == "pending":
                        try:
                            exp_ms = int(c.get("expiresAt", 0))
                        except (TypeError, ValueError):
                            exp_ms = 0
                        if exp_ms > now_ms:
                            any_pending = True

            backlog = raw.get("expiredSmsBacklog")
            if isinstance(backlog, list):
                for item in backlog:
                    if not isinstance(item, Mapping):
                        continue
                    raw_sid = item.get("smsId")
                    if not (isinstance(raw_sid, str) and is_uuid(raw_sid)):
                        item_params = item.get("params")
                        if isinstance(item_params, Mapping):
                            raw_sid = item_params.get("smsId")
                    if not (isinstance(raw_sid, str) and is_uuid(raw_sid)):
                        continue
                    cid = canonical_id(raw_sid)
                    if cid not in target_sms_ids or cid in found:
                        continue
                    raw_cmd_id = item.get("commandId") or item.get("id")
                    cmd_id = (
                        canonical_id(raw_cmd_id)
                        if isinstance(raw_cmd_id, str) and is_uuid(raw_cmd_id)
                        else str(
                            uuid.uuid5(
                                uuid.NAMESPACE_OID,
                                f"simp-sms-cmd:{dev_id}:{cid}",
                            )
                        )
                    )
                    found[cid] = cmd_id

            dispatched = raw.get("dispatchedSmsIds")
            if isinstance(dispatched, list):
                for raw_sid in dispatched:
                    if not (isinstance(raw_sid, str) and is_uuid(raw_sid)):
                        continue
                    cid = canonical_id(raw_sid)
                    if cid not in target_sms_ids or cid in found:
                        continue
                    found[cid] = str(
                        uuid.uuid5(
                            uuid.NAMESPACE_OID,
                            f"simp-sms-cmd:{dev_id}:{cid}",
                        )
                    )

            valid_pages, _ = _normalize_dispatched_pages(
                raw.get("dispatchedSmsPages"), now_ms, cap=MAX_DISPATCHED_PAGES
            )
            page_nums_desc = [p["page"] for p in reversed(valid_pages)]
            committed = found
            has_pending = any_pending
            raise _ReadOnlyRollback()

        for attempt in range(2):
            try:
                await self.store.transact(
                    f"device:{dev_id}", _inspect_and_abort
                )
                break
            except _ReadOnlyRollback:
                break
            except Exception:
                if attempt == 0:
                    await asyncio.sleep(0.025)
                    continue
                raise

        missing_targets = target_sms_ids - set(committed.keys())
        for page_num in page_nums_desc:
            if not missing_targets:
                break
            matched_ids = await self.store.read(
                f"sms_dispatched:{dev_id}:{page_num}",
                lambda page_raw, targets=frozenset(missing_targets): [
                    canonical_id(sid)
                    for sid in (page_raw.get("ids") or [])
                    if isinstance(sid, str)
                    and is_uuid(sid)
                    and canonical_id(sid) in targets
                ]
                if isinstance(page_raw.get("ids"), list)
                else [],
            )
            for cid in matched_ids:
                missing_targets.discard(cid)
                committed[cid] = str(
                    uuid.uuid5(
                        uuid.NAMESPACE_OID,
                        f"simp-sms-cmd:{dev_id}:{cid}",
                    )
                )

        if committed and has_pending and self.on_queued is not None:
            await self._notify_queued(dev_id, None)

        return committed

    async def filter_orphan_sms_ids(
        self,
        device_id: str,
        candidate_sms_ids: Sequence[str],
    ) -> list[str]:
        if not is_uuid(device_id) or not candidate_sms_ids:
            return []
        normalized_candidates: list[str] = []
        seen_cand: set[str] = set()
        for raw_sid in candidate_sms_ids:
            if isinstance(raw_sid, str) and is_uuid(raw_sid):
                cid = canonical_id(raw_sid)
                if cid not in seen_cand:
                    seen_cand.add(cid)
                    normalized_candidates.append(cid)
        if not normalized_candidates:
            return []
        dev_id = canonical_id(device_id)

        def _filter(
            raw: dict[str, Any], candidates: Sequence[str]
        ) -> list[str]:
            known: set[str] = set()
            commands = raw.get("commands")
            if isinstance(commands, list):
                for c in commands:
                    if not isinstance(c, Mapping):
                        continue
                    if c.get("type") not in ("sms.send", "mms.send"):
                        continue
                    params = c.get("params")
                    if isinstance(params, Mapping):
                        sid = params.get("smsId")
                        if isinstance(sid, str) and is_uuid(sid):
                            known.add(canonical_id(sid))

            backlog = raw.get("expiredSmsBacklog")
            if isinstance(backlog, list):
                for item in backlog:
                    if not isinstance(item, Mapping):
                        continue
                    sid = item.get("smsId")
                    if not (isinstance(sid, str) and is_uuid(sid)):
                        params = item.get("params")
                        if isinstance(params, Mapping):
                            sid = params.get("smsId")
                    if isinstance(sid, str) and is_uuid(sid):
                        known.add(canonical_id(sid))

            dispatched = raw.get("dispatchedSmsIds")
            if isinstance(dispatched, list):
                for sid in dispatched:
                    if isinstance(sid, str) and is_uuid(sid):
                        known.add(canonical_id(sid))

            return [cid for cid in candidates if cid not in known]

        prelim = await self.store.read(
            f"device:{dev_id}",
            lambda raw: _filter(raw, normalized_candidates),
        )
        if not prelim:
            return []

        confirmed: list[str] = []
        page_nums_desc: list[int] = []

        def _inspect_and_abort(raw: dict[str, Any]) -> None:
            nonlocal confirmed, page_nums_desc
            now_ms = self._now()
            confirmed = _filter(raw, prelim)
            valid_pages, _ = _normalize_dispatched_pages(
                raw.get("dispatchedSmsPages"), now_ms, cap=MAX_DISPATCHED_PAGES
            )
            page_nums_desc = [p["page"] for p in reversed(valid_pages)]
            raise _ReadOnlyRollback()

        try:
            await self.store.transact(f"device:{dev_id}", _inspect_and_abort)
        except _ReadOnlyRollback:
            pass

        if not confirmed or not page_nums_desc:
            return confirmed

        unknown_set = set(confirmed)
        for page_num in page_nums_desc:
            if not unknown_set:
                break
            found_in_page = await self.store.read(
                f"sms_dispatched:{dev_id}:{page_num}",
                lambda page_raw, targets=frozenset(unknown_set): [
                    canonical_id(sid)
                    for sid in (page_raw.get("ids") or [])
                    if isinstance(sid, str)
                    and is_uuid(sid)
                    and canonical_id(sid) in targets
                ]
                if isinstance(page_raw.get("ids"), list)
                else [],
            )
            for sid in found_in_page:
                unknown_set.discard(sid)

        return [cid for cid in confirmed if cid in unknown_set]

    async def find_unreconciled_expired_sms(
        self, device_id: str
    ) -> list[dict[str, Any]]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        now_ms = self._now()

        def _finder(raw: dict[str, Any]) -> list[dict[str, Any]]:
            found: list[dict[str, Any]] = []
            seen_cmd_ids: set[str] = set()

            backlog = raw.get("expiredSmsBacklog")
            if isinstance(backlog, list):
                for item in backlog:
                    if not isinstance(item, Mapping):
                        continue
                    raw_cid = item.get("commandId") or item.get("id")
                    raw_sid = item.get("smsId")
                    if not (isinstance(raw_sid, str) and is_uuid(raw_sid)):
                        item_params = item.get("params")
                        if isinstance(item_params, Mapping):
                            raw_sid = item_params.get("smsId")
                    if (
                        not isinstance(raw_cid, str)
                        or not is_uuid(raw_cid)
                        or not isinstance(raw_sid, str)
                        or not is_uuid(raw_sid)
                    ):
                        continue
                    is_failed_item = (
                        item.get("reason") == "COMMAND_FAILED"
                        or item.get("status") == "failed"
                    )
                    try:
                        exp_ms = int(item.get("expiresAt", 0))
                    except (TypeError, ValueError):
                        continue
                    if not is_failed_item and exp_ms > now_ms:
                        continue
                    cid = canonical_id(raw_cid)
                    if cid in seen_cmd_ids:
                        continue
                    seen_cmd_ids.add(cid)
                    is_indet = (
                        item.get("reason") == "COMMAND_INDETERMINATE"
                        or item.get("status") == "indeterminate"
                    )
                    params_dict: dict[str, Any] = {
                        "smsId": canonical_id(raw_sid)
                    }
                    raw_bid = item.get("smsBatchId")
                    if not (isinstance(raw_bid, str) and is_uuid(raw_bid)):
                        item_params = item.get("params")
                        if isinstance(item_params, Mapping):
                            raw_bid = item_params.get("smsBatchId")
                    if isinstance(raw_bid, str) and is_uuid(raw_bid):
                        params_dict["smsBatchId"] = canonical_id(raw_bid)
                    err_val = item.get("errorMessage") or item.get("error")
                    entry: dict[str, Any] = {
                        "id": cid,
                        "type": "sms.send",
                        "status": (
                            "failed"
                            if is_failed_item
                            else "indeterminate"
                            if is_indet
                            else "expired"
                        ),
                        "params": params_dict,
                        "expiresAt": exp_ms,
                    }
                    if isinstance(err_val, str) and err_val.strip():
                        entry["error"] = err_val
                    found.append(entry)

            commands = raw.get("commands")
            if isinstance(commands, list):
                for c in commands:
                    if not isinstance(c, Mapping):
                        continue
                    if c.get("type") not in ("sms.send", "mms.send"):
                        continue
                    if c.get("smsExpiredReconciled"):
                        continue
                    if c.get("status") not in (
                        "pending",
                        "expired",
                        "indeterminate",
                        "failed",
                    ):
                        continue
                    if c.get("status") != "failed":
                        try:
                            exp_ms = int(c.get("expiresAt", 0))
                        except (TypeError, ValueError):
                            continue
                        if exp_ms > now_ms:
                            continue
                    params = c.get("params")
                    if not isinstance(params, Mapping) or not is_uuid(
                        params.get("smsId")
                    ):
                        continue
                    raw_cid = c.get("id")
                    if isinstance(raw_cid, str) and is_uuid(raw_cid):
                        cid = canonical_id(raw_cid)
                        if cid in seen_cmd_ids:
                            continue
                        seen_cmd_ids.add(cid)
                    found.append(copy.deepcopy(dict(c)))
            return found

        return await self.store.read(f"device:{dev_id}", _finder)

    async def mark_expired_sms_reconciled(
        self, device_id: str, command_ids: Sequence[str]
    ) -> None:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        target_ids = {
            canonical_id(cid) for cid in command_ids if is_uuid(cid)
        }
        if not target_ids:
            return
        dev_id = canonical_id(device_id)

        def _mark(s: dict[str, Any]) -> None:
            for c in s.get("commands", []):
                cid = c.get("id")
                if isinstance(cid, str) and canonical_id(cid) in target_ids:
                    if c.get("status") == "pending":
                        c["status"] = "expired"
                    if c.get("status") in (
                        "expired",
                        "failed",
                        "indeterminate",
                    ):
                        c["smsExpiredReconciled"] = True
            backlog = s.get("expiredSmsBacklog")
            if isinstance(backlog, list):
                remaining = [
                    item
                    for item in backlog
                    if not (
                        isinstance(item, Mapping)
                        and isinstance(
                            item.get("commandId") or item.get("id"), str
                        )
                        and canonical_id(
                            str(item.get("commandId") or item.get("id"))
                        )
                        in target_ids
                    )
                ]
                if remaining:
                    s["expiredSmsBacklog"] = remaining
                else:
                    s.pop("expiredSmsBacklog", None)

        spill_box = [False]
        await self._tx(dev_id, _mark, spill_box=spill_box)
        if spill_box[0]:
            try:
                await self.spill_dispatched_sms_ids(dev_id)
            except Exception:
                pass

    async def pending(self, device_id: str) -> list[dict[str, str]]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        device = await self.require_enabled(dev_id)
        commands: list[dict[str, Any]] = await self._view(
            dev_id,
            lambda s: [c for c in s["commands"] if c.get("status") == "pending"],
        )
        if not device.api_key_hash:
            raise forbidden("Device has no key")
        return [sign_command_envelope(c, device.api_key_hash) for c in commands]

    async def command(self, device_id: str, command_id: str) -> dict[str, Any]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        target_id = canonical_id(command_id)

        def _find(s: dict[str, Any]) -> dict[str, Any]:
            found = next((c for c in s["commands"] if c.get("id") == target_id), None)
            if found is None:
                raise not_found("Command not found")
            return _public_command_record(found)

        return await self._view(dev_id, _find)

    async def complete(
        self,
        device_id: str,
        input: Mapping[str, Any],
    ) -> dict[str, Any]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        require_object(input)
        _allowed_keys(input, ("commandId", "status", "result", "error"), "result")
        status = input.get("status")
        raw_cmd_id = input.get("commandId")
        if status not in ("succeeded", "failed", "indeterminate") or not is_uuid(
            raw_cmd_id
        ):
            raise bad_request("Invalid command result")
        if "error" in input and input["error"] is not None:
            if not isinstance(input["error"], str) or has_invalid_text(
                input["error"]
            ):
                raise bad_request("Invalid command result error")
        if "result" in input:
            validate_json_value(input["result"], "command result")
        if _utf8_bytes(input) > MAX_RESULT_BYTES:
            raise bad_request("Result too large")

        now_ms = self._now()
        cmd_id = canonical_id(str(raw_cmd_id))
        preserve_box: dict[str, str] = {}

        def _complete_tx(s: dict[str, Any]) -> dict[str, Any]:
            _expire_stale(s, now_ms)
            c = next((item for item in s["commands"] if item.get("id") == cmd_id), None)
            if c is None:
                raise not_found("Command not found")
            if c.get("status") != "pending":
                return copy.deepcopy(c)
            c["status"] = status
            c["finishedAt"] = now_ms
            if "result" in input:
                c["result"] = copy.deepcopy(input["result"])
            err = input.get("error")
            if isinstance(err, str):
                c["error"] = err[:1000]
            preserve_box["commandId"] = cmd_id
            return copy.deepcopy(c)

        spill_box = [False]
        res_record = await self._tx(
            dev_id, _complete_tx, preserve_box=preserve_box, spill_box=spill_box
        )
        if res_record.get("hasIdemKeyRecord"):
            done_ik = res_record.get("idempotencyKey")
            done_st = res_record.get("status")
            if isinstance(done_ik, str) and done_ik and done_st in (
                "succeeded",
                "failed",
                "indeterminate",
                "expired",
            ):
                idem_done_key = (
                    f"idempotency:{dev_id}:{hash_api_key(done_ik)}"
                )
                done_fin = res_record.get("finishedAt")
                done_err = res_record.get("error")
                short_done_err = (
                    done_err[:256]
                    if done_st in ("failed", "indeterminate")
                    and isinstance(done_err, str)
                    and done_err
                    else None
                )

                def _stamp_idem_terminal(s_idem: dict[str, Any]) -> None:
                    cmd_env = s_idem.get("command")
                    if (
                        isinstance(cmd_env, dict)
                        and cmd_env.get("id") == res_record.get("id")
                    ):
                        cmd_env["status"] = done_st
                        if done_fin is not None:
                            cmd_env["finishedAt"] = done_fin
                        if short_done_err is not None:
                            cmd_env["error"] = short_done_err

                try:
                    await self.store.transact(
                        idem_done_key, _stamp_idem_terminal
                    )
                except Exception:
                    pass
        public_record = _public_command_record(res_record)
        if (
            self.on_completed is not None
            and res_record.get("type") in ("sms.send", "mms.send")
            and res_record.get("status") == "failed"
            and not res_record.get("smsExpiredReconciled")
        ):
            cb_res = self.on_completed(dev_id, copy.deepcopy(public_record))
            if inspect.isawaitable(cb_res):
                await cb_res
        if spill_box[0]:
            try:
                await self.spill_dispatched_sms_ids(dev_id)
            except Exception:
                pass
        return public_record

    async def presence(
        self,
        device_id: str,
        capabilities: Any = UNSET,
        health: Any = UNSET,
    ) -> None:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        caps = (
            None
            if isinstance(capabilities, _UnsetType)
            else validate_scopes(capabilities)
        )
        resolved_health = {} if isinstance(health, _UnsetType) else health
        require_object(resolved_health)
        validate_json_value(resolved_health, "health")
        if _utf8_bytes(resolved_health) > MAX_HEALTH_BYTES:
            raise bad_request("Health too large")
        now_ms = self._now()
        health_copy = copy.deepcopy(dict(resolved_health))

        def _presence_tx(s: dict[str, Any]) -> None:
            if caps is not None:
                s["capabilities"] = list(caps)
            s["health"] = health_copy
            s["lastSeenAt"] = now_ms

        await self._tx(dev_id, _presence_tx)

    async def capabilities(self, device_id: str) -> dict[str, Any]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        return await self._view(
            dev_id,
            lambda s: {
                "grants": list(s["grants"]),
                "capabilities": list(s["capabilities"]),
                "health": copy.deepcopy(s["health"]),
                "lastSeenAt": s.get("lastSeenAt"),
            },
        )

    async def grant(self, device_id: str, value: Any) -> dict[str, list[str]]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        grants = validate_scopes(value)
        await self.require_enabled(dev_id)

        def _grant_tx(s: dict[str, Any]) -> dict[str, list[str]]:
            s["grants"] = list(grants)
            return {"grants": list(grants)}

        result = await self._tx(dev_id, _grant_tx)
        self.on_grants_changed(dev_id, list(grants))
        return result

    async def event_with_status(
        self,
        device_id: str,
        event_input: Mapping[str, Any],
    ) -> tuple[dict[str, Any], bool]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        require_object(event_input)
        _allowed_keys(event_input, ("id", "type", "data"), "event")
        d = require_object(event_input.get("data"))
        raw_id = event_input.get("id")
        ev_type = event_input.get("type")
        if (
            not is_uuid(raw_id)
            or not isinstance(ev_type, str)
            or ev_type not in _EVENT_SET
        ):
            raise bad_request("Invalid event")

        ev_id = canonical_id(raw_id)
        validate_json_value(d, "event data")
        if _utf8_bytes({"id": ev_id, "type": ev_type, "data": d}) > MAX_EVENT_BYTES:
            raise bad_request("Event too large")

        if ev_type == "voice.call":
            call_id = d.get("callId")
            if (
                not _is_non_blank_clean_string(call_id, 128)
                or d.get("state")
                not in ("ringing", "dialing", "active", "ended", "failed")
                or d.get("mode") not in ("sip", "raw")
            ):
                raise bad_request("Invalid call event")
        elif ev_type == "notifications.posted":
            if (
                not _is_non_blank_clean_string(d.get("key"), 512)
                or not _is_package_name(d.get("packageName"))
                or not _is_non_neg_int(d.get("postTime"))
            ):
                raise bad_request("Invalid notification event")
        elif ev_type == "notifications.removed":
            if (
                not _is_non_blank_clean_string(d.get("key"), 512)
                or not _is_package_name(d.get("packageName"))
                or not _is_non_neg_int(d.get("removedAt"))
                or (
                    "reason" in d
                    and (
                        not isinstance(d["reason"], str)
                        or d["reason"] not in _NOTIFICATION_REMOVED_REASONS
                    )
                )
            ):
                raise bad_request("Invalid notification event")
        elif ev_type == "signals.status":
            if (
                not _is_non_neg_int(d.get("collectedAt"))
                or not isinstance(d.get("reason"), str)
                or d["reason"] not in _SIGNAL_STATUS_REASONS
                or not _is_plain_object(d.get("battery"))
                or not _is_plain_object(d.get("network"))
                or not isinstance(d.get("sims"), list)
            ):
                raise bad_request("Invalid signal event")
        elif ev_type == "screen.session":
            _allowed_keys(
                d,
                ("sessionId", "state", "codec", "width", "height", "control", "reason"),
                ev_type,
            )
            sid = d.get("sessionId")
            st = d.get("state")
            if (
                not isinstance(sid, str)
                or not SCREEN_SESSION_ID_RE.fullmatch(sid)
                or not isinstance(st, str)
                or st not in _SCREEN_SESSION_STATES
                or (
                    "codec" in d
                    and (
                        not isinstance(d["codec"], str)
                        or d["codec"] not in _SCREEN_CODECS
                    )
                )
                or ("width" in d and not _is_int_in_range(d["width"], 1, 8192))
                or ("height" in d and not _is_int_in_range(d["height"], 1, 8192))
                or ("control" in d and not isinstance(d["control"], bool))
                or ("reason" in d and not _is_clean_string(d["reason"], 1, 512))
            ):
                raise bad_request("Invalid screen session event")

        scope = scope_of(ev_type)
        assert scope is not None
        now_ms = self._now()
        data_copy = copy.deepcopy(dict(d))
        preserve_box = {"eventId": ev_id}
        webhooks_enqueued_box = [False]

        def _event_tx(
            s: dict[str, Any],
        ) -> tuple[tuple[dict[str, Any], bool], dict[str, Any] | None]:
            if scope not in s["grants"]:
                raise forbidden(f"Device has no {scope} grant")
            prior = next(
                (e for e in s["events"] if canonical_id(e.get("id", "")) == ev_id),
                None,
            )
            if prior is not None:
                already_enqueued = bool(prior.get("webhooksEnqueued"))
                webhooks_enqueued_box[0] = already_enqueued
                clean_prior = _public_event_record(prior)
                if not already_enqueued and self.webhooks is not None:
                    def _mark_prior() -> None:
                        prior["webhooksEnqueued"] = True
                        for e in s.get("events", []):
                            if (
                                isinstance(e, dict)
                                and canonical_id(str(e.get("id", ""))) == ev_id
                            ):
                                e["webhooksEnqueued"] = True
                        webhooks_enqueued_box[0] = True

                    return (clean_prior, False), {
                        "device_id": dev_id,
                        "event": clean_prior,
                        "mark_enqueued": _mark_prior,
                    }
                return (clean_prior, False), None

            webhooks_enqueued_box[0] = False
            s["sequence"] = int(s.get("sequence", 0)) + 1
            item: dict[str, Any] = {
                "id": ev_id,
                "type": ev_type,
                "data": copy.deepcopy(data_copy),
                "sequence": s["sequence"],
                "createdAt": now_ms,
                "webhooksEnqueued": False,
            }
            s["events"].append(item)
            s["events"] = s["events"][-500:]
            clean_new = _public_event_record(item)
            if self.webhooks is None:
                return (clean_new, True), None

            def _mark_new() -> None:
                item["webhooksEnqueued"] = True
                for e in s.get("events", []):
                    if (
                        isinstance(e, dict)
                        and canonical_id(str(e.get("id", ""))) == ev_id
                    ):
                        e["webhooksEnqueued"] = True
                webhooks_enqueued_box[0] = True

            return (clean_new, True), {
                "device_id": dev_id,
                "event": clean_new,
                "mark_enqueued": _mark_new,
            }

        spill_box = [False]
        (clean_item, created) = await self._tx_with_event_webhook(
            dev_id,
            _event_tx,
            preserve_box=preserve_box,
            spill_box=spill_box,
        )
        webhooks_enqueued = webhooks_enqueued_box[0]
        if created:
            ev_pair = (dev_id, ev_id)
            if webhooks_enqueued:
                self._webhooks_enqueued_in_tx.add(ev_pair)
            try:
                res = self.on_event(dev_id, clean_item)
                if inspect.isawaitable(res):
                    await res
            except Exception:
                pass
            finally:
                self._webhooks_enqueued_in_tx.discard(ev_pair)
            if (
                not webhooks_enqueued
                and self.webhooks is not None
                and self.on_event is self._noop_event
            ):
                try:
                    await enqueue_device_event_webhook(
                        self.webhooks,
                        dev_id,
                        clean_item,
                        deduplicate=True,
                    )
                    await self.mark_event_webhooks_enqueued(dev_id, ev_id)
                except Exception:
                    pass
        elif not webhooks_enqueued and self.webhooks is not None:
            try:
                await enqueue_device_event_webhook(
                    self.webhooks,
                    dev_id,
                    clean_item,
                    deduplicate=True,
                )
                await self.mark_event_webhooks_enqueued(dev_id, ev_id)
            except Exception:
                pass
        if spill_box[0]:
            try:
                await self.spill_dispatched_sms_ids(dev_id)
            except Exception:
                pass
        return clean_item, created

    async def mark_event_webhooks_enqueued(
        self, device_id: str, event_id: str
    ) -> None:
        if not is_uuid(device_id) or not is_uuid(event_id):
            return
        dev_id = canonical_id(device_id)
        target_ev_id = canonical_id(event_id)

        def _mark(s: dict[str, Any]) -> None:
            for e in s.get("events", []):
                if (
                    isinstance(e, dict)
                    and isinstance(e.get("id"), str)
                    and canonical_id(e["id"]) == target_ev_id
                ):
                    e["webhooksEnqueued"] = True

        await self._tx(
            dev_id, _mark, preserve_box={"eventId": target_ev_id}
        )

    async def event(
        self,
        device_id: str,
        event_input: Mapping[str, Any],
    ) -> dict[str, Any]:
        item, _ = await self.event_with_status(device_id, event_input)
        return item

    async def events(
        self,
        device_id: str,
        after: int = 0,
        event_type: str | None = None,
    ) -> list[dict[str, Any]]:
        if not is_uuid(device_id):
            raise bad_request("Invalid device id")
        dev_id = canonical_id(device_id)
        if not _is_non_neg_int(after):
            raise bad_request("Invalid event cursor")
        if event_type is not None and (
            not isinstance(event_type, str) or event_type not in _EVENT_SET
        ):
            raise bad_request("Invalid event type")

        return await self._view(
            dev_id,
            lambda s: [
                _public_event_record(e)
                for e in s["events"]
                if e.get("sequence", 0) > after
                and (event_type is None or e.get("type") == event_type)
            ],
        )

    async def enrollment(
        self,
        value: Any,
        metadata: dict[str, Any] | None = None,
        token: str | None = None,
    ) -> dict[str, Any]:
        tok = (
            token
            if token is not None
            else _b64url_encode(os.urandom(32))
        )
        if not isinstance(tok, str) or not ENROLLMENT_TOKEN_RE.fullmatch(tok):
            raise ValueError("An enrollment token is at least 32 bytes in base64url")
        grants = validate_scopes(value)
        if metadata is not None:
            if not isinstance(metadata, Mapping):
                raise bad_request("Invalid enrollment metadata")
            validate_json_value(metadata, "enrollment metadata")
        expires_at = self._now() + 900000
        meta_copy = copy.deepcopy(dict(metadata)) if metadata is not None else None

        def _enroll_tx(s: dict[str, Any]) -> None:
            s["scopes"] = list(grants)
            s["expiresAt"] = expires_at
            s["used"] = False
            s["metadata"] = meta_copy

        await self.store.transact(f"enrollment:{hash_api_key(tok)}", _enroll_tx)
        return {"token": tok, "expiresAt": expires_at}

    async def register(
        self,
        input: RegisterDeviceInput | Mapping[str, Any],
        grants: Sequence[str],
        api_key: str | None = None,
    ) -> RegisteredDevice:
        granted = validate_scopes(list(grants))
        registered = await register_device(self.devices, input, api_key)

        def _set_grants(s: dict[str, Any]) -> None:
            s["grants"] = list(granted)

        await self.store.transact(
            f"device:{canonical_id(registered.device.id)}", _set_grants
        )
        return registered

    async def consume_enrollment(
        self,
        token: str | None,
    ) -> dict[str, Any]:
        if not token or not isinstance(token, str) or len(token) > 256:
            raise forbidden("Enrollment token is required")
        now_ms = self._now()

        def _consume_tx(s: dict[str, Any]) -> dict[str, Any]:
            expires_at = s.get("expiresAt")
            if not expires_at or expires_at <= now_ms or s.get("used"):
                raise forbidden("Enrollment token is invalid, used or expired")
            s["used"] = True
            return {
                "scopes": list(s.get("scopes", [])),
                "metadata": copy.deepcopy(s.get("metadata")),
            }

        return await self.store.transact(
            f"enrollment:{hash_api_key(token)}", _consume_tx
        )


class _CommandSmsTransport:
    supports_mms: bool = True

    def __init__(
        self,
        control: ControlPlane,
        *,
        sms_store: SmsStore | None = None,
    ) -> None:
        self._control = control
        self._sms_store = sms_store

    async def send_each(
        self,
        messages: list[dict[str, Any]],
        device_id: str | None = None,
        *,
        sms_store: SmsStore | None = None,
    ) -> FcmSendResponse:
        if not device_id:
            raise ValueError("SMS delivery requires a target device")
        if not messages:
            return FcmSendResponse(
                success_count=0, failure_count=0, responses=[]
            )
        effective_sms_store = (
            sms_store if sms_store is not None else self._sms_store
        )
        target_dev = canonical_id(device_id)
        valid_indices: list[int] = []
        batch_inputs: list[dict[str, Any]] = []
        responses: list[FcmSingleResponse | None] = [None] * len(messages)
        storage_fault: BaseException | None = None

        for idx, message in enumerate(messages):
            try:
                raw_data = message.get("data") or {}
                raw_params = strict_json_loads(raw_data["smsData"])
                if not isinstance(raw_params, Mapping):
                    raise ValueError("Invalid smsData payload")
                atts = raw_params.get("attachments")
                is_mms = isinstance(atts, list) and len(atts) > 0
                cmd_type = "mms.send" if is_mms else "sms.send"
                allowed_sms_keys = (
                    (
                        "smsId",
                        "smsBatchId",
                        "message",
                        "recipients",
                        "subject",
                        "attachments",
                        "simNumber",
                    )
                    if is_mms
                    else (
                        "smsId",
                        "smsBatchId",
                        "message",
                        "recipients",
                        "simNumber",
                    )
                )
                params = {
                    k: raw_params[k]
                    for k in allowed_sms_keys
                    if k in raw_params and raw_params[k] is not None
                }
                batch_inputs.append(
                    {
                        "type": cmd_type,
                        "params": params,
                        "idempotencyKey": f"sms:{params['smsId']}",
                        "ttlMs": 86400000,
                    }
                )
                valid_indices.append(idx)
            except Exception as exc:
                responses[idx] = FcmSingleResponse(
                    success=False,
                    error=FcmErrorInfo(message=str(exc) or "Queue failed"),
                )

        if batch_inputs:
            def _map_outcomes_for(
                indices: Sequence[int],
                batch_outcomes: Sequence[
                    tuple[dict[str, Any] | None, str | None]
                ],
            ) -> None:
                for pos, orig_idx in enumerate(indices):
                    queued, err_msg = batch_outcomes[pos]
                    if queued is not None and err_msg is None:
                        responses[orig_idx] = FcmSingleResponse(
                            success=True, message_id=str(queued["id"])
                        )
                    else:
                        responses[orig_idx] = FcmSingleResponse(
                            success=False,
                            error=FcmErrorInfo(
                                message=err_msg or "Queue failed"
                            ),
                        )

            def _map_failed_for(
                indices: Sequence[int],
                err_text: str,
                *,
                err_code: str | None = None,
            ) -> None:
                err_info = FcmErrorInfo(
                    code=err_code, message=err_text or "Queue failed"
                )
                for orig_idx in indices:
                    responses[orig_idx] = FcmSingleResponse(
                        success=False, error=err_info
                    )

            def _map_recovered_for(
                indices: Sequence[int],
                inputs_subset: Sequence[Mapping[str, Any]],
                committed_map: Mapping[str, str],
            ) -> None:
                for pos, orig_idx in enumerate(indices):
                    raw_sid = inputs_subset[pos]["params"].get("smsId")
                    cid = (
                        canonical_id(raw_sid)
                        if isinstance(raw_sid, str) and is_uuid(raw_sid)
                        else ""
                    )
                    if cid in committed_map:
                        responses[orig_idx] = FcmSingleResponse(
                            success=True, message_id=committed_map[cid]
                        )
                    else:
                        responses[orig_idx] = FcmSingleResponse(
                            success=False,
                            error=FcmErrorInfo(
                                message="Command rejected during batch commit"
                            ),
                        )

            try:
                batch_outcomes = await self._control.submit_batch(
                    target_dev, batch_inputs
                )
                _map_outcomes_for(valid_indices, batch_outcomes)
            except HttpError as http_exc:
                _map_failed_for(valid_indices, str(http_exc) or "Queue failed")
            except Exception as exc:
                batch_sms_ids = [
                    str(inp["params"]["smsId"])
                    for inp in batch_inputs
                    if isinstance(inp.get("params"), Mapping)
                    and isinstance(inp["params"].get("smsId"), str)
                    and is_uuid(inp["params"].get("smsId"))
                ]
                try:
                    committed = (
                        await self._control.recover_committed_sms_commands(
                            target_dev, batch_sms_ids
                        )
                    )
                except Exception:
                    raise IndeterminateDispatchError(
                        str(exc) or "Indeterminate command dispatch"
                    ) from exc

                if len(committed) > 0:
                    _map_recovered_for(valid_indices, batch_inputs, committed)
                else:
                    retry_release_guard: Callable[[], Any] | None = None
                    try:
                        retry_indices = list(valid_indices)
                        retry_inputs = list(batch_inputs)
                        if effective_sms_store is not None:
                            acquire_fn = getattr(
                                effective_sms_store,
                                "acquire_dispatch_guard",
                                None,
                            )
                            has_active_fn = getattr(
                                effective_sms_store,
                                "has_active_dispatch",
                                None,
                            )
                            try:
                                if callable(acquire_fn):
                                    g_res = acquire_fn(target_dev)
                                    resolved_g = (
                                        await g_res
                                        if inspect.isawaitable(g_res)
                                        else g_res
                                    )
                                    retry_release_guard = (
                                        resolved_g
                                        if callable(resolved_g)
                                        else None
                                    )
                                pool_obj = getattr(
                                    effective_sms_store, "_pool", None
                                )
                                pool_max = getattr(pool_obj, "max_size", 2)
                                if callable(has_active_fn) and not (
                                    isinstance(pool_max, int) and pool_max <= 1
                                ):
                                    act_res = has_active_fn(target_dev)
                                    is_act = bool(
                                        await act_res
                                        if inspect.isawaitable(act_res)
                                        else act_res
                                    )
                                    if not is_act:
                                        raise RuntimeError(
                                            "Dispatch guard could not be verified active before retry"
                                        )
                            except asyncio.CancelledError:
                                raise
                            except Exception as guard_exc:
                                raise IndeterminateDispatchError(
                                    str(guard_exc)
                                    or str(exc)
                                    or "Indeterminate command dispatch"
                                ) from guard_exc

                            filtered_indices: list[int] = []
                            filtered_inputs: list[dict[str, Any]] = []
                            for orig_idx, inp in zip(
                                valid_indices, batch_inputs, strict=True
                            ):
                                raw_sid = inp["params"].get("smsId")
                                if not (
                                    isinstance(raw_sid, str)
                                    and is_uuid(raw_sid)
                                ):
                                    filtered_indices.append(orig_idx)
                                    filtered_inputs.append(inp)
                                    continue
                                try:
                                    sms_row = (
                                        await effective_sms_store.get_by_id(
                                            canonical_id(raw_sid)
                                        )
                                    )
                                except asyncio.CancelledError:
                                    raise
                                except Exception as get_exc:
                                    raise IndeterminateDispatchError(
                                        str(get_exc)
                                        or str(exc)
                                        or "Indeterminate command dispatch"
                                    ) from get_exc

                                if (
                                    sms_row is not None
                                    and (sms_row.status or "").strip().lower()
                                    == "pending"
                                ):
                                    filtered_indices.append(orig_idx)
                                    filtered_inputs.append(inp)
                                else:
                                    responses[orig_idx] = FcmSingleResponse(
                                        success=False,
                                        error=FcmErrorInfo(
                                            code="DISPATCH_INTERRUPTED",
                                            message=str(exc)
                                            or "SMS dispatch was interrupted before command queueing completed",
                                        ),
                                    )
                            retry_indices = filtered_indices
                            retry_inputs = filtered_inputs

                        if not retry_inputs:
                            storage_fault = exc
                        else:
                            try:
                                retry_outcomes = (
                                    await self._control.submit_batch(
                                        target_dev, retry_inputs
                                    )
                                )
                                _map_outcomes_for(
                                    retry_indices, retry_outcomes
                                )
                            except HttpError as retry_http_exc:
                                _map_failed_for(
                                    retry_indices,
                                    str(retry_http_exc) or "Queue failed",
                                )
                            except Exception as retry_exc:
                                retry_sms_ids = [
                                    str(inp["params"]["smsId"])
                                    for inp in retry_inputs
                                    if isinstance(inp.get("params"), Mapping)
                                    and isinstance(
                                        inp["params"].get("smsId"), str
                                    )
                                    and is_uuid(inp["params"].get("smsId"))
                                ]
                                try:
                                    committed2 = await self._control.recover_committed_sms_commands(
                                        target_dev, retry_sms_ids
                                    )
                                except Exception:
                                    raise IndeterminateDispatchError(
                                        str(retry_exc)
                                        or "Indeterminate command dispatch"
                                    ) from retry_exc

                                if len(committed2) > 0:
                                    _map_recovered_for(
                                        retry_indices,
                                        retry_inputs,
                                        committed2,
                                    )
                                else:
                                    storage_fault = retry_exc
                                    _map_failed_for(
                                        retry_indices,
                                        str(retry_exc)
                                        or "SMS dispatch was interrupted before command queueing completed",
                                        err_code="DISPATCH_INTERRUPTED",
                                    )
                    finally:
                        if callable(retry_release_guard):
                            try:
                                rel_res = retry_release_guard()
                                if inspect.isawaitable(rel_res):
                                    await rel_res
                            except Exception:
                                pass

        final_responses = [
            r
            if r is not None
            else FcmSingleResponse(
                success=False, error=FcmErrorInfo(message="Queue failed")
            )
            for r in responses
        ]
        success_count = sum(1 for r in final_responses if r.success)
        return FcmSendResponse(
            success_count=success_count,
            failure_count=len(final_responses) - success_count,
            responses=final_responses,
            storage_error=storage_fault if success_count == 0 else None,
        )


def create_command_transport(
    control: ControlPlane,
    *,
    sms_store: SmsStore | None = None,
) -> SmsTransport:
    return _CommandSmsTransport(control, sms_store=sms_store)


__all__ = [
    "ALL_SCOPES",
    "CAPABILITY_SCOPES",
    "COMMAND_TYPES",
    "ControlPlane",
    "DATA_APP_PACKAGE_RE",
    "DATA_STREAM_ID_RE",
    "DISPATCHED_L1_HARD_CAP",
    "DISPATCHED_L1_SPILL_THRESHOLD",
    "DISPATCHED_PAGE_TTL_MS",
    "DISPATCHED_SPILL_CHUNK",
    "DeviceEventType",
    "ENROLLMENT_TOKEN_RE",
    "EVENT_TYPES",
    "MAX_COMMAND_BYTES",
    "MAX_DISPATCHED_PAGES",
    "MAX_EVENT_BYTES",
    "MAX_HEALTH_BYTES",
    "MAX_RESULT_BYTES",
    "PROTECTED_DELETE_ROOTS",
    "SCREEN_SESSION_ID_RE",
    "Scope",
    "create_command_transport",
    "normalize_posix_path",
    "require_allowed_keys",
    "require_object",
    "scope_of",
    "scopes",
    "setup_link",
    "sign_command_envelope",
    "validate_command",
    "validate_scopes",
    "verify_command_delivery",
    "wake_message",
]
