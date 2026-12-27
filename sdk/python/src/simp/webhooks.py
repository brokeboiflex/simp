from __future__ import annotations

import asyncio
from collections.abc import (
    Awaitable,
    Callable,
    Mapping,
    Sequence,
    Set as AbstractSet,
)
from datetime import timedelta
from enum import StrEnum
import hashlib
import hmac
import inspect
from typing import Any, cast
import urllib.parse

import httpx

from .abstractions import (
    UNSET,
    ListNotificationsOptions,
    NewWebhookNotification,
    NewWebhookSubscription,
    WebhookNotificationUpdate,
    WebhookStore,
    WebhookSubscriptionUpdate,
    _UnsetType,
)
from .domain import (
    PG_INT4_MAX,
    Paginated,
    WebhookNotification,
    WebhookSubscription,
    canonical_id,
    compact_json_dumps,
    has_invalid_text,
    is_int,
    is_uuid,
    utc_now,
)
from .errors import bad_request, not_found


class WebhookEvent(StrEnum):
    MESSAGE_RECEIVED = "message.received"
    MESSAGE_SENT = "message.sent"
    MESSAGE_DELIVERED = "message.delivered"
    MESSAGE_FAILED = "message.failed"
    MESSAGE_STATUS = "message.status"
    NOTIFICATIONS_POSTED = "notifications.posted"
    NOTIFICATIONS_REMOVED = "notifications.removed"
    SIGNALS_STATUS = "signals.status"
    VOICE_CALL = "voice.call"
    VOICE_HEALTH = "voice.health"
    SCREEN_SESSION = "screen.session"


ALL_WEBHOOK_EVENTS: frozenset[str] = frozenset(e.value for e in WebhookEvent)
BACKOFF_SECONDS: tuple[int, ...] = (30, 120, 600, 3600, 21600)
MAX_ATTEMPTS = 6
_MAX_WEBHOOK_RESPONSE_DRAIN_BYTES = 4096


def _validate_delivery_url(raw_url: Any, empty_message: str) -> str:
    if (
        not isinstance(raw_url, str)
        or not raw_url.strip()
        or raw_url != raw_url.strip()
        or any(ch in raw_url for ch in ("\r", "\n", "\t", " "))
        or has_invalid_text(raw_url)
    ):
        raise bad_request(empty_message)
    try:
        parts = urllib.parse.urlsplit(raw_url)
        _ = parts.port
    except ValueError as exc:
        raise bad_request("deliveryUrl must be a valid HTTP or HTTPS URL") from exc
    if parts.scheme.lower() not in ("http", "https") or not parts.hostname:
        raise bad_request("deliveryUrl must be a valid HTTP or HTTPS URL")
    return raw_url


def sign_webhook_payload(signing_secret: str, raw_body: bytes | str) -> str:
    """Compute lowercase hex HMAC-SHA256 over the raw request body bytes."""
    body_bytes = (
        raw_body.encode("utf-8") if isinstance(raw_body, str) else bytes(raw_body)
    )
    return hmac.new(
        signing_secret.encode("utf-8"), body_bytes, hashlib.sha256
    ).hexdigest()


def verify_webhook_signature(
    signing_secret: str,
    raw_body: bytes | str,
    signature_header: str | None,
) -> bool:
    """Constant-time verification of `X-Anytech-Signature` over raw request body bytes."""
    if not signing_secret or not signature_header or not isinstance(signature_header, str):
        return False
    expected = sign_webhook_payload(signing_secret, raw_body)
    return hmac.compare_digest(expected.encode("ascii"), signature_header.lower().encode("utf-8"))


