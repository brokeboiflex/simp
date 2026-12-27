from __future__ import annotations

import asyncio
import base64
from collections import OrderedDict
from collections.abc import AsyncIterator, Awaitable, Callable, Mapping, Sequence
from contextlib import asynccontextmanager
from dataclasses import dataclass
from datetime import datetime, timezone
import inspect
import math
import re
import time
from typing import Any, cast
import uuid

from .abstractions import (
    DeviceStore,
    ListSmsOptions,
    NewMedia,
    NewSms,
    NewSmsBatch,
    SmsBatchUpdate,
    SmsStore,
    SmsUpdate,
    WebhookStore,
)
from .domain import (
    MAX_SIM_NUMBER,
    PG_INT4_MAX,
    Device,
    Media,
    MmsAttachment,
    MmsAttachmentInput,
    Paginated,
    Sms,
    SmsBatchWithMessages,
    canonical_id,
    compact_json_dumps,
    ensure_utc,
    get_recipients_preview,
    has_invalid_text,
    is_int,
    is_uuid,
    normalize_recipients,
    parse_iso,
    parse_sim_number,
    utc_now,
    validate_json_value,
)
from .errors import (
    HttpError,
    IndeterminateDispatchError,
    bad_request,
    not_found,
)
from .fcm import FcmErrorInfo, FcmSendResponse, FcmSingleResponse, SmsTransport
from .mms import DecodedAttachment, decode_attachments, parse_subject

FCM_DATA_KEY = "smsData"
_RFC3339_DATETIME_RE = re.compile(
    r"\A[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt ][0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?(?:[Zz]|[+-][0-9]{2}:[0-9]{2})\Z"
)
_VALID_SMS_STATUSES = frozenset({"pending", "sent", "delivered", "failed"})
_STATUS_RANK: dict[str, int] = {
    "pending": 0,
    "sent": 1,
    "delivered": 2,
    "failed": 2,
}
_TERMINAL_STATUSES = frozenset({"delivered", "failed"})
_FALLBACK_DEVICE_LOCKS: dict[str, list[Any]] = {}
_ACTIVE_DEVICE_DISPATCHES: dict[str, int] = {}
_ACTIVE_STORE_DISPATCHES: dict[tuple[int, str], int] = {}
_IN_FLIGHT_SMS_IDS: dict[str, int] = {}
_IN_FLIGHT_STORE_SMS_IDS: dict[tuple[int, str], int] = {}
_UNCERTAIN_INBOUND_MAX = 2048
_UNCERTAIN_INBOUND_TTL_S = 120.0
_UNCERTAIN_INBOUND_IDS: OrderedDict[
    tuple[Any, ...], tuple[str, datetime, float]
] = OrderedDict()
_PENDING_NON_ATOMIC_WEBHOOKS: OrderedDict[str, float] = OrderedDict()
_PENDING_NON_ATOMIC_STATUS_WEBHOOKS: OrderedDict[tuple[str, str], float] = (
    OrderedDict()
)


def _sweep_uncertain_inbound(now_mono: float) -> None:
    while _UNCERTAIN_INBOUND_IDS:
        first_key = next(iter(_UNCERTAIN_INBOUND_IDS))
        if _UNCERTAIN_INBOUND_IDS[first_key][2] <= now_mono:
            _UNCERTAIN_INBOUND_IDS.popitem(last=False)
        else:
            break
    while _PENDING_NON_ATOMIC_WEBHOOKS:
        first_sid = next(iter(_PENDING_NON_ATOMIC_WEBHOOKS))
        if _PENDING_NON_ATOMIC_WEBHOOKS[first_sid] <= now_mono:
            _PENDING_NON_ATOMIC_WEBHOOKS.popitem(last=False)
        else:
            break
    while _PENDING_NON_ATOMIC_STATUS_WEBHOOKS:
        first_sk = next(iter(_PENDING_NON_ATOMIC_STATUS_WEBHOOKS))
        if _PENDING_NON_ATOMIC_STATUS_WEBHOOKS[first_sk] <= now_mono:
            _PENDING_NON_ATOMIC_STATUS_WEBHOOKS.popitem(last=False)
        else:
            break


def _remember_pending_inbound_webhook(sms_id: str) -> None:
    now_mono = time.monotonic()
    _sweep_uncertain_inbound(now_mono)
    _PENDING_NON_ATOMIC_WEBHOOKS.pop(sms_id, None)
    _PENDING_NON_ATOMIC_WEBHOOKS[sms_id] = now_mono + _UNCERTAIN_INBOUND_TTL_S
    while len(_PENDING_NON_ATOMIC_WEBHOOKS) > _UNCERTAIN_INBOUND_MAX:
        _PENDING_NON_ATOMIC_WEBHOOKS.popitem(last=False)


def _remember_pending_status_webhook(key: tuple[str, str]) -> None:
    now_mono = time.monotonic()
    _sweep_uncertain_inbound(now_mono)
    _PENDING_NON_ATOMIC_STATUS_WEBHOOKS.pop(key, None)
    _PENDING_NON_ATOMIC_STATUS_WEBHOOKS[key] = (
        now_mono + _UNCERTAIN_INBOUND_TTL_S
    )
    while len(_PENDING_NON_ATOMIC_STATUS_WEBHOOKS) > _UNCERTAIN_INBOUND_MAX:
        _PENDING_NON_ATOMIC_STATUS_WEBHOOKS.popitem(last=False)


def _has_pending_status_webhook(key: tuple[str, str]) -> bool:
    now_mono = time.monotonic()
    _sweep_uncertain_inbound(now_mono)
    exp = _PENDING_NON_ATOMIC_STATUS_WEBHOOKS.get(key)
    return exp is not None and exp > now_mono


def _can_atomic_webhooks(
    sms_store: SmsStore, webhooks: WebhookStore | None
) -> bool:
    if webhooks is None:
        return False
    checker = getattr(sms_store, "can_enqueue_webhooks_with", None)
    return bool(callable(checker) and checker(webhooks))


def has_active_sms_dispatch(
    device_id: str, sms_store: SmsStore | None = None
) -> bool:
    if not is_uuid(device_id):
        return False
    dev_id = canonical_id(device_id)
    if sms_store is not None:
        return _ACTIVE_STORE_DISPATCHES.get((id(sms_store), dev_id), 0) > 0
    return _ACTIVE_DEVICE_DISPATCHES.get(dev_id, 0) > 0


def is_sms_dispatch_in_flight(
    sms_id: str, sms_store: SmsStore | None = None
) -> bool:
    if not is_uuid(sms_id):
        return False
    cid = canonical_id(sms_id)
    if sms_store is not None:
        return _IN_FLIGHT_STORE_SMS_IDS.get((id(sms_store), cid), 0) > 0
    return _IN_FLIGHT_SMS_IDS.get(cid, 0) > 0


@asynccontextmanager
async def _hold_fallback_sms_lock(device_id: str) -> AsyncIterator[None]:
    entry = _FALLBACK_DEVICE_LOCKS.get(device_id)
    if entry is None:
        entry = [asyncio.Lock(), 0]
        _FALLBACK_DEVICE_LOCKS[device_id] = entry
    entry[1] += 1
    lock: asyncio.Lock = entry[0]
    try:
        async with lock:
            yield
    finally:
        entry[1] -= 1
        if entry[1] <= 0 and _FALLBACK_DEVICE_LOCKS.get(device_id) is entry:
            _FALLBACK_DEVICE_LOCKS.pop(device_id, None)

