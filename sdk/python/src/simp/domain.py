from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from datetime import datetime, timezone
import json
import math
import re
from typing import Any, Generic, Literal, TypeGuard, TypeVar

from .errors import bad_request

T = TypeVar("T")

UUID_RE = re.compile(
    r"\A[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\Z",
    re.IGNORECASE,
)

MAX_SIM_NUMBER = 8
PG_INT4_MIN = -2_147_483_648
PG_INT4_MAX = 2_147_483_647
PG_INT8_MIN = -9_223_372_036_854_775_808
PG_INT8_MAX = 9_223_372_036_854_775_807
LONE_SURROGATE_RE = re.compile(r"[\ud800-\udfff]")

_PRIVATE_FIELDS = frozenset(
    {
        "apiKeyHash",
        "signingSecret",
        "webhooksEnqueued",
        "evictedCommands",
        "smsExpiredReconciled",
        "smsDispatchedRecorded",
        "expiredSmsBacklog",
        "dispatchedSmsIds",
        "dispatchedSmsPages",
        "dispatchedSmsNextPage",
    }
)


def is_int(value: Any) -> TypeGuard[int]:
    """True for Python ints excluding booleans (since bool subclasses int)."""
    return isinstance(value, int) and not isinstance(value, bool)


def has_invalid_text(value: str) -> bool:
    """True if `value` contains NUL bytes or lone UTF-16 surrogates (invalid in PostgreSQL text/jsonb)."""
    return "\x00" in value or bool(LONE_SURROGATE_RE.search(value))


def is_pg_int4(
    value: Any,
    *,
    min_val: int = PG_INT4_MIN,
    max_val: int = PG_INT4_MAX,
) -> TypeGuard[int]:
    """True for non-bool ints within PostgreSQL signed 32-bit INTEGER bounds."""
    return is_int(value) and min_val <= value <= max_val


def validate_json_value(
    value: Any,
    field_name: str = "payload",
    *,
    max_depth: int = 300,
) -> None:
    """Recursively validate a JSON value for PostgreSQL text/jsonb safety.

    Rejects NUL bytes, lone UTF-16 surrogates, non-finite floats (NaN/Infinity),
    non-string object keys, oversized integers, non-JSON types, and excessive nesting
    with 400 Bad Request.
    """
    stack: list[tuple[Any, int]] = [(value, 0)]
    while stack:
        current, depth = stack.pop()
        if depth > max_depth:
            raise bad_request(f"Invalid {field_name}: nesting too deep")
        if current is None or isinstance(current, bool):
            continue
        if isinstance(current, int):
            if current.bit_length() > 14000:
                raise bad_request(f"Invalid {field_name}: integer too large")
            continue
        if isinstance(current, float):
            if not math.isfinite(current):
                raise bad_request(f"Invalid {field_name}: non-finite number")
            continue
        if isinstance(current, str):
            if has_invalid_text(current):
                raise bad_request(f"Invalid {field_name}: invalid characters")
            continue
        if isinstance(current, (list, tuple)):
            for item in current:
                stack.append((item, depth + 1))
            continue
        if isinstance(current, Mapping):
            for k, v in current.items():
                if not isinstance(k, str) or has_invalid_text(k):
                    raise bad_request(f"Invalid {field_name}: invalid object key")
                stack.append((v, depth + 1))
            continue
        raise bad_request(f"Invalid {field_name}: unsupported value type")


def is_uuid(value: Any) -> TypeGuard[str]:
    return isinstance(value, str) and bool(UUID_RE.fullmatch(value))


def canonical_id(value: T) -> T:
    if isinstance(value, str) and UUID_RE.fullmatch(value):
        return value.lower()  # type: ignore[return-value]
    return value


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def ensure_utc(dt: datetime) -> datetime:
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def format_iso(dt: datetime) -> str:
    utc_dt = ensure_utc(dt)
    if utc_dt.microsecond % 1000 == 0:
        return utc_dt.isoformat(timespec="milliseconds").replace("+00:00", "Z")
    return utc_dt.isoformat().replace("+00:00", "Z")


def parse_iso(value: str | datetime) -> datetime:
    if isinstance(value, datetime):
        return ensure_utc(value)
    if not isinstance(value, str) or not value:
        raise ValueError("Invalid ISO-8601 timestamp")
    normalized = value[:-1] + "+00:00" if value.endswith(("Z", "z")) else value
    parsed = datetime.fromisoformat(normalized)
    return ensure_utc(parsed)


def parse_optional_iso(value: str | datetime | None) -> datetime | None:
    if value is None:
        return None
    return parse_iso(value)