async def create_webhook(
    webhooks: WebhookStore,
    input: NewWebhookSubscription | Mapping[str, Any],
) -> WebhookSubscription:
    if isinstance(input, NewWebhookSubscription):
        parsed = input
    elif isinstance(input, Mapping):
        raw_url = (
            input["deliveryUrl"]
            if "deliveryUrl" in input
            else input.get("delivery_url")
        )
        raw_secret = (
            input["signingSecret"]
            if "signingSecret" in input
            else input.get("signing_secret")
        )
        raw_events = input.get("events")
        raw_active = (
            input["isActive"]
            if "isActive" in input
            else input.get("is_active", True)
        )
        validated_url = _validate_delivery_url(raw_url, "deliveryUrl is required")
        if (
            not isinstance(raw_secret, str)
            or not raw_secret.strip()
            or has_invalid_text(raw_secret)
        ):
            raise bad_request("signingSecret is required")
        if (
            not isinstance(raw_events, list)
            or len(raw_events) == 0
            or any(
                not isinstance(e, str) or not e.strip() or has_invalid_text(e)
                for e in raw_events
            )
        ):
            raise bad_request("events is required")
        if not isinstance(raw_active, bool):
            raise bad_request("isActive must be a boolean")
        parsed = NewWebhookSubscription(
            events=list(raw_events),
            delivery_url=validated_url,
            signing_secret=raw_secret,
            is_active=raw_active,
        )
    else:
        raise bad_request("Expected object")

    _validate_delivery_url(parsed.delivery_url, "deliveryUrl is required")
    if (
        not isinstance(parsed.signing_secret, str)
        or not parsed.signing_secret.strip()
        or has_invalid_text(parsed.signing_secret)
    ):
        raise bad_request("signingSecret is required")
    if (
        not isinstance(parsed.events, list)
        or len(parsed.events) == 0
        or any(
            not isinstance(e, str) or not e.strip() or has_invalid_text(e)
            for e in parsed.events
        )
    ):
        raise bad_request("events is required")
    if not isinstance(parsed.is_active, bool):
        raise bad_request("isActive must be a boolean")
    return await webhooks.create_subscription(parsed)


async def list_webhooks(webhooks: WebhookStore) -> list[WebhookSubscription]:
    return await webhooks.list_subscriptions()


async def get_webhook(
    webhooks: WebhookStore,
    id: str,
) -> WebhookSubscription | None:
    if not is_uuid(id):
        return None
    return await webhooks.get_subscription(canonical_id(id))


async def update_webhook(
    webhooks: WebhookStore,
    id: str,
    input: WebhookSubscriptionUpdate | Mapping[str, Any],
) -> WebhookSubscription:
    if not is_uuid(id):
        raise bad_request("Invalid webhook id")
    if isinstance(input, WebhookSubscriptionUpdate):
        patch = input
    elif isinstance(input, Mapping):
        patch = WebhookSubscriptionUpdate()
        if "isActive" in input or "is_active" in input:
            v = input["isActive"] if "isActive" in input else input["is_active"]
            if not isinstance(v, bool):
                raise bad_request("isActive must be a boolean")
            patch.is_active = v
        if "events" in input:
            ev = input["events"]
            if (
                not isinstance(ev, list)
                or len(ev) == 0
                or any(
                    not isinstance(x, str) or not x.strip() or has_invalid_text(x)
                    for x in ev
                )
            ):
                raise bad_request("events must be a non-empty list of strings")
            patch.events = list(ev)
        if "deliveryUrl" in input or "delivery_url" in input:
            url = (
                input["deliveryUrl"]
                if "deliveryUrl" in input
                else input["delivery_url"]
            )
            patch.delivery_url = _validate_delivery_url(
                url, "deliveryUrl must be a non-empty string"
            )
        if "signingSecret" in input or "signing_secret" in input:
            sec = (
                input["signingSecret"]
                if "signingSecret" in input
                else input["signing_secret"]
            )
            if not isinstance(sec, str) or not sec.strip() or has_invalid_text(sec):
                raise bad_request("signingSecret must be a non-empty string")
            patch.signing_secret = sec
    else:
        raise bad_request("Expected object")

    if not isinstance(patch.is_active, _UnsetType) and not isinstance(
        patch.is_active, bool
    ):
        raise bad_request("isActive must be a boolean")
    if not isinstance(patch.events, _UnsetType):
        ev = patch.events
        if (
            not isinstance(ev, list)
            or len(ev) == 0
            or any(
                not isinstance(x, str) or not x.strip() or has_invalid_text(x)
                for x in ev
            )
        ):
            raise bad_request("events must be a non-empty list of strings")
    if not isinstance(patch.delivery_url, _UnsetType):
        _validate_delivery_url(
            patch.delivery_url, "deliveryUrl must be a non-empty string"
        )
    if not isinstance(patch.signing_secret, _UnsetType):
        sec = patch.signing_secret
        if not isinstance(sec, str) or not sec.strip() or has_invalid_text(sec):
            raise bad_request("signingSecret must be a non-empty string")

    updated = await webhooks.update_subscription(canonical_id(id), patch)
    if updated is None:
        raise not_found("Webhook not found")
    return updated