NotifyFn = Callable[[str, str], Awaitable[None]]


@dataclass(slots=True)
class SendSmsInput:
    device_id: str
    message: str | None = None
    recipients: list[str] | None = None
    sim_number: int | None = None
    subject: str | None = None
    attachments: Sequence[MmsAttachmentInput | Mapping[str, Any]] | None = None
    metadata: dict[str, Any] | None = None
    sms_body: str | None = None
    receivers: list[str] | None = None


@dataclass(slots=True)
class BulkMessageEntry:
    message: str | None = None
    recipients: list[str] | None = None
    sim_number: int | None = None
    metadata: dict[str, Any] | None = None
    sms_body: str | None = None
    receivers: list[str] | None = None


@dataclass(slots=True)
class SendBulkSmsInput:
    device_id: str
    message_template: str
    messages: Sequence[BulkMessageEntry | Mapping[str, Any]]


@dataclass(slots=True)
class SendSmsResult:
    sms_batch_id: str
    sms_ids: list[str]
    fcm: FcmSendResponse

    def to_wire(self) -> dict[str, Any]:
        return {
            "smsBatchId": self.sms_batch_id,
            "smsIds": list(self.sms_ids),
            "fcm": self.fcm.to_wire(),
        }


@dataclass(slots=True)
class ReceiveSmsInput:
    device_id: str
    sender: str
    message: str | None = None
    subject: str | None = None
    attachments: Sequence[MmsAttachmentInput | Mapping[str, Any]] | None = None
    received_at: datetime | str | None = None
    received_at_in_millis: int | None = None
    sms_id: str | None = None


@dataclass(slots=True)
class UpdateSmsStatusInput:
    device_id: str
    sms_id: str
    status: str
    sms_batch_id: str | None = None
    sent_at_in_millis: int | None = None
    delivered_at_in_millis: int | None = None
    failed_at_in_millis: int | None = None
    error_code: str | None = None
    error_message: str | None = None
    only_from_pending: bool = False


@dataclass(slots=True)
class _PreparedMessage:
    message: str
    recipients: list[str]
    sim_number: int | None
    subject: str | None
    attachments: list[DecodedAttachment]
    metadata: dict[str, Any] | None


def _build_sms_data_payload(
    *,
    sms_id: str,
    sms_batch_id: str,
    message: str,
    sim_number: int | None,
    recipient: str,
    subject: str | None,
    attachments: list[MmsAttachment] | None,
) -> str:
    payload: dict[str, Any] = {
        "smsId": sms_id,
        "smsBatchId": sms_batch_id,
        "message": message,
    }
    if sim_number is not None:
        payload["simNumber"] = sim_number
    payload["recipients"] = [recipient]
    if subject is not None:
        payload["subject"] = subject
    if attachments is not None:
        payload["attachments"] = [a.to_wire() for a in attachments]
    payload["smsBody"] = message
    payload["receivers"] = [recipient]
    return compact_json_dumps(payload)


def _extract_entry_fields(
    entry: SendSmsInput | BulkMessageEntry | Mapping[str, Any],
) -> tuple[Any, Any, Any, Any, Any, Any]:
    if isinstance(entry, SendSmsInput):
        raw_msg = entry.message if entry.message is not None else entry.sms_body
        raw_rcpts = entry.recipients if entry.recipients is not None else entry.receivers
        return (
            raw_msg,
            raw_rcpts,
            entry.sim_number,
            entry.subject,
            entry.attachments,
            entry.metadata,
        )
    if isinstance(entry, BulkMessageEntry):
        raw_msg = entry.message if entry.message is not None else entry.sms_body
        raw_rcpts = entry.recipients if entry.recipients is not None else entry.receivers
        return (raw_msg, raw_rcpts, entry.sim_number, None, None, entry.metadata)
    if not isinstance(entry, Mapping):
        raise bad_request("Expected message object")
    raw_msg = (
        entry["message"]
        if "message" in entry and entry["message"] is not None
        else entry.get("smsBody")
        if "smsBody" in entry and entry["smsBody"] is not None
        else entry.get("sms_body")
    )
    raw_rcpts = (
        entry["recipients"]
        if "recipients" in entry and entry["recipients"] is not None
        else entry.get("receivers")
    )
    raw_sim = (
        entry["simNumber"]
        if "simNumber" in entry
        else entry.get("sim_number")
    )
    raw_subj = entry.get("subject")
    raw_atts = entry.get("attachments")
    raw_meta = entry.get("metadata")
    return raw_msg, raw_rcpts, raw_sim, raw_subj, raw_atts, raw_meta


def _prepare_message(
    entry: SendSmsInput | BulkMessageEntry | Mapping[str, Any],
    label: str = "",
) -> _PreparedMessage:
    raw_msg, raw_rcpts, raw_sim, raw_subj, raw_atts, raw_meta = _extract_entry_fields(
        entry
    )
    mms = raw_atts is not None
    if raw_msg is None:
        message = ""
    elif isinstance(raw_msg, str):
        if has_invalid_text(raw_msg):
            raise bad_request(f"{label}Message contains invalid characters")
        message = raw_msg
    else:
        raise bad_request(f"{label}Message must be a string")

    if not message and not mms:
        raise bad_request(f"{label}Message cannot be blank")

    recipients = normalize_recipients(raw_rcpts)
    if not recipients or any(has_invalid_text(r) for r in recipients):
        raise bad_request(f"{label}Invalid recipients")
    if any("," in r or ";" in r for r in recipients):
        raise bad_request(
            f"{label}Each recipient must be one phone number; list them separately instead of joining with , or ;"
        )

    sim_number = parse_sim_number(raw_sim)
    if raw_sim is not None and sim_number is None:
        raise bad_request(
            f"{label}simNumber must be an integer from 1 to {MAX_SIM_NUMBER}"
        )

    subject = parse_subject(raw_subj, 1, label)
    if subject is not None and not mms:
        raise bad_request(f"{label}subject requires attachments")

    attachments = decode_attachments(raw_atts, 1, label) if mms else []

    if raw_meta is not None:
        if not isinstance(raw_meta, Mapping):
            raise bad_request(f"{label}metadata must be an object")
        validate_json_value(raw_meta, f"{label}metadata")

    metadata: dict[str, Any] | None = None
    if raw_meta is not None or sim_number is not None:
        metadata = dict(raw_meta) if raw_meta is not None else {}
        if sim_number is not None:
            metadata["simNumber"] = sim_number

    return _PreparedMessage(
        message=message,
        recipients=recipients,
        sim_number=sim_number,
        subject=subject,
        attachments=attachments,
        metadata=metadata,
    )


async def _enabled_device(devices: DeviceStore, device_id: str) -> Device:
    if not is_uuid(device_id):
        raise bad_request("Invalid device id")
    device = await devices.get_by_id(canonical_id(device_id))
    if device is None or not device.enabled:
        raise bad_request("Device does not exist or is not enabled")
    return device


async def _safe_notify(notify: NotifyFn, event: str, sms_id: str) -> None:
    try:
        await notify(event, sms_id)
    except Exception:
        pass


