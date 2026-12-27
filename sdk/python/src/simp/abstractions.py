from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable, Sequence
import copy
from dataclasses import dataclass, field
from datetime import datetime
import math
from typing import Any, Final, Protocol, TypeVar, Union, runtime_checkable
import uuid

from .domain import (
    PG_INT4_MAX,
    Device,
    MmsAttachment,
    PageMeta,
    Paginated,
    Sms,
    SmsBatch,
    SmsType,
    StoredMedia,
    WebhookNotification,
    WebhookSubscription,
    canonical_id,
    ensure_utc,
    is_uuid,
    utc_now,
)
from .errors import HttpError

T = TypeVar("T")


class _UnsetType:
    """Sentinel distinguishing omitted partial-update fields from explicit None."""

    __slots__ = ()

    def __repr__(self) -> str:
        return "UNSET"

    def __bool__(self) -> bool:
        return False


UNSET: Final[_UnsetType] = _UnsetType()
MaybeUnset = Union[T, _UnsetType]


@dataclass(slots=True)
class NewDevice:
    enabled: bool
    fcm_token: str
    api_key_hash: str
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


@dataclass(slots=True)
class DeviceUpdate:
    enabled: MaybeUnset[bool] = UNSET
    api_key_hash: MaybeUnset[None] = UNSET
    fcm_token: MaybeUnset[str | None] = UNSET
    brand: MaybeUnset[str | None] = UNSET
    manufacturer: MaybeUnset[str | None] = UNSET
    model: MaybeUnset[str | None] = UNSET
    serial: MaybeUnset[str | None] = UNSET
    build_id: MaybeUnset[str | None] = UNSET
    os: MaybeUnset[str | None] = UNSET
    os_version: MaybeUnset[str | None] = UNSET
    app_version_name: MaybeUnset[str | None] = UNSET
    app_version_code: MaybeUnset[int | None] = UNSET
    sim_card_count: MaybeUnset[int | None] = UNSET


@dataclass(slots=True)
class NewSmsBatch:
    device_id: str
    message: str | None
    recipient_count: int | None
    recipient_preview: str | None
    status: str = "pending"


@dataclass(slots=True)
class SmsBatchUpdate:
    status: MaybeUnset[str] = UNSET
    error: MaybeUnset[str | None] = UNSET
    completed_at: MaybeUnset[datetime | None] = UNSET
    success_count: MaybeUnset[int] = UNSET
    failure_count: MaybeUnset[int] = UNSET


@dataclass(slots=True)
class NewSms:
    device_id: str
    message: str | None
    type: SmsType
    sms_batch_id: str | None = None
    subject: str | None = None
    attachments: list[MmsAttachment] | None = None
    recipient: str | None = None
    sender: str | None = None
    status: str | None = None
    metadata: dict[str, Any] | None = None
    received_at: datetime | None = None
    requested_at: datetime | None = None
    id: str | None = None


@dataclass(slots=True)
class NewMedia:
    device_id: str
    content_type: str
    name: str | None
    data: bytes


@dataclass(slots=True)
class SmsUpdate:
    status: MaybeUnset[str] = UNSET
    sent_at: MaybeUnset[datetime | None] = UNSET
    delivered_at: MaybeUnset[datetime | None] = UNSET
    failed_at: MaybeUnset[datetime | None] = UNSET
    error_code: MaybeUnset[str | None] = UNSET
    error_message: MaybeUnset[str | None] = UNSET


@dataclass(slots=True)
class ListSmsOptions:
    type: str | None = None
    page: int | None = None
    limit: int | None = None


@dataclass(slots=True)
class NewWebhookSubscription:
    events: list[str]
    delivery_url: str
    signing_secret: str
    is_active: bool = True


@dataclass(slots=True)
class WebhookSubscriptionUpdate:
    is_active: MaybeUnset[bool] = UNSET
    events: MaybeUnset[list[str]] = UNSET
    delivery_url: MaybeUnset[str] = UNSET
    signing_secret: MaybeUnset[str] = UNSET


@dataclass(slots=True)
class NewWebhookNotification:
    webhook_subscription_id: str
    event: str
    payload: dict[str, Any]
    sms_id: str | None = None
    next_delivery_attempt_at: datetime | None = None


@dataclass(slots=True)
class WebhookNotificationUpdate:
    delivered_at: MaybeUnset[datetime | None] = UNSET
    last_delivery_attempt_at: MaybeUnset[datetime | None] = UNSET
    next_delivery_attempt_at: MaybeUnset[datetime | None] = UNSET
    delivery_attempt_count: MaybeUnset[int] = UNSET
    delivery_attempt_aborted_at: MaybeUnset[datetime | None] = UNSET


@dataclass(slots=True)
class ListNotificationsOptions:
    page: int | None = None
    limit: int | None = None
    webhook_subscription_id: str | None = None
    event: str | None = None