async def list_notifications(
    webhooks: WebhookStore,
    opts: ListNotificationsOptions | Mapping[str, Any] | None = None,
) -> Paginated[WebhookNotification]:
    if opts is None:
        parsed = ListNotificationsOptions()
    elif isinstance(opts, ListNotificationsOptions):
        if opts.webhook_subscription_id is not None and not is_uuid(
            opts.webhook_subscription_id
        ):
            raise bad_request("webhookSubscriptionId must be a UUID")
        if opts.page is not None and (
            not is_int(opts.page) or opts.page < 1 or opts.page > PG_INT4_MAX
        ):
            raise bad_request("Invalid page")
        if opts.limit is not None and (
            not is_int(opts.limit) or opts.limit < 1 or opts.limit > PG_INT4_MAX
        ):
            raise bad_request("Invalid limit")
        if opts.event is not None and (
            not isinstance(opts.event, str) or has_invalid_text(opts.event)
        ):
            raise bad_request("Invalid event")
        parsed = ListNotificationsOptions(
            page=opts.page,
            limit=opts.limit,
            webhook_subscription_id=(
                canonical_id(opts.webhook_subscription_id)
                if opts.webhook_subscription_id
                else None
            ),
            event=opts.event,
        )
    elif isinstance(opts, Mapping):
        sub_id = (
            opts["webhookSubscriptionId"]
            if "webhookSubscriptionId" in opts
            else opts.get("webhook_subscription_id")
        )
        if sub_id is not None and not is_uuid(sub_id):
            raise bad_request("webhookSubscriptionId must be a UUID")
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
        ev = opts.get("event")
        if ev is not None and (not isinstance(ev, str) or has_invalid_text(ev)):
            raise bad_request("Invalid event")
        parsed = ListNotificationsOptions(
            page=page,
            limit=limit,
            webhook_subscription_id=canonical_id(sub_id) if sub_id else None,
            event=ev,
        )
    else:
        raise bad_request("Invalid options")
    return await webhooks.list_notifications(parsed)


async def enqueue_webhook(
    webhooks: WebhookStore | None,
    event: str,
    sms_id: str,
) -> None:
    if webhooks is None:
        return
    subscribers = await webhooks.list_active_subscriptions_for_event(event)
    if not subscribers:
        return
    now = utc_now()
    target_sms = canonical_id(sms_id)
    for sub in subscribers:
        await webhooks.create_notification(
            NewWebhookNotification(
                webhook_subscription_id=sub.id,
                event=event,
                payload={"event": event, "smsId": target_sms},
                sms_id=target_sms,
                next_delivery_attempt_at=now,
            )
        )