async def _best_effort_increment_sent_count(
    devices: DeviceStore, device_id: str, count: int
) -> None:
    if count <= 0:
        return
    for attempt in range(2):
        try:
            await devices.increment_sent_count(device_id, count)
            return
        except Exception:
            if attempt == 0:
                await asyncio.sleep(0.02)


async def _queue_prepared_messages(
    devices: DeviceStore,
    sms_store: SmsStore,
    fcm: SmsTransport,
    notify: NotifyFn,
    device: Device,
    batch_message: str | None,
    prepared: list[_PreparedMessage],
    *,
    webhooks: WebhookStore | None = None,
) -> SendSmsResult:
    use_atomic_webhooks = _can_atomic_webhooks(sms_store, webhooks)
    target_dev = canonical_id(device.id)
    store_key = id(sms_store)
    _ACTIVE_DEVICE_DISPATCHES[target_dev] = (
        _ACTIVE_DEVICE_DISPATCHES.get(target_dev, 0) + 1
    )
    _ACTIVE_STORE_DISPATCHES[(store_key, target_dev)] = (
        _ACTIVE_STORE_DISPATCHES.get((store_key, target_dev), 0) + 1
    )
    tracked_sms_ids: list[str] = []
    release_guard: Callable[[], Any] | None = None
    try:
        media: list[list[MmsAttachment]] = []
        for item in prepared:
            saved_item: list[MmsAttachment] = []
            for att in item.attachments:
                saved_item.append(
                    await sms_store.save_media(
                        NewMedia(
                            device_id=device.id,
                            content_type=att.content_type,
                            name=att.name,
                            data=att.data,
                        )
                    )
                )
            media.append(saved_item)

        all_recipients = [r for p in prepared for r in p.recipients]
        batch_input = NewSmsBatch(
            device_id=device.id,
            message=batch_message,
            recipient_count=len(all_recipients),
            recipient_preview=get_recipients_preview(all_recipients),
        )
        requested_at = utc_now()
        dispatch_specs: list[
            tuple[_PreparedMessage, str, list[MmsAttachment] | None]
        ] = []
        for idx, p in enumerate(prepared):
            saved_atts = media[idx] if media[idx] else None
            for recipient in p.recipients:
                dispatch_specs.append((p, recipient, saved_atts))

        fcm_messages: list[dict[str, Any]] = []
        sms_ids: list[str] = []
        guard_fn: Callable[[str], Any] | None = getattr(
            sms_store, "acquire_dispatch_guard", None
        )
        if guard_fn is not None:
            guard_res = guard_fn(target_dev)
            resolved_guard = (
                await guard_res
                if inspect.isawaitable(guard_res)
                else guard_res
            )
            release_guard = (
                resolved_guard if callable(resolved_guard) else None
            )

        create_batch_fn: (
            Callable[[NewSmsBatch, Sequence[NewSms]], Awaitable[tuple[Any, list[Sms]]]]
            | None
        ) = getattr(sms_store, "create_batch_with_messages", None)

        if create_batch_fn is not None:
            new_sms_list = [
                NewSms(
                    device_id=device.id,
                    sms_batch_id=None,
                    message=p.message,
                    subject=p.subject,
                    attachments=saved_atts,
                    type="SENT",
                    recipient=recipient,
                    status="pending",
                    metadata=p.metadata,
                    requested_at=requested_at,
                )
                for p, recipient, saved_atts in dispatch_specs
            ]
            batch, created_rows = await create_batch_fn(
                batch_input, new_sms_list
            )
            for created, (p, recipient, saved_atts) in zip(
                created_rows, dispatch_specs, strict=True
            ):
                cid = canonical_id(created.id)
                _IN_FLIGHT_SMS_IDS[cid] = _IN_FLIGHT_SMS_IDS.get(cid, 0) + 1
                _IN_FLIGHT_STORE_SMS_IDS[(store_key, cid)] = (
                    _IN_FLIGHT_STORE_SMS_IDS.get((store_key, cid), 0) + 1
                )
                tracked_sms_ids.append(cid)
                sms_ids.append(created.id)
                fcm_messages.append(
                    {
                        "token": device.fcm_token or "",
                        "data": {
                            FCM_DATA_KEY: _build_sms_data_payload(
                                sms_id=created.id,
                                sms_batch_id=batch.id,
                                message=p.message,
                                sim_number=p.sim_number,
                                recipient=recipient,
                                subject=p.subject,
                                attachments=saved_atts,
                            )
                        },
                        "android": {"priority": "high"},
                    }
                )
        else:
            batch = await sms_store.create_batch(batch_input)
            try:
                for p, recipient, saved_atts in dispatch_specs:
                    created = await sms_store.create(
                        NewSms(
                            device_id=device.id,
                            sms_batch_id=batch.id,
                            message=p.message,
                            subject=p.subject,
                            attachments=saved_atts,
                            type="SENT",
                            recipient=recipient,
                            status="pending",
                            metadata=p.metadata,
                            requested_at=requested_at,
                        )
                    )
                    cid = canonical_id(created.id)
                    _IN_FLIGHT_SMS_IDS[cid] = (
                        _IN_FLIGHT_SMS_IDS.get(cid, 0) + 1
                    )
                    _IN_FLIGHT_STORE_SMS_IDS[(store_key, cid)] = (
                        _IN_FLIGHT_STORE_SMS_IDS.get((store_key, cid), 0) + 1
                    )
                    tracked_sms_ids.append(cid)
                    sms_ids.append(created.id)
                    fcm_messages.append(
                        {
                            "token": device.fcm_token or "",
                            "data": {
                                FCM_DATA_KEY: _build_sms_data_payload(
                                    sms_id=created.id,
                                    sms_batch_id=batch.id,
                                    message=p.message,
                                    sim_number=p.sim_number,
                                    recipient=recipient,
                                    subject=p.subject,
                                    attachments=saved_atts,
                                )
                            },
                            "android": {"priority": "high"},
                        }
                    )
            except Exception as create_exc:
                comp_failed_at = utc_now()
                comp_err_msg = (
                    str(create_exc)
                    or "SMS dispatch was interrupted before command queueing completed"
                )
                for partial_sms_id in sms_ids:
                    try:
                        enq_partial: list[bool] = []
                        _, transitioned = await _transition_sms_status_atomic(
                            sms_store,
                            device_id=device.id,
                            sms_id=partial_sms_id,
                            batch_id=batch.id,
                            normalized="failed",
                            failed_at=comp_failed_at,
                            error_code="DISPATCH_INTERRUPTED",
                            error_message="SMS dispatch was interrupted before command queueing completed",
                            only_from_pending=True,
                            atomic_webhook_event=(
                                "message.failed"
                                if use_atomic_webhooks
                                else None
                            ),
                            webhooks_enqueued_out=enq_partial,
                        )
                        if transitioned and not enq_partial:
                            await _safe_notify(
                                notify, "message.failed", partial_sms_id
                            )
                    except Exception:
                        pass
                try:
                    await sms_store.update_batch(
                        batch.id,
                        SmsBatchUpdate(
                            status="failed",
                            error=comp_err_msg,
                            completed_at=comp_failed_at,
                            failure_count=len(sms_ids),
                        ),
                    )
                except Exception:
                    pass
                raise

        try:
            accepts_sms_store = False
            try:
                send_sig = inspect.signature(fcm.send_each)
                accepts_sms_store = "sms_store" in send_sig.parameters or any(
                    p.kind == inspect.Parameter.VAR_KEYWORD
                    for p in send_sig.parameters.values()
                )
            except (TypeError, ValueError):
                accepts_sms_store = False

            if accepts_sms_store:
                fcm_response = await cast(Any, fcm).send_each(
                    fcm_messages, device.id, sms_store=sms_store
                )
            else:
                fcm_response = await fcm.send_each(fcm_messages, device.id)
        except IndeterminateDispatchError:
            raise
        except Exception as exc:
            err = FcmErrorInfo(message=str(exc) or "Dispatch failed")
            fcm_response = FcmSendResponse(
                success_count=0,
                failure_count=len(fcm_messages),
                responses=[
                    FcmSingleResponse(success=False, error=err)
                    for _ in fcm_messages
                ],
            )

        storage_error = getattr(fcm_response, "storage_error", None)
        failed_at = utc_now()
        compensation_error: Exception | None = None
        for idx, sms_id in enumerate(sms_ids):
            single = (
                fcm_response.responses[idx]
                if idx < len(fcm_response.responses)
                else None
            )
            if single is not None and single.success:
                continue
            try:
                enq_comp: list[bool] = []
                _, transitioned = await _transition_sms_status_atomic(
                    sms_store,
                    device_id=device.id,
                    sms_id=sms_id,
                    batch_id=batch.id,
                    normalized="failed",
                    failed_at=failed_at,
                    error_code=(
                        single.error.code
                        if single and single.error and single.error.code
                        else (
                            "DISPATCH_INTERRUPTED"
                            if storage_error is not None
                            else None
                        )
                    ),
                    error_message=(
                        single.error.message
                        if single and single.error and single.error.message
                        else (
                            "SMS dispatch was interrupted before command queueing completed"
                            if storage_error is not None
                            else "Dispatch failed"
                        )
                    ),
                    atomic_webhook_event=(
                        "message.failed" if use_atomic_webhooks else None
                    ),
                    webhooks_enqueued_out=enq_comp,
                )
                if transitioned and not enq_comp:
                    await _safe_notify(notify, "message.failed", sms_id)
            except Exception as exc:
                if compensation_error is None:
                    compensation_error = exc

        if fcm_response.success_count == 0:
            first_err = (
                fcm_response.responses[0].error.message
                if fcm_response.responses
                and fcm_response.responses[0].error
                and fcm_response.responses[0].error.message
                else (
                    str(storage_error)
                    if storage_error is not None and str(storage_error)
                    else "Dispatch failed"
                )
            )
            try:
                await sms_store.update_batch(
                    batch.id,
                    SmsBatchUpdate(error=first_err),
                )
            except Exception as exc:
                if compensation_error is None:
                    compensation_error = exc
            if storage_error is not None:
                raise storage_error
            if compensation_error is not None:
                raise compensation_error
            raise bad_request("Failed to send SMS")

        if compensation_error is not None:
            await _best_effort_increment_sent_count(
                devices, device.id, fcm_response.success_count
            )
            raise compensation_error

        await _best_effort_increment_sent_count(
            devices, device.id, fcm_response.success_count
        )
        return SendSmsResult(
            sms_batch_id=batch.id, sms_ids=sms_ids, fcm=fcm_response
        )
    finally:
        try:
            if callable(release_guard):
                try:
                    rel_res = release_guard()
                    if inspect.isawaitable(rel_res):
                        await rel_res
                except Exception:
                    pass
        finally:
            for sid in tracked_sms_ids:
                rem_sid = _IN_FLIGHT_SMS_IDS.get(sid, 0) - 1
                if rem_sid <= 0:
                    _IN_FLIGHT_SMS_IDS.pop(sid, None)
                else:
                    _IN_FLIGHT_SMS_IDS[sid] = rem_sid
                rem_store_sid = (
                    _IN_FLIGHT_STORE_SMS_IDS.get((store_key, sid), 0) - 1
                )
                if rem_store_sid <= 0:
                    _IN_FLIGHT_STORE_SMS_IDS.pop((store_key, sid), None)
                else:
                    _IN_FLIGHT_STORE_SMS_IDS[(store_key, sid)] = rem_store_sid
            rem_dev = _ACTIVE_DEVICE_DISPATCHES.get(target_dev, 0) - 1
            if rem_dev <= 0:
                _ACTIVE_DEVICE_DISPATCHES.pop(target_dev, None)
            else:
                _ACTIVE_DEVICE_DISPATCHES[target_dev] = rem_dev
            rem_store_dev = (
                _ACTIVE_STORE_DISPATCHES.get((store_key, target_dev), 0) - 1
            )
            if rem_store_dev <= 0:
                _ACTIVE_STORE_DISPATCHES.pop((store_key, target_dev), None)
            else:
                _ACTIVE_STORE_DISPATCHES[(store_key, target_dev)] = (
                    rem_store_dev
                )


