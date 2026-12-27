from __future__ import annotations

from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass
import inspect
from typing import Any

from .abstractions import (
    DeviceUpdate,
    ListNotificationsOptions,
    ListSmsOptions,
    NewWebhookSubscription,
    Stores,
    WebhookSubscriptionUpdate,
)
from .devices import (
    RegisterDeviceInput,
    UpdateDeviceInput,
    get_device,
    get_devices,
    register_device,
    revoke_device,
    update_device,
)
from .domain import (
    Device,
    Media,
    Paginated,
    RegisteredDevice,
    Sms,
    SmsBatchWithMessages,
    Stats,
    WebhookNotification,
    WebhookSubscription,
    canonical_id,
)
from .fcm import FcmClient, FcmConfig, SmsTransport
from .sms import (
    ReceiveSmsInput,
    SendBulkSmsInput,
    SendSmsInput,
    SendSmsResult,
    UpdateSmsStatusInput,
    get_media,
    get_messages,
    get_received_sms,
    get_sms,
    get_sms_batch,
    receive_sms,
    send_bulk_sms,
    send_sms,
    update_sms_status,
)
from .webhooks import (
    create_webhook,
    enqueue_webhook,
    get_webhook,
    list_notifications,
    list_webhooks,
    start_webhook_delivery,
    update_webhook,
)

OnSmsEventHook = Callable[[str, Sms], Awaitable[None] | None]


def _status_event(status: str | None) -> str:
    return {
        "sent": "message.sent",
        "delivered": "message.delivered",
        "failed": "message.failed",
    }.get((status or "").strip().lower(), "message.status")


@dataclass(slots=True)
class SenderConfig:
    stores: Stores
    server_secret: str
    fcm: FcmConfig | Mapping[str, Any]
    sms_transport: SmsTransport | None = None
    on_event: OnSmsEventHook | None = None


class Sender:
    """High-level facade over device, SMS/MMS, stats, and webhook operations."""

    def __init__(self, config: SenderConfig) -> None:
        self._config = config
        self._stores = config.stores
        self._transport: SmsTransport = (
            config.sms_transport
            if config.sms_transport is not None
            else FcmClient(config.fcm)
        )

    async def _notify(self, event: str, sms_id: str) -> None:
        if self._stores.webhooks is None:
            return
        await enqueue_webhook(self._stores.webhooks, event, sms_id)

    async def _invoke_on_event(self, event: str, sms_row: Sms) -> None:
        if self._config.on_event is None:
            return
        res = self._config.on_event(event, sms_row)
        if inspect.isawaitable(res):
            await res

    # ── Devices ────────────────────────────────────────────────────────
    async def register_device(
        self, input: RegisterDeviceInput | Mapping[str, Any]
    ) -> RegisteredDevice:
        return await register_device(self._stores.devices, input)

    async def update_device(
        self,
        device_id: str,
        input: UpdateDeviceInput | DeviceUpdate | Mapping[str, Any],
    ) -> Device:
        return await update_device(self._stores.devices, device_id, input)

    async def revoke_device(
        self,
        device_id: str,
        patch: UpdateDeviceInput | DeviceUpdate | Mapping[str, Any] | None = None,
    ) -> Device:
        return await revoke_device(self._stores.devices, device_id, patch)

    async def get_device(self, device_id: str) -> Device | None:
        return await get_device(self._stores.devices, device_id)

    async def get_devices(self) -> list[Device]:
        return await get_devices(self._stores.devices)

    # ── SMS / MMS ──────────────────────────────────────────────────────
    async def send_sms(
        self, input: SendSmsInput | Mapping[str, Any]
    ) -> SendSmsResult:
        return await send_sms(
            self._stores.devices,
            self._stores.sms,
            self._transport,
            self._notify,
            input,
            webhooks=self._stores.webhooks,
        )

    async def send_bulk_sms(
        self, input: SendBulkSmsInput | Mapping[str, Any]
    ) -> SendSmsResult:
        return await send_bulk_sms(
            self._stores.devices,
            self._stores.sms,
            self._transport,
            self._notify,
            input,
            webhooks=self._stores.webhooks,
        )

    async def receive_sms(
        self, input: ReceiveSmsInput | Mapping[str, Any]
    ) -> Sms:
        created_flag: list[bool] = []
        row = await receive_sms(
            self._stores.devices,
            self._stores.sms,
            self._notify,
            input,
            webhooks=self._stores.webhooks,
            _created_out=created_flag,
        )
        if created_flag:
            await self._invoke_on_event("message.received", row)
        return row

    async def update_sms_status(
        self,
        input: UpdateSmsStatusInput | Mapping[str, Any],
        *,
        only_from_pending: bool = False,
    ) -> dict[str, Any]:
        transitioned_items: list[tuple[str, Sms]] = []
        result = await update_sms_status(
            self._stores.sms,
            self._notify,
            input,
            only_from_pending=only_from_pending,
            webhooks=self._stores.webhooks,
            _transitioned_out=transitioned_items,
        )
        if self._config.on_event is not None and transitioned_items:
            ev, sms_row = transitioned_items[0]
            await self._invoke_on_event(ev, sms_row)
        return result

    async def get_messages(
        self,
        device_id: str,
        opts: ListSmsOptions | Mapping[str, Any] | None = None,
    ) -> Paginated[Sms]:
        return await get_messages(self._stores.sms, device_id, opts)

    async def get_received_sms(
        self,
        device_id: str,
        opts: ListSmsOptions | Mapping[str, Any] | None = None,
    ) -> Paginated[Sms]:
        return await get_received_sms(self._stores.sms, device_id, opts)

    async def get_sms(self, device_id: str, sms_id: str) -> Sms:
        return await get_sms(self._stores.sms, device_id, sms_id)

    async def get_sms_batch(
        self, device_id: str, batch_id: str
    ) -> SmsBatchWithMessages:
        return await get_sms_batch(self._stores.sms, device_id, batch_id)

    async def get_media(self, device_id: str, media_id: str) -> Media:
        return await get_media(self._stores.sms, device_id, media_id)

    # ── Stats ──────────────────────────────────────────────────────────
    async def get_stats(self) -> Stats:
        totals = await self._stores.devices.totals()
        return Stats(
            total_sent_sms_count=totals.total_sent,
            total_received_sms_count=totals.total_received,
            total_device_count=totals.total_devices,
        )

    # ── Webhooks ───────────────────────────────────────────────────────
    async def create_webhook(
        self, input: NewWebhookSubscription | Mapping[str, Any]
    ) -> WebhookSubscription:
        return await create_webhook(self._stores.webhooks, input)

    async def list_webhooks(self) -> list[WebhookSubscription]:
        return await list_webhooks(self._stores.webhooks)

    async def get_webhook(self, id: str) -> WebhookSubscription | None:
        return await get_webhook(self._stores.webhooks, id)

    async def update_webhook(
        self,
        id: str,
        input: WebhookSubscriptionUpdate | Mapping[str, Any],
    ) -> WebhookSubscription:
        return await update_webhook(self._stores.webhooks, id, input)

    async def list_notifications(
        self, opts: ListNotificationsOptions | Mapping[str, Any] | None = None
    ) -> Paginated[WebhookNotification]:
        return await list_notifications(self._stores.webhooks, opts)

    def start_webhook_delivery(self, interval_ms: int = 5000) -> Callable[[], None]:
        return start_webhook_delivery(self._stores.webhooks, interval_ms)


def create_sender(config: SenderConfig) -> Sender:
    return Sender(config)