async def enqueue_device_event_webhook(
    webhooks: WebhookStore,
    device_id: str,
    event: Mapping[str, Any] | Any,
    *,
    deduplicate: bool = False,
) -> None:
    if isinstance(event, Mapping):
        ev_type = str(event["type"])
        ev_id = str(event["id"])
        seq = int(event["sequence"])
        data = dict(event["data"])
        created_at = int(event["createdAt"])
    else:
        ev_type = str(event.type)
        ev_id = str(event.id)
        seq = int(event.sequence)
        data = dict(event.data)
        created_at = int(event.created_at)

    subscribers = await webhooks.list_active_subscriptions_for_event(ev_type)
    if not subscribers:
        return
    now = utc_now()
    target_ev_id = canonical_id(ev_id)
    payload: dict[str, Any] = {
        "event": ev_type,
        "deviceId": canonical_id(device_id),
        "eventId": ev_id,
        "sequence": seq,
        "data": data,
        "createdAt": created_at,
    }
    can_list = deduplicate and hasattr(webhooks, "list_notifications")
    for sub in subscribers:
        if can_list:
            already_present = False
            first_page = await webhooks.list_notifications(
                ListNotificationsOptions(
                    page=1,
                    limit=200,
                    webhook_subscription_id=sub.id,
                    event=ev_type,
                )
            )
            if any(
                isinstance(n.payload, Mapping)
                and canonical_id(str(n.payload.get("eventId", "")))
                == target_ev_id
                for n in first_page.data
            ):
                already_present = True
            elif first_page.meta.total_pages > 1:
                for page_num in range(
                    2, min(first_page.meta.total_pages, 10) + 1
                ):
                    extra_page = await webhooks.list_notifications(
                        ListNotificationsOptions(
                            page=page_num,
                            limit=200,
                            webhook_subscription_id=sub.id,
                            event=ev_type,
                        )
                    )
                    if any(
                        isinstance(n.payload, Mapping)
                        and canonical_id(str(n.payload.get("eventId", "")))
                        == target_ev_id
                        for n in extra_page.data
                    ):
                        already_present = True
                        break
            if already_present:
                continue
        await webhooks.create_notification(
            NewWebhookNotification(
                webhook_subscription_id=sub.id,
                event=ev_type,
                payload=payload,
                sms_id=None,
                next_delivery_attempt_at=now,
            )
        )


async def _deliver_one(
    webhooks: WebhookStore,
    client: httpx.AsyncClient,
    notification: WebhookNotification,
    sub: WebhookSubscription,
    timeout_s: float = 10.0,
    *,
    timeout_seconds: float | None = None,
) -> bool:
    body_bytes = compact_json_dumps(notification.payload).encode("utf-8")
    signature = sign_webhook_payload(sub.signing_secret, body_bytes)
    effective_timeout = timeout_seconds if timeout_seconds is not None else timeout_s

    ok = False
    got_status = False
    try:
        async with asyncio.timeout(effective_timeout):
            async with client.stream(
                "POST",
                sub.delivery_url,
                content=body_bytes,
                headers={
                    "Content-Type": "application/json",
                    "X-Anytech-Signature": signature,
                    "X-Anytech-Event": notification.event,
                },
                follow_redirects=False,
                timeout=effective_timeout,
            ) as res:
                ok = 200 <= res.status_code < 300
                got_status = True
                try:
                    async with asyncio.timeout(0.25):
                        drained = 0
                        async for chunk in res.aiter_raw():
                            drained += len(chunk)
                            if drained >= _MAX_WEBHOOK_RESPONSE_DRAIN_BYTES:
                                break
                except Exception:
                    pass
    except Exception:
        if not got_status:
            ok = False

    now = utc_now()
    attempt = notification.delivery_attempt_count + 1
    patch = WebhookNotificationUpdate(
        delivery_attempt_count=attempt,
        last_delivery_attempt_at=now,
    )
    if ok:
        patch.delivered_at = now
        patch.next_delivery_attempt_at = None
    else:
        if attempt >= MAX_ATTEMPTS:
            patch.delivery_attempt_aborted_at = now
            patch.next_delivery_attempt_at = None
        else:
            patch.next_delivery_attempt_at = now + timedelta(
                seconds=BACKOFF_SECONDS[attempt - 1]
            )

    await webhooks.update_notification(notification.id, patch)
    await webhooks.increment_subscription_delivery_stats(sub.id, ok)
    return ok