_queue_messages = _queue_prepared_messages


async def send_sms(
    devices: DeviceStore,
    sms_store: SmsStore,
    fcm: SmsTransport,
    notify: NotifyFn,
    input: SendSmsInput | Mapping[str, Any],
    *,
    webhooks: WebhookStore | None = None,
) -> SendSmsResult:
    if isinstance(input, SendSmsInput):
        dev_id = input.device_id
        has_atts = input.attachments is not None
    elif isinstance(input, Mapping):
        dev_id = str(input.get("deviceId") or input.get("device_id") or "")
        has_atts = input.get("attachments") is not None
    else:
        raise bad_request("Expected object")

    device = await _enabled_device(devices, dev_id)
    if has_atts and not getattr(fcm, "supports_mms", False):
        raise bad_request("MMS needs a host with the SIMP command transport")
    prepared = _prepare_message(input)
    return await _queue_messages(
        devices,
        sms_store,
        fcm,
        notify,
        device,
        prepared.message,
        [prepared],
        webhooks=webhooks,
    )


async def send_bulk_sms(
    devices: DeviceStore,
    sms_store: SmsStore,
    fcm: SmsTransport,
    notify: NotifyFn,
    input: SendBulkSmsInput | Mapping[str, Any],
    *,
    webhooks: WebhookStore | None = None,
) -> SendSmsResult:
    if isinstance(input, SendBulkSmsInput):
        dev_id = input.device_id
        raw_tpl: Any = input.message_template
        if raw_tpl is not None and (
            not isinstance(raw_tpl, str) or has_invalid_text(raw_tpl)
        ):
            raise bad_request("messageTemplate must be a string")
        template = raw_tpl or ""
        raw_messages = input.messages
    elif isinstance(input, Mapping):
        dev_id = str(input.get("deviceId") or input.get("device_id") or "")
        raw_tpl = (
            input["messageTemplate"]
            if "messageTemplate" in input
            else input.get("message_template", "")
        )
        if raw_tpl is not None and (
            not isinstance(raw_tpl, str) or has_invalid_text(raw_tpl)
        ):
            raise bad_request("messageTemplate must be a string")
        template = raw_tpl or ""
        raw_messages = input.get("messages")  # type: ignore[assignment]
    else:
        raise bad_request("Expected object")

    device = await _enabled_device(devices, dev_id)
    if not isinstance(raw_messages, (list, tuple)) or len(raw_messages) == 0:
        raise bad_request("Invalid message list")

    prepared: list[_PreparedMessage] = []
    for idx, entry in enumerate(raw_messages):
        label = f"messages[{idx}]: "
        if isinstance(entry, Mapping):
            if entry.get("subject") is not None or entry.get("attachments") is not None:
                raise bad_request(
                    f"{label}send-bulk-sms sends SMS only; send an MMS with send-sms"
                )
        prepared.append(_prepare_message(entry, label))

    return await _queue_messages(
        devices,
        sms_store,
        fcm,
        notify,
        device,
        template,
        prepared,
        webhooks=webhooks,
    )