@dataclass(slots=True)
class StatsTotals:
    total_sent: int
    total_received: int
    total_devices: int


@runtime_checkable
class DeviceStore(Protocol):
    async def create(self, input: NewDevice) -> Device: ...
    async def get_by_id(self, id: str) -> Device | None: ...
    async def get_by_api_key_hash(self, api_key_hash: str) -> Device | None: ...
    async def update(self, id: str, patch: DeviceUpdate) -> Device | None: ...
    async def list(self) -> list[Device]: ...
    async def increment_sent_count(self, id: str, by: int) -> None: ...
    async def increment_received_count(self, id: str, by: int) -> None: ...
    async def totals(self) -> StatsTotals: ...


@runtime_checkable
class SmsStore(Protocol):
    """Storage contract for `SmsBatch`, `Sms`, and MMS media rows.

    Optional cross-process dispatch-guard extensions (checked dynamically via
    ``getattr`` so custom/in-memory stores remain compatible without them):
    - ``async def acquire_dispatch_guard(self, device_id: str) -> Callable[[], Awaitable[None]]``
    - ``async def has_active_dispatch(self, device_id: str) -> bool``
    """

    async def create_batch(self, input: NewSmsBatch) -> SmsBatch: ...
    async def get_batch_by_id(self, id: str) -> SmsBatch | None: ...
    async def update_batch(self, id: str, patch: SmsBatchUpdate) -> SmsBatch | None: ...
    async def create(self, input: NewSms) -> Sms: ...
    async def get_by_id(self, id: str) -> Sms | None: ...
    async def update(self, id: str, patch: SmsUpdate) -> Sms | None: ...
    async def list_by_device(
        self, device_id: str, opts: ListSmsOptions | None = None
    ) -> Paginated[Sms]: ...
    async def list_for_batch(self, batch_id: str) -> list[Sms]: ...
    async def save_media(self, input: NewMedia) -> MmsAttachment: ...
    async def get_media(self, id: str) -> StoredMedia | None: ...


@runtime_checkable
class DispatchGuardSmsStore(Protocol):
    """Optional cross-process live-dispatch guard methods on `SmsStore`."""

    async def acquire_dispatch_guard(
        self, device_id: str
    ) -> Callable[[], Awaitable[None]]: ...
    async def has_active_dispatch(self, device_id: str) -> bool: ...


@runtime_checkable
class WebhookStore(Protocol):
    async def create_subscription(
        self, input: NewWebhookSubscription
    ) -> WebhookSubscription: ...
    async def get_subscription(self, id: str) -> WebhookSubscription | None: ...
    async def list_subscriptions(self) -> list[WebhookSubscription]: ...
    async def update_subscription(
        self, id: str, patch: WebhookSubscriptionUpdate
    ) -> WebhookSubscription | None: ...
    async def list_active_subscriptions_for_event(
        self, event: str
    ) -> list[WebhookSubscription]: ...
    async def increment_subscription_delivery_stats(
        self, id: str, ok: bool
    ) -> None: ...
    async def create_notification(
        self, input: NewWebhookNotification
    ) -> WebhookNotification: ...
    async def list_notifications(
        self, opts: ListNotificationsOptions | None = None
    ) -> Paginated[WebhookNotification]: ...
    async def list_due_notifications(self, limit: int) -> list[WebhookNotification]: ...
    async def update_notification(
        self, id: str, patch: WebhookNotificationUpdate
    ) -> None: ...


@dataclass(slots=True)
class Stores:
    devices: DeviceStore
    sms: SmsStore
    webhooks: WebhookStore


@runtime_checkable
class StateStore(Protocol):
    async def transact(self, key: str, mutate: Callable[[dict[str, Any]], T]) -> T: ...
    async def read(self, key: str, view: Callable[[dict[str, Any]], T]) -> T: ...


# ──────────────────────────────────────────────────────────────────────────
# Task-safe in-memory store implementations (reference & testing)
# ──────────────────────────────────────────────────────────────────────────


_SMS_STATUS_RANK: Final[dict[str, int]] = {
    "pending": 0,
    "sent": 1,
    "delivered": 2,
    "failed": 2,
}
_SMS_TERMINAL_STATUSES: Final[frozenset[str]] = frozenset({"delivered", "failed"})


def _clamp_page(page: int | None, limit: int | None) -> tuple[int, int]:
    p = max(1, page if page is not None else 1)
    lim = min(200, max(1, limit if limit is not None else 50))
    return p, lim