_WEBHOOK_DELIVERY_CONCURRENCY = 32
_WEBHOOK_IN_FLIGHT_WINDOW = 96
_WEBHOOK_PER_SUB_CONCURRENCY = 4
_WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY = _WEBHOOK_PER_SUB_CONCURRENCY
_WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION = _WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY * 2


def _interleave_by_subscription(
    due: list[WebhookNotification],
) -> list[WebhookNotification]:
    if len(due) <= 1:
        return list(due)
    buckets: dict[str, list[WebhookNotification]] = {}
    for notif in due:
        buckets.setdefault(notif.webhook_subscription_id, []).append(notif)
    if len(buckets) <= 1:
        return list(due)
    queues = list(buckets.values())
    out: list[WebhookNotification] = []
    pos = 0
    while len(out) < len(due):
        progressed = False
        for q in queues:
            if pos < len(q):
                out.append(q[pos])
                progressed = True
        if not progressed:
            break
        pos += 1
    return out


async def _claim_or_list_due(
    webhooks: WebhookStore,
    batch_limit: int,
    effective_timeout: float,
    *,
    max_per_subscription: int | None = None,
    exclude_subscription_ids: Sequence[str] | None = None,
    skip_ids: AbstractSet[str] | None = None,
) -> list[WebhookNotification]:
    if batch_limit <= 0:
        return []
    claim_fn: Callable[..., Awaitable[list[WebhookNotification]]] | None = (
        getattr(webhooks, "claim_due_notifications", None)
    )
    if claim_fn is not None:
        now = utc_now()
        waves = max(
            1,
            (batch_limit + _WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY - 1)
            // _WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY,
        )
        lease_s = max(180.0, waves * float(effective_timeout) + 30.0)
        lease_until = now + timedelta(seconds=lease_s)
        kwargs: dict[str, Any] = {}
        try:
            sig = inspect.signature(claim_fn)
            params = sig.parameters
            has_var_kw = any(
                p.kind == inspect.Parameter.VAR_KEYWORD
                for p in params.values()
            )
            if has_var_kw or "max_per_subscription" in params:
                kwargs["max_per_subscription"] = max_per_subscription
            if has_var_kw or "exclude_subscription_ids" in params:
                kwargs["exclude_subscription_ids"] = exclude_subscription_ids
        except (TypeError, ValueError):
            kwargs = {}
        return await cast(Any, claim_fn)(
            now, batch_limit, lease_until, **kwargs
        )

    raw_due = await webhooks.list_due_notifications(max(500, batch_limit))
    excluded_set = {
        canonical_id(s)
        for s in (exclude_subscription_ids or ())
        if is_uuid(s)
    }
    per_sub_cap = (
        max(1, max_per_subscription)
        if max_per_subscription is not None
        else batch_limit
    )
    buckets: dict[str, list[WebhookNotification]] = {}
    for notif in raw_due:
        if skip_ids is not None and notif.id in skip_ids:
            continue
        sub_key = canonical_id(notif.webhook_subscription_id)
        if sub_key in excluded_set:
            continue
        bucket = buckets.setdefault(sub_key, [])
        if len(bucket) < per_sub_cap:
            bucket.append(notif)
    if not buckets:
        return []
    queues = list(buckets.values())
    out: list[WebhookNotification] = []
    pos = 0
    while len(out) < batch_limit:
        progressed = False
        for q in queues:
            if pos < len(q):
                out.append(q[pos])
                progressed = True
                if len(out) >= batch_limit:
                    break
        if not progressed:
            break
        pos += 1
    return out