def _millis_to_datetime(ms: Any, field_name: str) -> datetime:
    if isinstance(ms, bool):
        raise bad_request(f"Invalid {field_name}")
    if isinstance(ms, float):
        if not math.isfinite(ms) or not ms.is_integer():
            raise bad_request(f"Invalid {field_name}")
        ms = int(ms)
    elif not isinstance(ms, int):
        raise bad_request(f"Invalid {field_name}")
    try:
        return datetime.fromtimestamp(ms / 1000.0, tz=timezone.utc)
    except (OverflowError, OSError, ValueError):
        raise bad_request(f"Invalid {field_name}") from None


async def receive_sms(
    devices: DeviceStore,
    sms_store: SmsStore,
    notify: NotifyFn,
    input: ReceiveSmsInput | Mapping[str, Any],
    *,
    webhooks: WebhookStore | None = None,
    _created_out: list[bool] | None = None,
) -> Sms:
    explicit_sms_id_val: str | None = None
    if isinstance(input, ReceiveSmsInput):
        dev_id = input.device_id
        sender = input.sender
        message = input.message
        raw_subject = input.subject
        raw_attachments = input.attachments
        received_at_raw = input.received_at
        received_at_ms = input.received_at_in_millis
        if input.sms_id is not None:
            if not isinstance(input.sms_id, str) or not is_uuid(input.sms_id):
                raise bad_request("Invalid smsId")
            explicit_sms_id_val = canonical_id(input.sms_id)
    elif isinstance(input, Mapping):
        dev_id = str(input.get("deviceId") or input.get("device_id") or "")
        sender = input.get("sender")  # type: ignore[assignment]
        message = input.get("message")
        raw_subject = input.get("subject")
        raw_attachments = input.get("attachments")
        received_at_raw = (
            input["receivedAt"] if "receivedAt" in input else input.get("received_at")
        )
        received_at_ms = (
            input["receivedAtInMillis"]
            if "receivedAtInMillis" in input
            else input.get("received_at_in_millis")
        )
        if "smsId" in input or "sms_id" in input:
            raw_sid = input["smsId"] if "smsId" in input else input["sms_id"]
            if not isinstance(raw_sid, str) or not is_uuid(raw_sid):
                raise bad_request("Invalid smsId")
            explicit_sms_id_val = canonical_id(raw_sid)
    else:
        raise bad_request("Expected object")

    if not is_uuid(dev_id):
        raise bad_request("Invalid device id")
    if not isinstance(sender, str) or not sender.strip() or has_invalid_text(sender):
        raise bad_request("Sender is required")
    if message is not None and (
        not isinstance(message, str) or has_invalid_text(message)
    ):
        raise bad_request("Message must be a string")

    has_attachments = isinstance(raw_attachments, (list, tuple)) and len(raw_attachments) > 0
    if not message and not has_attachments:
        raise bad_request("Message is required")

    subject = parse_subject(raw_subject, 0)
    attachments = (
        [] if raw_attachments is None else decode_attachments(raw_attachments, 0)
    )

    target_dev = canonical_id(dev_id)
    device = await devices.get_by_id(target_dev)
    if device is None:
        raise not_found("Device not found")

    # Explicit `is not None` so Unix epoch `0` is preserved cleanly.
    has_explicit_ts = (received_at_ms is not None) or (
        received_at_raw is not None
    )
    parsed_ts: datetime | None = None
    if received_at_ms is not None:
        parsed_ts = _millis_to_datetime(received_at_ms, "receivedAt")
    elif received_at_raw is not None:
        if isinstance(received_at_raw, str):
            if not _RFC3339_DATETIME_RE.fullmatch(received_at_raw):
                raise bad_request("Invalid receivedAt")
        elif not isinstance(received_at_raw, datetime):
            raise bad_request("Invalid receivedAt")
        try:
            parsed_ts = parse_iso(received_at_raw)
        except Exception:
            raise bad_request("Invalid receivedAt") from None

    msg_str = message if message is not None else ""
    ts_fp = ensure_utc(parsed_ts).isoformat() if parsed_ts is not None else ""
    att_fp = tuple(
        (a.content_type, a.name or "", len(a.data)) for a in attachments
    )
    fp = (target_dev, sender, msg_str, subject or "", ts_fp, att_fp)

    now_mono = time.monotonic()
    _sweep_uncertain_inbound(now_mono)
    explicit_sms_id = explicit_sms_id_val is not None
    reused_uncertain_id = False
    if explicit_sms_id_val is not None:
        effective_sms_id = explicit_sms_id_val
        received_at = parsed_ts if parsed_ts is not None else utc_now()
    else:
        stashed = _UNCERTAIN_INBOUND_IDS.get(fp)
        if stashed is not None and stashed[2] > now_mono:
            effective_sms_id, stashed_ts, _ = stashed
            received_at = parsed_ts if parsed_ts is not None else stashed_ts
            reused_uncertain_id = True
        else:
            if stashed is not None:
                _UNCERTAIN_INBOUND_IDS.pop(fp, None)
            effective_sms_id = str(uuid.uuid4())
            received_at = parsed_ts if parsed_ts is not None else utc_now()

    def _stash_uncertain() -> None:
        if not explicit_sms_id:
            now_m = time.monotonic()
            _sweep_uncertain_inbound(now_m)
            _UNCERTAIN_INBOUND_IDS.pop(fp, None)
            _UNCERTAIN_INBOUND_IDS[fp] = (
                effective_sms_id,
                received_at,
                now_m + _UNCERTAIN_INBOUND_TTL_S,
            )
            while len(_UNCERTAIN_INBOUND_IDS) > _UNCERTAIN_INBOUND_MAX:
                _UNCERTAIN_INBOUND_IDS.popitem(last=False)

    if attachments and (explicit_sms_id or reused_uncertain_id):
        existing_pre = await sms_store.get_by_id(effective_sms_id)
        if existing_pre is not None:
            if (
                canonical_id(existing_pre.device_id) != target_dev
                or (existing_pre.type or "").upper() != "RECEIVED"
            ):
                raise HttpError(409, "smsId already exists")
            _UNCERTAIN_INBOUND_IDS.pop(fp, None)
            if existing_pre.id in _PENDING_NON_ATOMIC_WEBHOOKS:
                await notify("message.received", existing_pre.id)
                _PENDING_NON_ATOMIC_WEBHOOKS.pop(existing_pre.id, None)
            return existing_pre

    saved: list[MmsAttachment] = []
    for att in attachments:
        saved.append(
            await sms_store.save_media(
                NewMedia(
                    device_id=device.id,
                    content_type=att.content_type,
                    name=att.name,
                    data=att.data,
                )
            )
        )

    use_atomic_webhooks = _can_atomic_webhooks(sms_store, webhooks)
    receive_inbound_fn: Callable[..., Awaitable[tuple[Sms, bool, bool]]] | None = (
        getattr(sms_store, "receive_inbound", None)
    )

    if receive_inbound_fn is not None:
        async def _call_receive_inbound() -> tuple[Sms, bool, bool]:
            assert receive_inbound_fn is not None
            kwargs: dict[str, Any] = {
                "id": effective_sms_id,
                "explicit_sms_id": explicit_sms_id,
                "deduplicate_by_timestamp": has_explicit_ts,
                "device_id": target_dev,
                "sender": sender,
                "message": msg_str,
                "subject": subject,
                "attachments": saved if saved else None,
                "received_at": received_at,
                "atomic_webhook_event": (
                    "message.received" if use_atomic_webhooks else None
                ),
            }
            try:
                sig = inspect.signature(receive_inbound_fn)
                params = sig.parameters
                if "devices" in params or any(
                    p.kind == inspect.Parameter.VAR_KEYWORD
                    for p in params.values()
                ):
                    kwargs["devices"] = devices
            except (TypeError, ValueError):
                pass
            return await receive_inbound_fn(**kwargs)

        async def _probe_existing_after_err() -> Sms | None:
            for probe_idx in range(2):
                try:
                    row = await sms_store.get_by_id(effective_sms_id)
                    if row is not None:
                        if (
                            canonical_id(row.device_id) != target_dev
                            or (row.type or "").upper() != "RECEIVED"
                        ):
                            raise HttpError(409, "smsId already exists")
                        return row
                    if probe_idx == 0:
                        await asyncio.sleep(0.015)
                except HttpError:
                    raise
                except Exception:
                    if probe_idx == 0:
                        await asyncio.sleep(0.015)
            return None

        try:
            sms_row, created, webhooks_enqueued = await _call_receive_inbound()
        except HttpError:
            raise
        except Exception:
            _stash_uncertain()
            recovered = await _probe_existing_after_err()
            if recovered is not None:
                _UNCERTAIN_INBOUND_IDS.pop(fp, None)
                if not use_atomic_webhooks:
                    try:
                        await notify("message.received", recovered.id)
                    except Exception:
                        _remember_pending_inbound_webhook(recovered.id)
                        _stash_uncertain()
                        raise
                    _PENDING_NON_ATOMIC_WEBHOOKS.pop(recovered.id, None)
                if _created_out is not None:
                    _created_out.append(True)
                return recovered

            try:
                sms_row, created, webhooks_enqueued = (
                    await _call_receive_inbound()
                )
            except HttpError:
                raise
            except Exception:
                recovered2 = await _probe_existing_after_err()
                if recovered2 is not None:
                    _UNCERTAIN_INBOUND_IDS.pop(fp, None)
                    if not use_atomic_webhooks:
                        try:
                            await notify("message.received", recovered2.id)
                        except Exception:
                            _remember_pending_inbound_webhook(recovered2.id)
                            _stash_uncertain()
                            raise
                        _PENDING_NON_ATOMIC_WEBHOOKS.pop(recovered2.id, None)
                    if _created_out is not None:
                        _created_out.append(True)
                    return recovered2
                if not use_atomic_webhooks:
                    _remember_pending_inbound_webhook(effective_sms_id)
                _stash_uncertain()
                raise

        _UNCERTAIN_INBOUND_IDS.pop(fp, None)
        need_notify = (created and not webhooks_enqueued) or (
            sms_row.id in _PENDING_NON_ATOMIC_WEBHOOKS
        )
        if need_notify:
            try:
                await notify("message.received", sms_row.id)
            except Exception:
                _remember_pending_inbound_webhook(sms_row.id)
                _stash_uncertain()
                raise
            _PENDING_NON_ATOMIC_WEBHOOKS.pop(sms_row.id, None)
        if (created or reused_uncertain_id) and _created_out is not None:
            _created_out.append(True)
        return sms_row

    # Fallback SmsStore without `receive_inbound`
    async with _hold_fallback_sms_lock(target_dev):
        existing_by_id = await sms_store.get_by_id(effective_sms_id)
        if existing_by_id is not None:
            if (
                canonical_id(existing_by_id.device_id) != target_dev
                or (existing_by_id.type or "").upper() != "RECEIVED"
            ):
                raise HttpError(409, "smsId already exists")
            _UNCERTAIN_INBOUND_IDS.pop(fp, None)
            if existing_by_id.id in _PENDING_NON_ATOMIC_WEBHOOKS:
                await notify("message.received", existing_by_id.id)
                _PENDING_NON_ATOMIC_WEBHOOKS.pop(existing_by_id.id, None)
            return existing_by_id

        if not explicit_sms_id and has_explicit_ts:
            target_ts = ensure_utc(received_at)
            target_att_sig = [
                (a.content_type, a.name, a.size) for a in saved
            ]
            recent = await sms_store.list_by_device(
                target_dev, ListSmsOptions(type="received", page=1, limit=50)
            )
            for cand in recent.data:
                if (
                    (cand.type or "").upper() == "RECEIVED"
                    and cand.received_at is not None
                    and ensure_utc(cand.received_at) == target_ts
                    and cand.sender == sender
                    and (cand.message or "") == msg_str
                    and cand.subject == subject
                    and [
                        (a.content_type, a.name, a.size)
                        for a in (cand.attachments or ())
                    ]
                    == target_att_sig
                ):
                    _UNCERTAIN_INBOUND_IDS.pop(fp, None)
                    if cand.id in _PENDING_NON_ATOMIC_WEBHOOKS:
                        await notify("message.received", cand.id)
                        _PENDING_NON_ATOMIC_WEBHOOKS.pop(cand.id, None)
                    return cand

        try:
            created_row = await sms_store.create(
                NewSms(
                    id=effective_sms_id,
                    device_id=device.id,
                    message=msg_str,
                    subject=subject,
                    attachments=saved if saved else None,
                    type="RECEIVED",
                    status="received",
                    sender=sender,
                    received_at=received_at,
                )
            )
        except HttpError:
            raise
        except Exception:
            _stash_uncertain()
            raise

        _UNCERTAIN_INBOUND_IDS.pop(fp, None)
        try:
            await devices.increment_received_count(device.id, 1)
        except Exception:
            _remember_pending_inbound_webhook(created_row.id)
            _stash_uncertain()
            raise

        try:
            await notify("message.received", created_row.id)
        except Exception:
            _remember_pending_inbound_webhook(created_row.id)
            _stash_uncertain()
            raise

        _PENDING_NON_ATOMIC_WEBHOOKS.pop(created_row.id, None)
        if _created_out is not None:
            _created_out.append(True)
        return created_row