def get_recipients_preview(recipients: Sequence[str]) -> str | None:
    count = len(recipients)
    if count == 0:
        return None
    if count == 1:
        return recipients[0]
    if count == 2:
        return f"{recipients[0]} and {recipients[1]}"
    if count == 3:
        return f"{recipients[0]}, {recipients[1]}, and {recipients[2]}"
    return f"{recipients[0]}, {recipients[1]}, and {count - 2} others"


def normalize_recipients(value: Any) -> list[str] | None:
    if not isinstance(value, (list, tuple)) or len(value) == 0:
        return None
    out: list[str] = []
    for item in value:
        if isinstance(item, str):
            cleaned = re.sub(r"\s+", "", item)
            if cleaned:
                out.append(cleaned)
    return out if out else None


def parse_sim_number(value: Any) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if 1 <= value <= MAX_SIM_NUMBER else None
    if isinstance(value, str):
        trimmed = value.strip()
        if re.fullmatch(r"[0-9]+", trimmed) and len(trimmed) <= 4:
            parsed = int(trimmed)
            return parsed if 1 <= parsed <= MAX_SIM_NUMBER else None
    return None


@dataclass(slots=True)
class Device:
    id: str
    enabled: bool
    fcm_token: str | None
    api_key_hash: str | None = None
    brand: str | None = None
    manufacturer: str | None = None
    model: str | None = None
    serial: str | None = None
    build_id: str | None = None
    os: str | None = None
    os_version: str | None = None
    app_version_name: str | None = None
    app_version_code: int | None = None
    sim_card_count: int | None = None
    sent_sms_count: int = 0
    received_sms_count: int = 0
    created_at: datetime = field(default_factory=utc_now)
    updated_at: datetime = field(default_factory=utc_now)

    def to_wire(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "enabled": self.enabled,
            "fcmToken": self.fcm_token,
            "apiKeyHash": self.api_key_hash,
            "brand": self.brand,
            "manufacturer": self.manufacturer,
            "model": self.model,
            "serial": self.serial,
            "buildId": self.build_id,
            "os": self.os,
            "osVersion": self.os_version,
            "appVersionName": self.app_version_name,
            "appVersionCode": self.app_version_code,
            "simCardCount": self.sim_card_count,
            "sentSmsCount": self.sent_sms_count,
            "receivedSmsCount": self.received_sms_count,
            "createdAt": format_iso(self.created_at),
            "updatedAt": format_iso(self.updated_at),
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> Device:
        return cls(
            id=str(data["id"]),
            enabled=bool(data["enabled"]),
            fcm_token=data.get("fcmToken"),
            api_key_hash=data.get("apiKeyHash"),
            brand=data.get("brand"),
            manufacturer=data.get("manufacturer"),
            model=data.get("model"),
            serial=data.get("serial"),
            build_id=data.get("buildId"),
            os=data.get("os"),
            os_version=data.get("osVersion"),
            app_version_name=data.get("appVersionName"),
            app_version_code=data.get("appVersionCode"),
            sim_card_count=data.get("simCardCount"),
            sent_sms_count=int(data.get("sentSmsCount", 0)),
            received_sms_count=int(data.get("receivedSmsCount", 0)),
            created_at=parse_iso(data["createdAt"]),
            updated_at=parse_iso(data["updatedAt"]),
        )


@dataclass(slots=True)
class RegisteredDevice:
    device: Device
    api_key: str

    def to_wire(self) -> dict[str, Any]:
        wire = public_data(self.device.to_wire())
        wire["apiKey"] = self.api_key
        return wire


@dataclass(slots=True)
class MmsAttachment:
    id: str
    content_type: str
    name: str | None
    size: int

    def to_wire(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "contentType": self.content_type,
            "name": self.name,
            "size": self.size,
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> MmsAttachment:
        return cls(
            id=str(data["id"]),
            content_type=str(data["contentType"]),
            name=data.get("name"),
            size=int(data["size"]),
        )


@dataclass(slots=True)
class MmsAttachmentInput:
    content_type: str
    data: str
    name: str | None = None

    def to_wire(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "contentType": self.content_type,
            "data": self.data,
        }
        if self.name is not None:
            out["name"] = self.name
        return out


@dataclass(slots=True)
class Media:
    id: str
    device_id: str
    content_type: str
    name: str | None
    size: int
    data: str
    created_at: datetime = field(default_factory=utc_now)

    def to_wire(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "deviceId": self.device_id,
            "contentType": self.content_type,
            "name": self.name,
            "size": self.size,
            "data": self.data,
            "createdAt": format_iso(self.created_at),
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> Media:
        return cls(
            id=str(data["id"]),
            device_id=str(data["deviceId"]),
            content_type=str(data["contentType"]),
            name=data.get("name"),
            size=int(data["size"]),
            data=str(data["data"]),
            created_at=parse_iso(data["createdAt"]),
        )


@dataclass(slots=True)
class StoredMedia:
    id: str
    device_id: str
    content_type: str
    name: str | None
    size: int
    data: bytes
    created_at: datetime = field(default_factory=utc_now)


@dataclass(slots=True)
class SmsBatch:
    id: str
    device_id: str
    message: str | None
    recipient_count: int | None
    recipient_preview: str | None
    status: str = "pending"
    error: str | None = None
    completed_at: datetime | None = None
    success_count: int = 0
    failure_count: int = 0
    created_at: datetime = field(default_factory=utc_now)
    updated_at: datetime = field(default_factory=utc_now)

    def to_wire(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "deviceId": self.device_id,
            "message": self.message,
            "recipientCount": self.recipient_count,
            "recipientPreview": self.recipient_preview,
            "status": self.status,
            "error": self.error,
            "completedAt": format_iso(self.completed_at) if self.completed_at else None,
            "successCount": self.success_count,
            "failureCount": self.failure_count,
            "createdAt": format_iso(self.created_at),
            "updatedAt": format_iso(self.updated_at),
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> SmsBatch:
        return cls(
            id=str(data["id"]),
            device_id=str(data["deviceId"]),
            message=data.get("message"),
            recipient_count=data.get("recipientCount"),
            recipient_preview=data.get("recipientPreview"),
            status=str(data["status"]),
            error=data.get("error"),
            completed_at=parse_optional_iso(data.get("completedAt")),
            success_count=int(data.get("successCount", 0)),
            failure_count=int(data.get("failureCount", 0)),
            created_at=parse_iso(data["createdAt"]),
            updated_at=parse_iso(data["updatedAt"]),
        )


SmsType = Literal["SENT", "RECEIVED"]


@dataclass(slots=True)
class Sms:
    id: str
    device_id: str
    type: SmsType
    status: str
    sms_batch_id: str | None = None
    message: str | None = None
    subject: str | None = None
    attachments: list[MmsAttachment] | None = None
    sender: str | None = None
    recipient: str | None = None
    received_at: datetime | None = None
    requested_at: datetime | None = None
    sent_at: datetime | None = None
    delivered_at: datetime | None = None
    failed_at: datetime | None = None
    error_code: str | None = None
    error_message: str | None = None
    metadata: dict[str, Any] | None = None
    created_at: datetime = field(default_factory=utc_now)
    updated_at: datetime = field(default_factory=utc_now)

    def to_wire(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "deviceId": self.device_id,
            "smsBatchId": self.sms_batch_id,
            "message": self.message,
            "subject": self.subject,
            "attachments": (
                [a.to_wire() for a in self.attachments]
                if self.attachments is not None
                else None
            ),
            "type": self.type,
            "sender": self.sender,
            "recipient": self.recipient,
            "status": self.status,
            "receivedAt": format_iso(self.received_at) if self.received_at else None,
            "requestedAt": format_iso(self.requested_at) if self.requested_at else None,
            "sentAt": format_iso(self.sent_at) if self.sent_at else None,
            "deliveredAt": format_iso(self.delivered_at) if self.delivered_at else None,
            "failedAt": format_iso(self.failed_at) if self.failed_at else None,
            "errorCode": self.error_code,
            "errorMessage": self.error_message,
            "metadata": self.metadata,
            "createdAt": format_iso(self.created_at),
            "updatedAt": format_iso(self.updated_at),
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> Sms:
        raw_atts = data.get("attachments")
        attachments = (
            [MmsAttachment.from_wire(a) for a in raw_atts]
            if isinstance(raw_atts, list)
            else None
        )
        return cls(
            id=str(data["id"]),
            device_id=str(data["deviceId"]),
            sms_batch_id=data.get("smsBatchId"),
            message=data.get("message"),
            subject=data.get("subject"),
            attachments=attachments,
            type=data["type"],
            sender=data.get("sender"),
            recipient=data.get("recipient"),
            status=str(data["status"]),
            received_at=parse_optional_iso(data.get("receivedAt")),
            requested_at=parse_optional_iso(data.get("requestedAt")),
            sent_at=parse_optional_iso(data.get("sentAt")),
            delivered_at=parse_optional_iso(data.get("deliveredAt")),
            failed_at=parse_optional_iso(data.get("failedAt")),
            error_code=data.get("errorCode"),
            error_message=data.get("errorMessage"),
            metadata=data.get("metadata"),
            created_at=parse_iso(data["createdAt"]),
            updated_at=parse_iso(data["updatedAt"]),
        )


@dataclass(slots=True)
class SmsBatchWithMessages:
    batch: SmsBatch
    messages: list[Sms]

    def to_wire(self) -> dict[str, Any]:
        return {
            "batch": self.batch.to_wire(),
            "messages": [m.to_wire() for m in self.messages],
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> SmsBatchWithMessages:
        return cls(
            batch=SmsBatch.from_wire(data["batch"]),
            messages=[Sms.from_wire(m) for m in data["messages"]],
        )


@dataclass(slots=True)
class WebhookSubscription:
    id: str
    is_active: bool
    events: list[str]
    delivery_url: str
    signing_secret: str = ""
    successful_delivery_count: int = 0
    delivery_failure_count: int = 0
    delivery_attempt_count: int = 0
    last_delivery_attempt_at: datetime | None = None
    last_delivery_success_at: datetime | None = None
    last_delivery_failure_at: datetime | None = None
    created_at: datetime = field(default_factory=utc_now)
    updated_at: datetime = field(default_factory=utc_now)

    def to_wire(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "isActive": self.is_active,
            "events": list(self.events),
            "deliveryUrl": self.delivery_url,
            "signingSecret": self.signing_secret,
            "successfulDeliveryCount": self.successful_delivery_count,
            "deliveryFailureCount": self.delivery_failure_count,
            "deliveryAttemptCount": self.delivery_attempt_count,
            "lastDeliveryAttemptAt": (
                format_iso(self.last_delivery_attempt_at)
                if self.last_delivery_attempt_at
                else None
            ),
            "lastDeliverySuccessAt": (
                format_iso(self.last_delivery_success_at)
                if self.last_delivery_success_at
                else None
            ),
            "lastDeliveryFailureAt": (
                format_iso(self.last_delivery_failure_at)
                if self.last_delivery_failure_at
                else None
            ),
            "createdAt": format_iso(self.created_at),
            "updatedAt": format_iso(self.updated_at),
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> WebhookSubscription:
        return cls(
            id=str(data["id"]),
            is_active=bool(data["isActive"]),
            events=[str(e) for e in data["events"]],
            delivery_url=str(data["deliveryUrl"]),
            signing_secret=str(data.get("signingSecret", "")),
            successful_delivery_count=int(data.get("successfulDeliveryCount", 0)),
            delivery_failure_count=int(data.get("deliveryFailureCount", 0)),
            delivery_attempt_count=int(data.get("deliveryAttemptCount", 0)),
            last_delivery_attempt_at=parse_optional_iso(data.get("lastDeliveryAttemptAt")),
            last_delivery_success_at=parse_optional_iso(data.get("lastDeliverySuccessAt")),
            last_delivery_failure_at=parse_optional_iso(data.get("lastDeliveryFailureAt")),
            created_at=parse_iso(data["createdAt"]),
            updated_at=parse_iso(data["updatedAt"]),
        )


@dataclass(slots=True)
class WebhookNotification:
    id: str
    webhook_subscription_id: str
    event: str
    payload: dict[str, Any]
    sms_id: str | None = None
    delivered_at: datetime | None = None
    last_delivery_attempt_at: datetime | None = None
    next_delivery_attempt_at: datetime | None = None
    delivery_attempt_count: int = 0
    delivery_attempt_aborted_at: datetime | None = None
    created_at: datetime = field(default_factory=utc_now)
    updated_at: datetime = field(default_factory=utc_now)

    def to_wire(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "webhookSubscriptionId": self.webhook_subscription_id,
            "event": self.event,
            "payload": self.payload,
            "smsId": self.sms_id,
            "deliveredAt": format_iso(self.delivered_at) if self.delivered_at else None,
            "lastDeliveryAttemptAt": (
                format_iso(self.last_delivery_attempt_at)
                if self.last_delivery_attempt_at
                else None
            ),
            "nextDeliveryAttemptAt": (
                format_iso(self.next_delivery_attempt_at)
                if self.next_delivery_attempt_at
                else None
            ),
            "deliveryAttemptCount": self.delivery_attempt_count,
            "deliveryAttemptAbortedAt": (
                format_iso(self.delivery_attempt_aborted_at)
                if self.delivery_attempt_aborted_at
                else None
            ),
            "createdAt": format_iso(self.created_at),
            "updatedAt": format_iso(self.updated_at),
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> WebhookNotification:
        return cls(
            id=str(data["id"]),
            webhook_subscription_id=str(data["webhookSubscriptionId"]),
            event=str(data["event"]),
            payload=dict(data["payload"]),
            sms_id=data.get("smsId"),
            delivered_at=parse_optional_iso(data.get("deliveredAt")),
            last_delivery_attempt_at=parse_optional_iso(data.get("lastDeliveryAttemptAt")),
            next_delivery_attempt_at=parse_optional_iso(data.get("nextDeliveryAttemptAt")),
            delivery_attempt_count=int(data.get("deliveryAttemptCount", 0)),
            delivery_attempt_aborted_at=parse_optional_iso(
                data.get("deliveryAttemptAbortedAt")
            ),
            created_at=parse_iso(data["createdAt"]),
            updated_at=parse_iso(data["updatedAt"]),
        )


@dataclass(slots=True)
class PageMeta:
    page: int
    limit: int
    total: int
    total_pages: int

    def to_wire(self) -> dict[str, Any]:
        return {
            "page": self.page,
            "limit": self.limit,
            "total": self.total,
            "totalPages": self.total_pages,
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> PageMeta:
        return cls(
            page=int(data["page"]),
            limit=int(data["limit"]),
            total=int(data["total"]),
            total_pages=int(data["totalPages"]),
        )


@dataclass(slots=True)
class Paginated(Generic[T]):
    meta: PageMeta
    data: list[T]

    def to_wire(self) -> dict[str, Any]:
        return {
            "meta": self.meta.to_wire(),
            "data": [to_wire(item) for item in self.data],
        }


@dataclass(slots=True)
class Stats:
    total_sent_sms_count: int
    total_received_sms_count: int
    total_device_count: int

    def to_wire(self) -> dict[str, Any]:
        return {
            "totalSentSmsCount": self.total_sent_sms_count,
            "totalReceivedSmsCount": self.total_received_sms_count,
            "totalDeviceCount": self.total_device_count,
        }

    @classmethod
    def from_wire(cls, data: Mapping[str, Any]) -> Stats:
        return cls(
            total_sent_sms_count=int(data["totalSentSmsCount"]),
            total_received_sms_count=int(data["totalReceivedSmsCount"]),
            total_device_count=int(data["totalDeviceCount"]),
        )


def to_wire(value: Any) -> Any:
    """Recursively convert domain models and datetimes into wire-ready JSON primitives."""
    if hasattr(value, "to_wire") and callable(value.to_wire):
        return value.to_wire()
    if isinstance(value, datetime):
        return format_iso(value)
    if isinstance(value, (list, tuple)):
        out_list: list[Any] = []
        for v in value:
            out_list.append(to_wire(v))
        return out_list
    if isinstance(value, Mapping):
        out_dict: dict[str, Any] = {}
        for k, v in value.items():
            out_dict[str(k)] = to_wire(v)
        return out_dict
    return value


def _reject_json_constant(constant: str) -> Any:
    raise ValueError(f"Non-standard JSON constant: {constant}")


def strict_json_loads(raw: str | bytes | bytearray) -> Any:
    """Parse RFC 8259 JSON strictly, rejecting NaN, Infinity, and -Infinity."""
    text = raw.decode("utf-8") if isinstance(raw, (bytes, bytearray)) else raw
    try:
        return json.loads(text, parse_constant=_reject_json_constant)
    except RecursionError as exc:
        raise ValueError("JSON nesting too deep") from exc


def compact_json_dumps(value: Any) -> str:
    """Serialize RFC 8259 JSON compactly, rejecting NaN, Infinity, and -Infinity."""
    try:
        return json.dumps(
            value,
            separators=(",", ":"),
            ensure_ascii=False,
            allow_nan=False,
        )
    except RecursionError as exc:
        raise ValueError("JSON nesting too deep") from exc


def public_data(data: Any) -> Any:
    """Convert to wire primitives and recursively strip write-only / secret fields."""
    wire = to_wire(data)
    return _strip_private_wire(wire)


def _strip_private_wire(wire: Any) -> Any:
    if isinstance(wire, list):
        out_list: list[Any] = []
        for item in wire:
            out_list.append(_strip_private_wire(item))
        return out_list
    if isinstance(wire, Mapping):
        out_dict: dict[str, Any] = {}
        for k, v in wire.items():
            if k not in _PRIVATE_FIELDS:
                out_dict[k] = _strip_private_wire(v)
        return out_dict
    return wire