async def _deliver_due_batch(
    webhooks: WebhookStore,
    client: httpx.AsyncClient,
    due: list[WebhookNotification],
    effective_timeout: float,
    is_stopped: Callable[[], bool] | None = None,
    global_sem: asyncio.Semaphore | None = None,
    per_sub_sems: dict[str, asyncio.Semaphore] | None = None,
    on_item_done: Callable[[str], None] | None = None,
) -> int:
    ordered = _interleave_by_subscription(due)
    sem = global_sem or asyncio.Semaphore(_WEBHOOK_DELIVERY_CONCURRENCY)
    sub_sems = per_sub_sems if per_sub_sems is not None else {}

    def _get_sub_sem(sub_id: str) -> asyncio.Semaphore:
        s = sub_sems.get(sub_id)
        if s is None:
            s = asyncio.Semaphore(_WEBHOOK_PER_SUB_CONCURRENCY)
            sub_sems[sub_id] = s
        return s

    async def _worker(notif: WebhookNotification) -> int:
        try:
            sub_sem = _get_sub_sem(notif.webhook_subscription_id)
            async with sub_sem:
                async with sem:
                    if is_stopped is not None and is_stopped():
                        return 0
                    sub = await webhooks.get_subscription(
                        notif.webhook_subscription_id
                    )
                    if sub is None or not sub.is_active:
                        await webhooks.update_notification(
                            notif.id,
                            WebhookNotificationUpdate(
                                next_delivery_attempt_at=None,
                                delivered_at=UNSET,
                            ),
                        )
                        return 0
                    return (
                        1
                        if await _deliver_one(
                            webhooks,
                            client,
                            notif,
                            sub,
                            timeout_s=effective_timeout,
                        )
                        else 0
                    )
        finally:
            if on_item_done is not None:
                on_item_done(notif.id)

    tasks = [asyncio.create_task(_worker(n)) for n in ordered]
    results = await asyncio.gather(*tasks)
    return sum(results)


async def deliver_due_webhooks_once(
    webhooks: WebhookStore,
    *,
    http_client: httpx.AsyncClient | None = None,
    batch_limit: int = 50,
    timeout_s: float = 10.0,
    timeout_seconds: float | None = None,
) -> int:
    """Process up to `batch_limit` due webhook notifications immediately."""
    effective_timeout = timeout_seconds if timeout_seconds is not None else timeout_s
    due = await _claim_or_list_due(webhooks, batch_limit, effective_timeout)
    if not due:
        return 0

    own_client = http_client is None
    client = http_client or httpx.AsyncClient()
    try:
        return await _deliver_due_batch(webhooks, client, due, effective_timeout)
    finally:
        if own_client:
            await client.aclose()