async def _transition_sms_status_atomic(
    sms_store: SmsStore,
    *,
    device_id: str,
    sms_id: str,
    batch_id: str | None,
    normalized: str,
    sent_at: datetime | None = None,
    delivered_at: datetime | None = None,
    failed_at: datetime | None = None,
    error_code: str | None = None,
    error_message: str | None = None,
    only_from_pending: bool = False,
    atomic_webhook_event: str | None = None,
    webhooks_enqueued_out: list[bool] | None = None,
) -> tuple[Sms, bool]:
    target_dev = canonical_id(device_id)
    target_sms = canonical_id(sms_id)
    target_batch = canonical_id(batch_id) if batch_id is not None else None

    transition_fn: Callable[..., Awaitable[tuple[Sms, bool]]] | None = getattr(
        sms_store, "transition_status", None
    )
    if transition_fn is not None:
        kwargs: dict[str, Any] = {
            "device_id": target_dev,
            "sms_id": target_sms,
            "batch_id": target_batch,
            "normalized": normalized,
            "sent_at": sent_at,
            "delivered_at": delivered_at,
            "failed_at": failed_at,
            "error_code": error_code,
            "error_message": error_message,
        }
        try:
            sig = inspect.signature(transition_fn)
            params = sig.parameters
            has_var_kw = any(
                p.kind == inspect.Parameter.VAR_KEYWORD
                for p in params.values()
            )
            if "only_from_pending" in params or has_var_kw:
                kwargs["only_from_pending"] = only_from_pending
            elif only_from_pending:
                existing_pre = await sms_store.get_by_id(target_sms)
                if (
                    existing_pre is not None
                    and (existing_pre.status or "").strip().lower() != "pending"
                ):
                    return existing_pre, False
            if (
                atomic_webhook_event is not None
                and ("atomic_webhook_event" in params or has_var_kw)
                and ("webhooks_enqueued_out" in params or has_var_kw)
            ):
                kwargs["atomic_webhook_event"] = atomic_webhook_event
                kwargs["webhooks_enqueued_out"] = webhooks_enqueued_out
        except (TypeError, ValueError):
            pass
        return await transition_fn(**kwargs)

    async with _hold_fallback_sms_lock(target_dev):
        existing = await sms_store.get_by_id(target_sms)
        if existing is None:
            raise not_found("SMS not found")
        if canonical_id(existing.device_id) != target_dev:
            raise HttpError(403, "SMS does not belong to this device")

        rollup_batch_id: str | None = None
        if target_batch is not None:
            batch = await sms_store.get_batch_by_id(target_batch)
            if batch is not None and canonical_id(batch.device_id) != target_dev:
                raise HttpError(403, "SMS batch does not belong to this device")
            if (existing.type or "").upper() == "RECEIVED" or (
                existing.status or ""
            ).lower() == "received":
                raise bad_request("Cannot update status of a received SMS")
            if (
                existing.sms_batch_id is None
                or canonical_id(existing.sms_batch_id) != target_batch
            ):
                raise bad_request("smsBatchId does not match SMS batch")
            rollup_batch_id = target_batch
        else:
            if (existing.type or "").upper() == "RECEIVED" or (
                existing.status or ""
            ).lower() == "received":
                raise bad_request("Cannot update status of a received SMS")
            if existing.sms_batch_id is not None:
                rollup_batch_id = canonical_id(existing.sms_batch_id)

        current = (existing.status or "").strip().lower()
        norm_rank = _STATUS_RANK[normalized]
        curr_rank = _STATUS_RANK.get(current, 0)

        if (
            only_from_pending or error_code == "COMMAND_EXPIRED"
        ) and current != "pending":
            return existing, False

        if norm_rank <= curr_rank or current in _TERMINAL_STATUSES:
            if (
                normalized == "sent"
                and sent_at is not None
                and existing.sent_at is None
            ):
                await sms_store.update(
                    target_sms,
                    SmsUpdate(sent_at=sent_at),
                )
            return existing, False

        patch = SmsUpdate(status=normalized)
        if normalized == "sent":
            if sent_at is not None and existing.sent_at is None:
                patch.sent_at = sent_at
        elif normalized == "delivered":
            if sent_at is not None and existing.sent_at is None:
                patch.sent_at = sent_at
            if delivered_at is not None and existing.delivered_at is None:
                patch.delivered_at = delivered_at
        elif normalized == "failed":
            if failed_at is not None:
                if existing.failed_at is None:
                    patch.failed_at = failed_at
                patch.error_code = error_code
                patch.error_message = error_message or "Unknown error"
            else:
                if error_code is not None:
                    patch.error_code = error_code
                if error_message is not None:
                    patch.error_message = error_message

        maybe_updated = await sms_store.update(target_sms, patch)
        if maybe_updated is None:
            raise not_found("SMS not found")
        updated = maybe_updated

        if rollup_batch_id is not None:
            siblings = await sms_store.list_for_batch(rollup_batch_id)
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
                if success_count + failure_count == len(siblings):
                    all_failed = failure_count == len(siblings)
                    existing_batch = await sms_store.get_batch_by_id(
                        rollup_batch_id
                    )
                    comp_at = (
                        existing_batch.completed_at
                        if existing_batch is not None
                        and existing_batch.completed_at is not None
                        else utc_now()
                    )
                    await sms_store.update_batch(
                        rollup_batch_id,
                        SmsBatchUpdate(
                            status="failed" if all_failed else "completed",
                            success_count=success_count,
                            failure_count=failure_count,
                            completed_at=comp_at,
                        ),
                    )
                else:
                    await sms_store.update_batch(
                        rollup_batch_id,
                        SmsBatchUpdate(
                            success_count=success_count,
                            failure_count=failure_count,
                        ),
                    )

        return updated, True