class MemoryDeviceStore:
    def __init__(self) -> None:
        self._lock = asyncio.Lock()
        self._rows: dict[str, Device] = {}

    async def create(self, input: NewDevice) -> Device:
        async with self._lock:
            now = utc_now()
            dev_id = str(uuid.uuid4())
            row = Device(
                id=dev_id,
                enabled=input.enabled,
                fcm_token=input.fcm_token,
                api_key_hash=input.api_key_hash,
                brand=input.brand,
                manufacturer=input.manufacturer,
                model=input.model,
                serial=input.serial,
                build_id=input.build_id,
                os=input.os,
                os_version=input.os_version,
                app_version_name=input.app_version_name,
                app_version_code=input.app_version_code,
                sim_card_count=input.sim_card_count,
                sent_sms_count=0,
                received_sms_count=0,
                created_at=now,
                updated_at=now,
            )
            self._rows[dev_id] = row
            return copy.deepcopy(row)

    async def get_by_id(self, id: str) -> Device | None:
        async with self._lock:
            row = self._rows.get(canonical_id(id))
            return copy.deepcopy(row) if row is not None else None

    async def get_by_api_key_hash(self, api_key_hash: str) -> Device | None:
        async with self._lock:
            for row in self._rows.values():
                if row.api_key_hash is not None and row.api_key_hash == api_key_hash:
                    return copy.deepcopy(row)
            return None

    async def update(self, id: str, patch: DeviceUpdate) -> Device | None:
        async with self._lock:
            row = self._rows.get(canonical_id(id))
            if row is None:
                return None
            if (
                not isinstance(patch.enabled, _UnsetType)
                and patch.enabled is True
                and not row.api_key_hash
            ):
                raise HttpError(
                    409, "The device key was revoked; enroll the phone again"
                )
            for field_name in (
                "enabled",
                "api_key_hash",
                "fcm_token",
                "brand",
                "manufacturer",
                "model",
                "serial",
                "build_id",
                "os",
                "os_version",
                "app_version_name",
                "app_version_code",
                "sim_card_count",
            ):
                val = getattr(patch, field_name)
                if not isinstance(val, _UnsetType):
                    setattr(row, field_name, val)
            row.updated_at = utc_now()
            return copy.deepcopy(row)

    async def list(self) -> list[Device]:
        async with self._lock:
            return [copy.deepcopy(r) for r in self._rows.values()]

    async def increment_sent_count(self, id: str, by: int) -> None:
        async with self._lock:
            row = self._rows.get(canonical_id(id))
            if row is not None:
                row.sent_sms_count += by
                row.updated_at = utc_now()

    async def increment_received_count(self, id: str, by: int) -> None:
        async with self._lock:
            row = self._rows.get(canonical_id(id))
            if row is not None:
                row.received_sms_count += by
                row.updated_at = utc_now()

    async def totals(self) -> StatsTotals:
        async with self._lock:
            total_sent = sum(r.sent_sms_count for r in self._rows.values())
            total_received = sum(r.received_sms_count for r in self._rows.values())
            return StatsTotals(
                total_sent=total_sent,
                total_received=total_received,
                total_devices=len(self._rows),
            )