def start_webhook_delivery(
    webhooks: WebhookStore,
    interval_ms: int = 5000,
    *,
    http_client: httpx.AsyncClient | None = None,
    timeout_seconds: float = 10.0,
) -> Callable[[], None]:
    """Start background asyncio webhook delivery loop. Returns a stop() function."""
    stopped = False
    interval_s = max(0.01, interval_ms / 1000.0)

    async def _loop() -> None:
        own_client = http_client is None
        client = http_client or httpx.AsyncClient()
        global_sem = asyncio.Semaphore(_WEBHOOK_DELIVERY_CONCURRENCY)
        per_sub_sems: dict[str, asyncio.Semaphore] = {}
        active_tasks: set[asyncio.Task[Any]] = set()
        in_flight_ids: set[str] = set()
        in_flight_by_sub: dict[str, int] = {}
        subs_with_more_due: set[str] = set()
        refill_event = asyncio.Event()
        try:
            while not stopped:
                try:
                    await asyncio.wait_for(
                        refill_event.wait(), timeout=interval_s
                    )
                except asyncio.TimeoutError:
                    pass
                refill_event.clear()
                if stopped:
                    break
                try:
                    remaining = _WEBHOOK_IN_FLIGHT_WINDOW - len(in_flight_ids)
                    if remaining <= 0:
                        continue
                    saturated_subs = [
                        sid
                        for sid, cnt in in_flight_by_sub.items()
                        if cnt >= _WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY
                        and cnt > 0
                    ]
                    saturated_set = set(saturated_subs)
                    due = await _claim_or_list_due(
                        webhooks,
                        remaining,
                        timeout_seconds,
                        max_per_subscription=_WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION,
                        exclude_subscription_ids=saturated_subs,
                        skip_ids=in_flight_ids,
                    )
                    fresh = [n for n in due if n.id not in in_flight_ids][
                        :remaining
                    ]
                    sub_counts: dict[str, int] = {}
                    for n in fresh:
                        sk = canonical_id(n.webhook_subscription_id)
                        sub_counts[sk] = sub_counts.get(sk, 0) + 1

                    if len(fresh) < remaining:
                        for sid in list(subs_with_more_due):
                            if (
                                sid not in saturated_set
                                and sub_counts.get(sid, 0)
                                < _WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION
                            ):
                                subs_with_more_due.discard(sid)

                    if fresh and not stopped:
                        batch_sub_by_id: dict[str, str] = {}
                        for n in fresh:
                            sk = canonical_id(n.webhook_subscription_id)
                            batch_sub_by_id[n.id] = sk
                            in_flight_ids.add(n.id)
                            in_flight_by_sub[sk] = (
                                in_flight_by_sub.get(sk, 0) + 1
                            )
                        for sk, cnt in sub_counts.items():
                            if (
                                cnt >= _WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION
                                or len(fresh) >= remaining
                            ):
                                subs_with_more_due.add(sk)

                        def _make_on_item_done(
                            pending_map: dict[str, str],
                        ) -> Callable[[str], None]:
                            def _on_item_done(notif_id: str) -> None:
                                sub_id = pending_map.pop(notif_id, None)
                                if sub_id is None:
                                    return
                                in_flight_ids.discard(notif_id)
                                rem = in_flight_by_sub.get(sub_id, 0) - 1
                                if rem <= 0:
                                    in_flight_by_sub.pop(sub_id, None)
                                    rem = 0
                                else:
                                    in_flight_by_sub[sub_id] = rem
                                if (
                                    not stopped
                                    and sub_id in subs_with_more_due
                                    and rem
                                    < _WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY
                                ):
                                    subs_with_more_due.discard(sub_id)
                                    refill_event.set()

                            return _on_item_done

                        on_done = _make_on_item_done(batch_sub_by_id)

                        async def _run_claimed(
                            items: list[WebhookNotification] = fresh,
                            pending_map: dict[str, str] = batch_sub_by_id,
                            done_cb: Callable[[str], None] = on_done,
                        ) -> None:
                            try:
                                await _deliver_due_batch(
                                    webhooks,
                                    client,
                                    items,
                                    timeout_seconds,
                                    is_stopped=lambda: stopped,
                                    global_sem=global_sem,
                                    per_sub_sems=per_sub_sems,
                                    on_item_done=done_cb,
                                )
                            finally:
                                for leftover_id in list(pending_map.keys()):
                                    done_cb(leftover_id)

                        bg = asyncio.create_task(_run_claimed())
                        active_tasks.add(bg)
                        bg.add_done_callback(active_tasks.discard)
                except asyncio.CancelledError:
                    break
                except Exception:
                    pass
        finally:
            for bg in list(active_tasks):
                bg.cancel()
            if active_tasks:
                await asyncio.gather(*active_tasks, return_exceptions=True)
            if own_client:
                await client.aclose()

    task = asyncio.create_task(_loop())

    def _stop() -> None:
        nonlocal stopped
        stopped = True
        if not task.done():
            task.cancel()

    return _stop