async def update_sms_status(
    sms_store: SmsStore,
    notify: NotifyFn,
    input: UpdateSmsStatusInput | Mapping[str, Any],
    *,
    only_from_pending: bool = False,
    webhooks: WebhookStore | None = None,
    _transitioned_out: list[tuple[str, Sms]] | None = None,
) -> dict[str, Any]:
    effective_only_pending = only_from_pending
    if isinstance(input, UpdateSmsStatusInput):
        dev_id: Any = input.device_id
        sms_id: Any = input.sms_id
        raw_batch: Any = input.sms_batch_id
        raw_status: Any = input.status
        sent_ms: Any = input.sent_at_in_millis
        delivered_ms: Any = input.delivered_at_in_millis
        failed_ms: Any = input.failed_at_in_millis
        error_code: Any = input.error_code
        error_message: Any = input.error_message
        effective_only_pending = bool(
            only_from_pending or input.only_from_pending
        )
    elif isinstance(input, Mapping):
        dev_id = (
            input["deviceId"] if "deviceId" in input else input.get("device_id")
        )
        sms_id = input["smsId"] if "smsId" in input else input.get("sms_id")
        raw_batch = (
            input["smsBatchId"]
            if "smsBatchId" in input
            else input.get("sms_batch_id")
        )
        raw_status = input.get("status")
        sent_ms = (
            input["sentAtInMillis"]
            if "sentAtInMillis" in input
            else input.get("sent_at_in_millis")
        )
        delivered_ms = (
            input["deliveredAtInMillis"]
            if "deliveredAtInMillis" in input
            else input.get("delivered_at_in_millis")
        )
        failed_ms = (
            input["failedAtInMillis"]
            if "failedAtInMillis" in input
            else input.get("failed_at_in_millis")
        )
        error_code = (
            input["errorCode"] if "errorCode" in input else input.get("error_code")
        )
        error_message = (
            input["errorMessage"]
            if "errorMessage" in input
            else input.get("error_message")
        )
    else:
        raise bad_request("Expected object")

    if not is_uuid(dev_id):
        raise bad_request("Invalid device id")
    if not is_uuid(sms_id):
        raise bad_request("Invalid smsId")
    batch_id: str | None = None
    if raw_batch is not None:
        if not is_uuid(raw_batch):
            raise bad_request("Invalid smsBatchId")
        batch_id = canonical_id(raw_batch)
    if (
        not isinstance(raw_status, str)
        or not raw_status.strip()
        or has_invalid_text(raw_status)
    ):
        raise bad_request("status is required")
    normalized = raw_status.strip().lower()
    if normalized not in _VALID_SMS_STATUSES:
        raise bad_request("Invalid SMS status")
    if error_code is not None and (
        not isinstance(error_code, str) or has_invalid_text(error_code)
    ):
        raise bad_request("Invalid errorCode")
    if error_message is not None and (
        not isinstance(error_message, str) or has_invalid_text(error_message)
    ):
        raise bad_request("Invalid errorMessage")

    parsed_sent_at = (
        _millis_to_datetime(sent_ms, "sentAtInMillis")
        if sent_ms is not None
        else None
    )
    parsed_delivered_at = (
        _millis_to_datetime(delivered_ms, "deliveredAtInMillis")
        if delivered_ms is not None
        else None
    )
    parsed_failed_at = (
        _millis_to_datetime(failed_ms, "failedAtInMillis")
        if failed_ms is not None
        else None
    )

    target_dev = canonical_id(dev_id)
    target_sms = canonical_id(sms_id)
    acknowledged = {"success": True, "message": "SMS status updated successfully"}

    event = (
        "message.sent"
        if normalized == "sent"
        else "message.delivered"
        if normalized == "delivered"
        else "message.failed"
        if normalized == "failed"
        else "message.status"
    )
    use_atomic_webhooks = _can_atomic_webhooks(sms_store, webhooks)
    enqueued_flag: list[bool] = []

    updated, transitioned = await _transition_sms_status_atomic(
        sms_store,
        device_id=target_dev,
        sms_id=target_sms,
        batch_id=batch_id,
        normalized=normalized,
        sent_at=parsed_sent_at,
        delivered_at=parsed_delivered_at,
        failed_at=parsed_failed_at,
        error_code=error_code,
        error_message=error_message,
        only_from_pending=effective_only_pending,
        atomic_webhook_event=event if use_atomic_webhooks else None,
        webhooks_enqueued_out=enqueued_flag,
    )

    pending_key = (updated.id, event)
    if transitioned:
        if not enqueued_flag:
            try:
                await notify(event, updated.id)
            except Exception:
                _remember_pending_status_webhook(pending_key)
                raise
            _PENDING_NON_ATOMIC_STATUS_WEBHOOKS.pop(pending_key, None)
        if _transitioned_out is not None:
            _transitioned_out.append((event, updated))
    elif not use_atomic_webhooks and _has_pending_status_webhook(pending_key):
        await notify(event, updated.id)
        _PENDING_NON_ATOMIC_STATUS_WEBHOOKS.pop(pending_key, None)
        if _transitioned_out is not None:
            _transitioned_out.append((event, updated))
    return acknowledged