class MemorySmsStore:
    def __init__(self) -> None:
        self._lock = asyncio.Lock()
        self._batches: dict[str, SmsBatch] = {}
        self._sms: dict[str, tuple[int, Sms]] = {}
        self._media: dict[str, StoredMedia] = {}
        self._seq = 0

    async def create_batch(self, input: NewSmsBatch) -> SmsBatch:
        async with self._lock:
            now = utc_now()
            batch_id = str(uuid.uuid4())
            row = SmsBatch(
                id=batch_id,
                device_id=canonical_id(input.device_id),
                message=input.message,
                recipient_count=input.recipient_count,
                recipient_preview=input.recipient_preview,
                status=input.status or "pending",
                error=None,
                completed_at=None,
                success_count=0,
                failure_count=0,
                created_at=now,
                updated_at=now,
            )
            self._batches[batch_id] = row
            return copy.deepcopy(row)

    async def create_batch_with_messages(
        self, batch: NewSmsBatch, messages: Sequence[NewSms]
    ) -> tuple[SmsBatch, list[Sms]]:
        async with self._lock:
            now = utc_now()
            batch_id = str(uuid.uuid4())
            batch_row = SmsBatch(
                id=batch_id,
                device_id=canonical_id(batch.device_id),
                message=batch.message,
                recipient_count=batch.recipient_count,
                recipient_preview=batch.recipient_preview,
                status=batch.status or "pending",
                error=None,
                completed_at=None,
                success_count=0,
                failure_count=0,
                created_at=now,
                updated_at=now,
            )
            created_entries: list[tuple[int, Sms]] = []
            seen_batch_sms_ids: set[str] = set()
            next_seq = self._seq
            for item in messages:
                if item.id is not None:
                    if not is_uuid(item.id):
                        raise HttpError(400, "Invalid smsId")
                    sms_id = canonical_id(item.id)
                    if sms_id in self._sms or sms_id in seen_batch_sms_ids:
                        raise HttpError(409, "smsId already exists")
                else:
                    sms_id = str(uuid.uuid4())
                seen_batch_sms_ids.add(sms_id)
                default_status = (
                    "received" if item.type == "RECEIVED" else "pending"
                )
                row = Sms(
                    id=sms_id,
                    device_id=canonical_id(item.device_id),
                    sms_batch_id=(
                        canonical_id(item.sms_batch_id)
                        if item.sms_batch_id is not None
                        else batch_id
                    ),
                    message=item.message,
                    subject=item.subject,
                    attachments=(
                        copy.deepcopy(item.attachments)
                        if item.attachments is not None
                        else None
                    ),
                    type=item.type,
                    recipient=item.recipient,
                    sender=item.sender,
                    status=item.status or default_status,
                    metadata=(
                        copy.deepcopy(item.metadata)
                        if item.metadata is not None
                        else None
                    ),
                    received_at=(
                        ensure_utc(item.received_at)
                        if item.received_at is not None
                        else None
                    ),
                    requested_at=(
                        ensure_utc(item.requested_at)
                        if item.requested_at is not None
                        else None
                    ),
                    created_at=now,
                    updated_at=now,
                )
                next_seq += 1
                created_entries.append((next_seq, row))

            self._batches[batch_id] = batch_row
            for seq, row in created_entries:
                self._sms[row.id] = (seq, row)
            self._seq = next_seq
            return copy.deepcopy(batch_row), [
                copy.deepcopy(row) for _, row in created_entries
            ]

    async def get_batch_by_id(self, id: str) -> SmsBatch | None:
        async with self._lock:
            row = self._batches.get(canonical_id(id))
            return copy.deepcopy(row) if row is not None else None

    async def update_batch(self, id: str, patch: SmsBatchUpdate) -> SmsBatch | None:
        async with self._lock:
            row = self._batches.get(canonical_id(id))
            if row is None:
                return None
            for field_name in (
                "status",
                "error",
                "completed_at",
                "success_count",
                "failure_count",
            ):
                val = getattr(patch, field_name)
                if not isinstance(val, _UnsetType):
                    if isinstance(val, datetime):
                        val = ensure_utc(val)
                    setattr(row, field_name, val)
            row.updated_at = utc_now()
            return copy.deepcopy(row)

    async def create(self, input: NewSms) -> Sms:
        async with self._lock:
            now = utc_now()
            if input.id is not None:
                if not is_uuid(input.id):
                    raise HttpError(400, "Invalid smsId")
                sms_id = canonical_id(input.id)
                if sms_id in self._sms:
                    raise HttpError(409, "smsId already exists")
            else:
                sms_id = str(uuid.uuid4())
            default_status = "received" if input.type == "RECEIVED" else "pending"
            row = Sms(
                id=sms_id,
                device_id=canonical_id(input.device_id),
                sms_batch_id=(
                    canonical_id(input.sms_batch_id)
                    if input.sms_batch_id is not None
                    else None
                ),
                message=input.message,
                subject=input.subject,
                attachments=(
                    copy.deepcopy(input.attachments)
                    if input.attachments is not None
                    else None
                ),
                type=input.type,
                recipient=input.recipient,
                sender=input.sender,
                status=input.status or default_status,
                metadata=(
                    copy.deepcopy(input.metadata)
                    if input.metadata is not None
                    else None
                ),
                received_at=(
                    ensure_utc(input.received_at)
                    if input.received_at is not None
                    else None
                ),
                requested_at=(
                    ensure_utc(input.requested_at)
                    if input.requested_at is not None
                    else None
                ),
                created_at=now,
                updated_at=now,
            )
            self._seq += 1
            self._sms[sms_id] = (self._seq, row)
            return copy.deepcopy(row)

    async def receive_inbound(
        self,
        *,
        id: str,
        explicit_sms_id: bool,
        deduplicate_by_timestamp: bool,
        device_id: str,
        sender: str,
        message: str,
        subject: str | None,
        attachments: list[MmsAttachment] | None,
        received_at: datetime,
        atomic_webhook_event: str | None = None,
        devices: DeviceStore | None = None,
    ) -> tuple[Sms, bool, bool]:
        if not is_uuid(id):
            raise HttpError(400, "Invalid smsId")
        if not is_uuid(device_id):
            raise HttpError(400, "Invalid device id")
        target_id = canonical_id(id)
        target_dev = canonical_id(device_id)
        target_received_at = ensure_utc(received_at)
        target_att_sig = [
            (a.content_type, a.name, a.size) for a in (attachments or ())
        ]

        async with self._lock:
            if devices is not None:
                dev = await devices.get_by_id(target_dev)
                if dev is None:
                    raise HttpError(404, "Device not found")

            existing_entry = self._sms.get(target_id)
            if existing_entry is not None:
                existing_row = existing_entry[1]
                if (
                    canonical_id(existing_row.device_id) != target_dev
                    or (existing_row.type or "").upper() != "RECEIVED"
                ):
                    raise HttpError(409, "smsId already exists")
                return copy.deepcopy(existing_row), False, False

            if not explicit_sms_id and deduplicate_by_timestamp:
                ordered = sorted(
                    self._sms.values(), key=lambda pair: (pair[1].created_at, pair[0])
                )
                for _, cand in ordered:
                    if (
                        canonical_id(cand.device_id) == target_dev
                        and (cand.type or "").upper() == "RECEIVED"
                        and cand.received_at is not None
                        and ensure_utc(cand.received_at) == target_received_at
                        and cand.sender == sender
                        and (cand.message or "") == (message or "")
                        and cand.subject == subject
                        and [
                            (a.content_type, a.name, a.size)
                            for a in (cand.attachments or ())
                        ]
                        == target_att_sig
                    ):
                        return copy.deepcopy(cand), False, False

            now = utc_now()
            row = Sms(
                id=target_id,
                device_id=target_dev,
                sms_batch_id=None,
                message=message,
                subject=subject,
                attachments=(
                    copy.deepcopy(attachments)
                    if attachments is not None
                    else None
                ),
                type="RECEIVED",
                recipient=None,
                sender=sender,
                status="received",
                metadata=None,
                received_at=target_received_at,
                requested_at=None,
                created_at=now,
                updated_at=now,
            )
            self._seq += 1
            self._sms[target_id] = (self._seq, row)
            if devices is not None:
                await devices.increment_received_count(target_dev, 1)
            return copy.deepcopy(row), True, False

    async def get_by_id(self, id: str) -> Sms | None:
        async with self._lock:
            entry = self._sms.get(canonical_id(id))
            return copy.deepcopy(entry[1]) if entry is not None else None

    async def update(self, id: str, patch: SmsUpdate) -> Sms | None:
        async with self._lock:
            entry = self._sms.get(canonical_id(id))
            if entry is None:
                return None
            row = entry[1]
            for field_name in (
                "status",
                "sent_at",
                "delivered_at",
                "failed_at",
                "error_code",
                "error_message",
            ):
                val = getattr(patch, field_name)
                if not isinstance(val, _UnsetType):
                    if isinstance(val, datetime):
                        val = ensure_utc(val)
                    setattr(row, field_name, val)
            row.updated_at = utc_now()
            return copy.deepcopy(row)

    async def transition_status(
        self,
        *,
        device_id: str,
        sms_id: str,
        batch_id: str | None,
        normalized: str,
        sent_at: datetime | None,
        delivered_at: datetime | None,
        failed_at: datetime | None,
        error_code: str | None,
        error_message: str | None,
        only_from_pending: bool = False,
        atomic_webhook_event: str | None = None,
        webhooks_enqueued_out: list[bool] | None = None,
    ) -> tuple[Sms, bool]:
        _ = (atomic_webhook_event, webhooks_enqueued_out)
        target_dev = canonical_id(device_id)
        target_sms = canonical_id(sms_id)
        target_batch = canonical_id(batch_id) if batch_id is not None else None

        async with self._lock:
            entry = self._sms.get(target_sms)
            if entry is None:
                raise HttpError(404, "SMS not found")
            row = entry[1]
            if canonical_id(row.device_id) != target_dev:
                raise HttpError(403, "SMS does not belong to this device")

            rollup_batch_id: str | None = None
            if target_batch is not None:
                batch_row = self._batches.get(target_batch)
                if (
                    batch_row is not None
                    and canonical_id(batch_row.device_id) != target_dev
                ):
                    raise HttpError(403, "SMS batch does not belong to this device")
                if (row.type or "").upper() == "RECEIVED" or (
                    row.status or ""
                ).lower() == "received":
                    raise HttpError(400, "Cannot update status of a received SMS")
                if (
                    row.sms_batch_id is None
                    or canonical_id(row.sms_batch_id) != target_batch
                ):
                    raise HttpError(400, "smsBatchId does not match SMS batch")
                rollup_batch_id = target_batch
            else:
                if (row.type or "").upper() == "RECEIVED" or (
                    row.status or ""
                ).lower() == "received":
                    raise HttpError(400, "Cannot update status of a received SMS")
                if row.sms_batch_id is not None:
                    rollup_batch_id = canonical_id(row.sms_batch_id)

            now = utc_now()
            current = (row.status or "").strip().lower()
            norm_rank = _SMS_STATUS_RANK[normalized]
            curr_rank = _SMS_STATUS_RANK.get(current, 0)

            if (
                only_from_pending or error_code == "COMMAND_EXPIRED"
            ) and current != "pending":
                return copy.deepcopy(row), False

            if norm_rank <= curr_rank or current in _SMS_TERMINAL_STATUSES:
                if (
                    normalized == "sent"
                    and sent_at is not None
                    and row.sent_at is None
                ):
                    row.sent_at = ensure_utc(sent_at)
                    row.updated_at = now
                return copy.deepcopy(row), False

            row.status = normalized
            if normalized == "sent":
                if sent_at is not None and row.sent_at is None:
                    row.sent_at = ensure_utc(sent_at)
            elif normalized == "delivered":
                if sent_at is not None and row.sent_at is None:
                    row.sent_at = ensure_utc(sent_at)
                if delivered_at is not None and row.delivered_at is None:
                    row.delivered_at = ensure_utc(delivered_at)
            elif normalized == "failed":
                if failed_at is not None:
                    if row.failed_at is None:
                        row.failed_at = ensure_utc(failed_at)
                    row.error_code = error_code
                    row.error_message = error_message or "Unknown error"
                else:
                    if error_code is not None:
                        row.error_code = error_code
                    if error_message is not None:
                        row.error_message = error_message
            row.updated_at = now

            if rollup_batch_id is not None:
                parent_batch = self._batches.get(rollup_batch_id)
                if parent_batch is not None:
                    siblings = [
                        s
                        for _, s in self._sms.values()
                        if s.sms_batch_id == rollup_batch_id
                    ]
                    if siblings:
                        success_count = 0
                        failure_count = 0
                        for sib in siblings:
                            st = (sib.status or "").strip().lower()
                            is_mms = bool(sib.attachments)
                            if st == "failed":
                                failure_count += 1
                            elif st == "delivered" or (is_mms and st == "sent"):
                                success_count += 1
                        parent_batch.success_count = success_count
                        parent_batch.failure_count = failure_count
                        if success_count + failure_count == len(siblings):
                            all_failed = failure_count == len(siblings)
                            parent_batch.status = (
                                "failed" if all_failed else "completed"
                            )
                            if parent_batch.completed_at is None:
                                parent_batch.completed_at = now
                        parent_batch.updated_at = now

            return copy.deepcopy(row), True

    async def list_by_device(
        self, device_id: str, opts: ListSmsOptions | None = None
    ) -> Paginated[Sms]:
        options = opts or ListSmsOptions()
        page, limit = _clamp_page(options.page, options.limit)
        target_dev = canonical_id(device_id)
        async with self._lock:
            matching: list[tuple[int, Sms]] = []
            for seq, row in self._sms.values():
                if row.device_id != target_dev:
                    continue
                if options.type == "sent" and row.type != "SENT":
                    continue
                if options.type == "received" and row.type != "RECEIVED":
                    continue
                matching.append((seq, row))
            matching.sort(key=lambda pair: (pair[1].created_at, pair[0]), reverse=True)
            total = len(matching)
            offset = (page - 1) * limit
            sliced = [copy.deepcopy(pair[1]) for pair in matching[offset : offset + limit]]
            total_pages = math.ceil(total / limit) if total > 0 else 0
            return Paginated(
                meta=PageMeta(page=page, limit=limit, total=total, total_pages=total_pages),
                data=sliced,
            )

    async def list_for_batch(self, batch_id: str) -> list[Sms]:
        target_batch = canonical_id(batch_id)
        async with self._lock:
            matching = [
                (seq, row)
                for seq, row in self._sms.values()
                if row.sms_batch_id == target_batch
            ]
            matching.sort(key=lambda pair: (pair[1].created_at, pair[0]), reverse=True)
            return [copy.deepcopy(pair[1]) for pair in matching]

    async def list_stale_pending_sent(
        self,
        device_id: str,
        older_than: datetime,
        limit: int = 200,
        after_created_at: datetime | None = None,
        after_id: str | None = None,
    ) -> list[Sms]:
        if not is_uuid(device_id):
            return []
        bounded_limit = max(1, min(int(limit), 500))
        cutoff = ensure_utc(older_than)
        target_dev = canonical_id(device_id)
        cursor: tuple[datetime, str] | None = (
            (ensure_utc(after_created_at), canonical_id(after_id))
            if after_created_at is not None
            and after_id is not None
            and is_uuid(after_id)
            else None
        )
        async with self._lock:
            matching: list[Sms] = []
            for _, row in self._sms.values():
                if row.device_id != target_dev:
                    continue
                if row.type != "SENT":
                    continue
                if (row.status or "").strip().lower() != "pending":
                    continue
                eff_ts = ensure_utc(
                    row.requested_at
                    if row.requested_at is not None
                    else row.created_at
                )
                if eff_ts <= cutoff:
                    if cursor is not None and not (
                        (ensure_utc(row.created_at), canonical_id(row.id))
                        > cursor
                    ):
                        continue
                    matching.append(row)
            matching.sort(
                key=lambda r: (ensure_utc(r.created_at), canonical_id(r.id))
            )
            return [copy.deepcopy(r) for r in matching[:bounded_limit]]

    async def save_media(self, input: NewMedia) -> MmsAttachment:
        async with self._lock:
            media_id = str(uuid.uuid4())
            now = utc_now()
            raw = bytes(input.data)
            stored = StoredMedia(
                id=media_id,
                device_id=canonical_id(input.device_id),
                content_type=input.content_type,
                name=input.name,
                size=len(raw),
                data=raw,
                created_at=now,
            )
            self._media[media_id] = stored
            return MmsAttachment(
                id=media_id,
                content_type=stored.content_type,
                name=stored.name,
                size=stored.size,
            )

    async def get_media(self, id: str) -> StoredMedia | None:
        async with self._lock:
            row = self._media.get(canonical_id(id))
            return copy.deepcopy(row) if row is not None else None


class MemoryWebhookStore:
    def __init__(self) -> None:
        self._lock = asyncio.Lock()
        self._subs: dict[str, WebhookSubscription] = {}
        self._notifs: dict[str, tuple[int, WebhookNotification]] = {}
        self._seq = 0

    async def create_subscription(
        self, input: NewWebhookSubscription
    ) -> WebhookSubscription:
        async with self._lock:
            now = utc_now()
            sub_id = str(uuid.uuid4())
            row = WebhookSubscription(
                id=sub_id,
                is_active=input.is_active,
                events=list(input.events),
                delivery_url=input.delivery_url,
                signing_secret=input.signing_secret,
                successful_delivery_count=0,
                delivery_failure_count=0,
                delivery_attempt_count=0,
                created_at=now,
                updated_at=now,
            )
            self._subs[sub_id] = row
            return copy.deepcopy(row)

    async def get_subscription(self, id: str) -> WebhookSubscription | None:
        async with self._lock:
            row = self._subs.get(canonical_id(id))
            return copy.deepcopy(row) if row is not None else None

    async def list_subscriptions(self) -> list[WebhookSubscription]:
        async with self._lock:
            return [copy.deepcopy(s) for s in self._subs.values()]

    async def update_subscription(
        self, id: str, patch: WebhookSubscriptionUpdate
    ) -> WebhookSubscription | None:
        async with self._lock:
            row = self._subs.get(canonical_id(id))
            if row is None:
                return None
            if not isinstance(patch.is_active, _UnsetType):
                row.is_active = patch.is_active
            if not isinstance(patch.events, _UnsetType):
                row.events = list(patch.events)
            if not isinstance(patch.delivery_url, _UnsetType):
                row.delivery_url = patch.delivery_url
            if not isinstance(patch.signing_secret, _UnsetType):
                row.signing_secret = patch.signing_secret
            row.updated_at = utc_now()
            return copy.deepcopy(row)

    async def list_active_subscriptions_for_event(
        self, event: str
    ) -> list[WebhookSubscription]:
        async with self._lock:
            return [
                copy.deepcopy(s)
                for s in self._subs.values()
                if s.is_active and event in s.events
            ]

    async def increment_subscription_delivery_stats(
        self, id: str, ok: bool
    ) -> None:
        async with self._lock:
            row = self._subs.get(canonical_id(id))
            if row is None:
                return
            now = utc_now()
            row.delivery_attempt_count += 1
            row.last_delivery_attempt_at = now
            row.updated_at = now
            if ok:
                row.successful_delivery_count += 1
                row.last_delivery_success_at = now
            else:
                row.delivery_failure_count += 1
                row.last_delivery_failure_at = now

    async def create_notification(
        self, input: NewWebhookNotification
    ) -> WebhookNotification:
        async with self._lock:
            now = utc_now()
            notif_id = str(uuid.uuid4())
            row = WebhookNotification(
                id=notif_id,
                webhook_subscription_id=canonical_id(input.webhook_subscription_id),
                event=input.event,
                payload=copy.deepcopy(input.payload),
                sms_id=(
                    canonical_id(input.sms_id) if input.sms_id is not None else None
                ),
                next_delivery_attempt_at=(
                    ensure_utc(input.next_delivery_attempt_at)
                    if input.next_delivery_attempt_at is not None
                    else None
                ),
                delivery_attempt_count=0,
                created_at=now,
                updated_at=now,
            )
            self._seq += 1
            self._notifs[notif_id] = (self._seq, row)
            return copy.deepcopy(row)

    async def list_notifications(
        self, opts: ListNotificationsOptions | None = None
    ) -> Paginated[WebhookNotification]:
        options = opts or ListNotificationsOptions()
        page, limit = _clamp_page(options.page, options.limit)
        sub_filter = (
            canonical_id(options.webhook_subscription_id)
            if options.webhook_subscription_id is not None
            else None
        )
        async with self._lock:
            matching: list[tuple[int, WebhookNotification]] = []
            for seq, row in self._notifs.values():
                if sub_filter is not None and row.webhook_subscription_id != sub_filter:
                    continue
                if options.event is not None and row.event != options.event:
                    continue
                matching.append((seq, row))
            matching.sort(key=lambda pair: (pair[1].created_at, pair[0]), reverse=True)
            total = len(matching)
            offset = (page - 1) * limit
            sliced = [copy.deepcopy(pair[1]) for pair in matching[offset : offset + limit]]
            total_pages = math.ceil(total / limit) if total > 0 else 0
            return Paginated(
                meta=PageMeta(page=page, limit=limit, total=total, total_pages=total_pages),
                data=sliced,
            )

    async def list_due_notifications(self, limit: int) -> list[WebhookNotification]:
        now = utc_now()
        async with self._lock:
            due = [
                row
                for _, row in self._notifs.values()
                if row.next_delivery_attempt_at is not None
                and row.next_delivery_attempt_at <= now
                and row.delivered_at is None
                and row.delivery_attempt_aborted_at is None
                and row.webhook_subscription_id in self._subs
            ]
            due.sort(key=lambda r: r.next_delivery_attempt_at or now)
            return [copy.deepcopy(r) for r in due[: max(0, limit)]]

    async def claim_due_notifications(
        self,
        now: datetime,
        limit: int,
        lease_until: datetime,
        *,
        max_per_subscription: int | None = None,
        exclude_subscription_ids: Sequence[str] | None = None,
    ) -> list[WebhookNotification]:
        now_utc = ensure_utc(now)
        lease_utc = ensure_utc(lease_until)
        clamped = max(0, min(limit, PG_INT4_MAX))
        if clamped == 0:
            return []
        excluded = {
            canonical_id(s)
            for s in (exclude_subscription_ids or ())
            if is_uuid(s)
        }
        per_sub = max(
            1,
            min(
                max_per_subscription
                if max_per_subscription is not None
                else clamped,
                PG_INT4_MAX,
            ),
        )
        async with self._lock:
            due = [
                row
                for _, row in self._notifs.values()
                if row.next_delivery_attempt_at is not None
                and row.next_delivery_attempt_at <= now_utc
                and row.delivered_at is None
                and row.delivery_attempt_aborted_at is None
                and row.webhook_subscription_id in self._subs
                and canonical_id(row.webhook_subscription_id) not in excluded
            ]
            due.sort(
                key=lambda r: (
                    r.next_delivery_attempt_at or now_utc,
                    r.created_at,
                    r.id,
                )
            )
            buckets: dict[str, list[WebhookNotification]] = {}
            for row in due:
                sub_key = canonical_id(row.webhook_subscription_id)
                bucket = buckets.setdefault(sub_key, [])
                if len(bucket) < per_sub:
                    bucket.append(row)
            ranked: list[
                tuple[int, datetime, datetime, str, WebhookNotification]
            ] = []
            for bucket in buckets.values():
                for sub_rn, row in enumerate(bucket, start=1):
                    ranked.append(
                        (
                            sub_rn,
                            row.next_delivery_attempt_at or now_utc,
                            row.created_at,
                            row.id,
                            row,
                        )
                    )
            ranked.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
            claimed: list[WebhookNotification] = []
            for _, _, _, _, row in ranked[:clamped]:
                row.next_delivery_attempt_at = lease_utc
                row.updated_at = now_utc
                claimed.append(copy.deepcopy(row))
            return claimed

    async def update_notification(
        self, id: str, patch: WebhookNotificationUpdate
    ) -> None:
        async with self._lock:
            entry = self._notifs.get(canonical_id(id))
            if entry is None:
                return
            row = entry[1]
            if (
                row.delivered_at is not None
                or row.delivery_attempt_aborted_at is not None
            ):
                return
            for field_name in (
                "delivered_at",
                "last_delivery_attempt_at",
                "next_delivery_attempt_at",
                "delivery_attempt_count",
                "delivery_attempt_aborted_at",
            ):
                val = getattr(patch, field_name)
                if not isinstance(val, _UnsetType):
                    if isinstance(val, datetime):
                        val = ensure_utc(val)
                    setattr(row, field_name, val)
            row.updated_at = utc_now()