async def get_messages(
    sms_store: SmsStore,
    device_id: str,
    opts: ListSmsOptions | Mapping[str, Any] | None = None,
) -> Paginated[Sms]:
    if not is_uuid(device_id):
        raise bad_request("Invalid device id")
    if opts is None:
        parsed_opts = ListSmsOptions()
    elif isinstance(opts, ListSmsOptions):
        if opts.type is not None and opts.type not in ("sent", "received", "all"):
            raise bad_request("type must be sent, received, or all")
        if opts.page is not None and (
            not is_int(opts.page) or opts.page < 1 or opts.page > PG_INT4_MAX
        ):
            raise bad_request("Invalid page")
        if opts.limit is not None and (
            not is_int(opts.limit) or opts.limit < 1 or opts.limit > PG_INT4_MAX
        ):
            raise bad_request("Invalid limit")
        parsed_opts = opts
    elif isinstance(opts, Mapping):
        msg_type = opts.get("type")
        if msg_type is not None and msg_type not in ("sent", "received", "all"):
            raise bad_request("type must be sent, received, or all")
        page = opts.get("page")
        limit = opts.get("limit")
        if page is not None and (
            not is_int(page) or page < 1 or page > PG_INT4_MAX
        ):
            raise bad_request("Invalid page")
        if limit is not None and (
            not is_int(limit) or limit < 1 or limit > PG_INT4_MAX
        ):
            raise bad_request("Invalid limit")
        parsed_opts = ListSmsOptions(type=msg_type, page=page, limit=limit)
    else:
        raise bad_request("Invalid options")
    return await sms_store.list_by_device(canonical_id(device_id), parsed_opts)


async def get_received_sms(
    sms_store: SmsStore,
    device_id: str,
    opts: ListSmsOptions | Mapping[str, Any] | None = None,
) -> Paginated[Sms]:
    if opts is None:
        merged = ListSmsOptions(type="received")
    elif isinstance(opts, ListSmsOptions):
        merged = ListSmsOptions(type="received", page=opts.page, limit=opts.limit)
    elif isinstance(opts, Mapping):
        d = dict(opts)
        d["type"] = "received"
        return await get_messages(sms_store, device_id, d)
    else:
        raise bad_request("Invalid options")
    return await get_messages(sms_store, device_id, merged)


async def get_sms(
    sms_store: SmsStore,
    device_id: str,
    sms_id: str,
) -> Sms:
    if not is_uuid(device_id):
        raise bad_request("Invalid device id")
    if not is_uuid(sms_id):
        raise bad_request("Invalid smsId")
    row = await sms_store.get_by_id(canonical_id(sms_id))
    if row is None:
        raise not_found("SMS not found")
    if canonical_id(row.device_id) != canonical_id(device_id):
        raise HttpError(403, "SMS does not belong to this device")
    return row


async def get_media(
    sms_store: SmsStore,
    device_id: str,
    media_id: str,
) -> Media:
    if not is_uuid(device_id):
        raise bad_request("Invalid device id")
    if not is_uuid(media_id):
        raise bad_request("Invalid mediaId")
    row = await sms_store.get_media(canonical_id(media_id))
    if row is None:
        raise not_found("Media not found")
    if canonical_id(row.device_id) != canonical_id(device_id):
        raise HttpError(403, "Media does not belong to this device")
    encoded = base64.b64encode(row.data).decode("ascii")
    return Media(
        id=row.id,
        device_id=row.device_id,
        content_type=row.content_type,
        name=row.name,
        size=row.size,
        data=encoded,
        created_at=row.created_at,
    )


async def get_sms_batch(
    sms_store: SmsStore,
    device_id: str,
    batch_id: str,
) -> SmsBatchWithMessages:
    if not is_uuid(device_id):
        raise bad_request("Invalid device id")
    if not is_uuid(batch_id):
        raise bad_request("Invalid smsBatchId")
    target_batch = canonical_id(batch_id)
    batch = await sms_store.get_batch_by_id(target_batch)
    if batch is None:
        raise not_found("SMS batch not found")
    if canonical_id(batch.device_id) != canonical_id(device_id):
        raise HttpError(403, "SMS batch does not belong to this device")
    messages = await sms_store.list_for_batch(target_batch)
    return SmsBatchWithMessages(batch=batch, messages=messages)