@dataclass(slots=True)
class MemoryStores(Stores):
    devices: DeviceStore = field(default_factory=MemoryDeviceStore)
    sms: SmsStore = field(default_factory=MemorySmsStore)
    webhooks: WebhookStore = field(default_factory=MemoryWebhookStore)


class MemoryStateStore:
    """Task-safe in-memory StateStore that deep-copies state on read and transact."""

    def __init__(self) -> None:
        self._meta_lock = asyncio.Lock()
        self._key_locks: dict[str, asyncio.Lock] = {}
        self._data: dict[str, dict[str, Any]] = {}

    async def _lock_for(self, key: str) -> asyncio.Lock:
        async with self._meta_lock:
            lock = self._key_locks.get(key)
            if lock is None:
                lock = asyncio.Lock()
                self._key_locks[key] = lock
            return lock

    async def transact(self, key: str, mutate: Callable[[dict[str, Any]], T]) -> T:
        lock = await self._lock_for(key)
        async with lock:
            working = copy.deepcopy(self._data.get(key, {}))
            result = mutate(working)
            self._data[key] = copy.deepcopy(working)
            return copy.deepcopy(result)

    async def read(self, key: str, view: Callable[[dict[str, Any]], T]) -> T:
        snapshot = copy.deepcopy(self._data.get(key, {}))
        return copy.deepcopy(view(snapshot))
