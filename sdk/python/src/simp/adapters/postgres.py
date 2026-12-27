from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable, Sequence
import copy
from datetime import datetime
import json
import math
from typing import Any, Final, TypeVar
import uuid

import psycopg
from psycopg import pq, sql
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb
from psycopg_pool import AsyncConnectionPool, PoolTimeout

from ..abstractions import (
    DeviceUpdate,
    ListNotificationsOptions,
    ListSmsOptions,
    NewDevice,
    NewMedia,
    NewSms,
    NewSmsBatch,
    NewWebhookNotification,
    NewWebhookSubscription,
    SmsBatchUpdate,
    SmsUpdate,
    StatsTotals,
    Stores,
    WebhookNotificationUpdate,
    WebhookSubscriptionUpdate,
    _UnsetType,
)
from ..domain import (
    PG_INT4_MAX,
    PG_INT8_MAX,
    Device,
    MmsAttachment,
    PageMeta,
    Paginated,
    Sms,
    SmsBatch,
    StoredMedia,
    WebhookNotification,
    WebhookSubscription,
    canonical_id,
    compact_json_dumps,
    ensure_utc,
    has_invalid_text,
    is_uuid,
    utc_now,
)
from ..errors import HttpError
from ..sms import has_active_sms_dispatch

T = TypeVar("T")

_SMS_STATUS_RANK: Final[dict[str, int]] = {
    "pending": 0,
    "sent": 1,
    "delivered": 2,
    "failed": 2,
}
_SMS_TERMINAL_STATUSES: Final[frozenset[str]] = frozenset({"delivered", "failed"})


def _compact_dumps(obj: Any) -> str:
    return compact_json_dumps(obj)


def _jsonb(obj: Any) -> Jsonb:
    return Jsonb(obj, dumps=_compact_dumps)


async def _insert_atomic_sms_webhooks_pg(
    cur: Any,
    *,
    event: str,
    sms_id: str,
    now: datetime,
) -> None:
    if has_invalid_text(event):
        return
    await cur.execute(
        """
        SELECT id FROM webhook_subscriptions
        WHERE is_active = TRUE AND %s = ANY(events)
        ORDER BY created_at ASC
        """,
        (event,),
    )
    sub_rows = await cur.fetchall()
    if not sub_rows:
        return
    wh_payload = _jsonb({"event": event, "smsId": sms_id})
    for sub_row in sub_rows:
        await cur.execute(
            """
            INSERT INTO webhook_notifications (
                webhook_subscription_id, event, payload, sms_id,
                next_delivery_attempt_at, delivery_attempt_count,
                created_at, updated_at
            )
            VALUES (%s, %s, %s, %s, %s, 0, %s, %s)
            """,
            (
                canonical_id(str(sub_row["id"])),
                event,
                wh_payload,
                sms_id,
                now,
                now,
                now,
            ),
        )


def _row_to_device(row: dict[str, Any]) -> Device:
    return Device(
        id=canonical_id(str(row["id"])),
        enabled=bool(row["enabled"]),
        fcm_token=row["fcm_token"],
        api_key_hash=row["api_key_hash"],
        brand=row["brand"],
        manufacturer=row["manufacturer"],
        model=row["model"],
        serial=row["serial"],
        build_id=row["build_id"],
        os=row["os"],
        os_version=row["os_version"],
        app_version_name=row["app_version_name"],
        app_version_code=row["app_version_code"],
        sim_card_count=row["sim_card_count"],
        sent_sms_count=int(row["sent_sms_count"]),
        received_sms_count=int(row["received_sms_count"]),
        created_at=ensure_utc(row["created_at"]),
        updated_at=ensure_utc(row["updated_at"]),
    )


def _row_to_batch(row: dict[str, Any]) -> SmsBatch:
    return SmsBatch(
        id=canonical_id(str(row["id"])),
        device_id=canonical_id(str(row["device_id"])),
        message=row["message"],
        recipient_count=row["recipient_count"],
        recipient_preview=row["recipient_preview"],
        status=str(row["status"]),
        error=row["error"],
        completed_at=(
            ensure_utc(row["completed_at"])
            if row["completed_at"] is not None
            else None
        ),
        success_count=int(row["success_count"]),
        failure_count=int(row["failure_count"]),
        created_at=ensure_utc(row["created_at"]),
        updated_at=ensure_utc(row["updated_at"]),
    )


def _row_to_sms(row: dict[str, Any]) -> Sms:
    raw_atts = row["attachments"]
    attachments = (
        [MmsAttachment.from_wire(a) for a in raw_atts]
        if isinstance(raw_atts, list)
        else None
    )
    return Sms(
        id=canonical_id(str(row["id"])),
        device_id=canonical_id(str(row["device_id"])),
        sms_batch_id=(
            canonical_id(str(row["sms_batch_id"]))
            if row["sms_batch_id"] is not None
            else None
        ),
        message=row["message"],
        subject=row["subject"],
        attachments=attachments,
        type=row["type"],
        sender=row["sender"],
        recipient=row["recipient"],
        status=str(row["status"]),
        received_at=(
            ensure_utc(row["received_at"])
            if row["received_at"] is not None
            else None
        ),
        requested_at=(
            ensure_utc(row["requested_at"])
            if row["requested_at"] is not None
            else None
        ),
        sent_at=ensure_utc(row["sent_at"]) if row["sent_at"] is not None else None,
        delivered_at=(
            ensure_utc(row["delivered_at"])
            if row["delivered_at"] is not None
            else None
        ),
        failed_at=(
            ensure_utc(row["failed_at"]) if row["failed_at"] is not None else None
        ),
        error_code=row["error_code"],
        error_message=row["error_message"],
        metadata=copy.deepcopy(row["metadata"])
        if row["metadata"] is not None
        else None,
        created_at=ensure_utc(row["created_at"]),
        updated_at=ensure_utc(row["updated_at"]),
    )


def _row_to_subscription(row: dict[str, Any]) -> WebhookSubscription:
    return WebhookSubscription(
        id=canonical_id(str(row["id"])),
        is_active=bool(row["is_active"]),
        events=[str(e) for e in (row["events"] or [])],
        delivery_url=str(row["delivery_url"]),
        signing_secret=str(row["signing_secret"]),
        successful_delivery_count=int(row["successful_delivery_count"]),
        delivery_failure_count=int(row["delivery_failure_count"]),
        delivery_attempt_count=int(row["delivery_attempt_count"]),
        last_delivery_attempt_at=(
            ensure_utc(row["last_delivery_attempt_at"])
            if row["last_delivery_attempt_at"] is not None
            else None
        ),
        last_delivery_success_at=(
            ensure_utc(row["last_delivery_success_at"])
            if row["last_delivery_success_at"] is not None
            else None
        ),
        last_delivery_failure_at=(
            ensure_utc(row["last_delivery_failure_at"])
            if row["last_delivery_failure_at"] is not None
            else None
        ),
        created_at=ensure_utc(row["created_at"]),
        updated_at=ensure_utc(row["updated_at"]),
    )


def _row_to_notification(row: dict[str, Any]) -> WebhookNotification:
    return WebhookNotification(
        id=canonical_id(str(row["id"])),
        webhook_subscription_id=canonical_id(str(row["webhook_subscription_id"])),
        event=str(row["event"]),
        payload=copy.deepcopy(row["payload"]),
        sms_id=(
            canonical_id(str(row["sms_id"])) if row["sms_id"] is not None else None
        ),
        delivered_at=(
            ensure_utc(row["delivered_at"])
            if row["delivered_at"] is not None
            else None
        ),
        last_delivery_attempt_at=(
            ensure_utc(row["last_delivery_attempt_at"])
            if row["last_delivery_attempt_at"] is not None
            else None
        ),
        next_delivery_attempt_at=(
            ensure_utc(row["next_delivery_attempt_at"])
            if row["next_delivery_attempt_at"] is not None
            else None
        ),
        delivery_attempt_count=int(row["delivery_attempt_count"]),
        delivery_attempt_aborted_at=(
            ensure_utc(row["delivery_attempt_aborted_at"])
            if row["delivery_attempt_aborted_at"] is not None
            else None
        ),
        created_at=ensure_utc(row["created_at"]),
        updated_at=ensure_utc(row["updated_at"]),
    )


class PostgresDeviceStore:
    def __init__(self, pool: AsyncConnectionPool[Any]) -> None:
        self._pool = pool

    async def create(self, input: NewDevice) -> Device:
        now = utc_now()
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    INSERT INTO devices (
                        enabled, fcm_token, api_key_hash, brand, manufacturer,
                        model, serial, build_id, os, os_version,
                        app_version_name, app_version_code, sim_card_count,
                        sent_sms_count, received_sms_count, updated_at
                    )
                    VALUES (
                        %s, %s, %s, %s, %s,
                        %s, %s, %s, %s, %s,
                        %s, %s, %s,
                        0, 0, %s
                    )
                    RETURNING *
                    """,
                    (
                        input.enabled,
                        input.fcm_token,
                        input.api_key_hash,
                        input.brand,
                        input.manufacturer,
                        input.model,
                        input.serial,
                        input.build_id,
                        input.os,
                        input.os_version,
                        input.app_version_name,
                        input.app_version_code,
                        input.sim_card_count,
                        now,
                    ),
                )
                row = await cur.fetchone()
                if row is None:
                    raise RuntimeError("INSERT INTO devices returned no row")
                return _row_to_device(row)

    async def get_by_id(self, id: str) -> Device | None:
        if not is_uuid(id):
            return None
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM devices WHERE id = %s LIMIT 1",
                    (canonical_id(id),),
                )
                row = await cur.fetchone()
                return _row_to_device(row) if row is not None else None

    async def get_by_api_key_hash(self, api_key_hash: str) -> Device | None:
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM devices WHERE api_key_hash = %s LIMIT 1",
                    (api_key_hash,),
                )
                row = await cur.fetchone()
                return _row_to_device(row) if row is not None else None

    async def update(self, id: str, patch: DeviceUpdate) -> Device | None:
        if not is_uuid(id):
            return None
        dev_id = canonical_id(id)
        sets: list[sql.Composable] = [sql.SQL("updated_at = %s")]
        params: list[Any] = [utc_now()]
        for col in (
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
            val = getattr(patch, col)
            if not isinstance(val, _UnsetType):
                sets.append(sql.SQL("{} = %s").format(sql.Identifier(col)))
                params.append(val)
        params.append(dev_id)

        query = sql.SQL("UPDATE devices SET {} WHERE id = %s RETURNING *").format(
            sql.SQL(", ").join(sets)
        )
        enabling = not isinstance(patch.enabled, _UnsetType) and patch.enabled is True
        async with self._pool.connection() as conn:
            if enabling:
                async with conn.transaction():
                    async with conn.cursor(row_factory=dict_row) as cur:
                        await cur.execute(
                            "SELECT api_key_hash FROM devices WHERE id = %s FOR UPDATE",
                            (dev_id,),
                        )
                        existing = await cur.fetchone()
                        if existing is None:
                            return None
                        if not existing["api_key_hash"]:
                            raise HttpError(
                                409,
                                "The device key was revoked; enroll the phone again",
                            )
                        await cur.execute(query, params)
                        row = await cur.fetchone()
                        return _row_to_device(row) if row is not None else None
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(query, params)
                row = await cur.fetchone()
                return _row_to_device(row) if row is not None else None

    async def list(self) -> list[Device]:
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute("SELECT * FROM devices ORDER BY created_at ASC")
                rows = await cur.fetchall()
                return [_row_to_device(r) for r in rows]

    async def increment_sent_count(self, id: str, by: int) -> None:
        if not is_uuid(id):
            return
        async with self._pool.connection() as conn:
            await conn.execute(
                "UPDATE devices SET sent_sms_count = sent_sms_count + %s, updated_at = %s WHERE id = %s",
                (by, utc_now(), canonical_id(id)),
            )

    async def increment_received_count(self, id: str, by: int) -> None:
        if not is_uuid(id):
            return
        async with self._pool.connection() as conn:
            await conn.execute(
                "UPDATE devices SET received_sms_count = received_sms_count + %s, updated_at = %s WHERE id = %s",
                (by, utc_now(), canonical_id(id)),
            )

    async def totals(self) -> StatsTotals:
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    SELECT
                        COALESCE(SUM(sent_sms_count), 0) AS total_sent,
                        COALESCE(SUM(received_sms_count), 0) AS total_received,
                        COUNT(*) AS total_devices
                    FROM devices
                    """
                )
                row = await cur.fetchone()
                return StatsTotals(
                    total_sent=int(row["total_sent"]) if row else 0,
                    total_received=int(row["total_received"]) if row else 0,
                    total_devices=int(row["total_devices"]) if row else 0,
                )


class PostgresSmsStore:
    def __init__(self, pool: AsyncConnectionPool[Any]) -> None:
        self._pool = pool
        self._guard_lock = asyncio.Lock()
        self._guard_conn: Any = None
        self._guard_conn_from_pool = False
        self._total_active_dispatches = 0
        self._device_ref_counts: dict[str, int] = {}
        self._locked_on_conn: set[str] = set()
        self._guard_keeper_task: asyncio.Task[None] | None = None
        self._closed = False

    def can_enqueue_webhooks_with(self, webhooks: Any) -> bool:
        return (
            isinstance(webhooks, PostgresWebhookStore)
            and webhooks._pool is self._pool
        )

    @staticmethod
    def _is_conn_healthy(conn: Any) -> bool:
        if conn is None:
            return False
        try:
            return (
                not conn.closed
                and not conn.broken
                and conn.pgconn.status == pq.ConnStatus.OK
            )
        except Exception:
            return False

    async def _return_guard_conn(self, *, close_first: bool) -> None:
        conn = self._guard_conn
        from_pool = self._guard_conn_from_pool
        self._guard_conn = None
        self._guard_conn_from_pool = False
        self._locked_on_conn.clear()
        if conn is None:
            return
        if not from_pool:
            try:
                await conn.close()
            except Exception:
                pass
            return
        if close_first:
            try:
                await conn.close()
            except Exception:
                pass
        try:
            await self._pool.putconn(conn)
        except Exception:
            try:
                await conn.close()
            except Exception:
                pass

    async def _checkout_guard_conn(
        self, *, op_timeout: float | None = None
    ) -> tuple[Any, bool]:
        conninfo = getattr(self._pool, "conninfo", None)
        pool_timeout = (
            min(0.2, op_timeout) if op_timeout is not None else 0.2
        )
        if isinstance(conninfo, str) and conninfo:
            try:
                conn = await self._pool.getconn(timeout=pool_timeout)
                return conn, True
            except PoolTimeout:
                connect_coro = psycopg.AsyncConnection.connect(
                    conninfo, autocommit=True
                )
                if op_timeout is not None:
                    async with asyncio.timeout(op_timeout):
                        conn = await connect_coro
                else:
                    conn = await connect_coro
                return conn, False
        if op_timeout is not None:
            return await self._pool.getconn(timeout=op_timeout), True
        return await self._pool.getconn(), True

    async def _sync_locks_on_conn(
        self, conn: Any, needed: Sequence[str]
    ) -> None:
        if not needed:
            await conn.execute("SELECT 1")
            if not conn.autocommit:
                await conn.commit()
            return
        for d in needed:
            await conn.execute(
                "SELECT pg_advisory_lock_shared(hashtext('simp_sms_dispatch'), hashtext(%s))",
                (d,),
            )
            if not conn.autocommit:
                await conn.commit()
            self._locked_on_conn.add(d)

    async def _ensure_guard_locks_on_conn(
        self,
        target_dev: str | None = None,
        *,
        op_timeout: float | None = None,
    ) -> None:
        if self._guard_conn is not None and not self._is_conn_healthy(
            self._guard_conn
        ):
            await self._return_guard_conn(close_first=True)

        for attempt in range(2):
            if self._guard_conn is None:
                (
                    self._guard_conn,
                    self._guard_conn_from_pool,
                ) = await self._checkout_guard_conn(op_timeout=op_timeout)
            conn = self._guard_conn
            try:
                needed = [
                    d
                    for d, cnt in self._device_ref_counts.items()
                    if cnt > 0 and d not in self._locked_on_conn
                ]
                if (
                    target_dev is not None
                    and target_dev not in self._locked_on_conn
                    and target_dev not in needed
                ):
                    needed.append(target_dev)
                if op_timeout is not None:
                    async with asyncio.timeout(op_timeout):
                        await self._sync_locks_on_conn(conn, needed)
                else:
                    await self._sync_locks_on_conn(conn, needed)
                return
            except asyncio.CancelledError:
                cleanup = asyncio.create_task(
                    self._return_guard_conn(close_first=True)
                )
                cleanup.add_done_callback(
                    lambda f: None if f.cancelled() else f.exception()
                )
                await asyncio.shield(cleanup)
                raise
            except Exception:
                await self._return_guard_conn(close_first=True)
                if attempt == 0:
                    continue
                raise

    def _ensure_guard_keeper_locked(self) -> None:
        if (
            self._closed
            or getattr(self._pool, "closed", False)
            or self._total_active_dispatches <= 0
            or getattr(self._pool, "max_size", 0) <= 1
        ):
            return
        if (
            self._guard_keeper_task is not None
            and not self._guard_keeper_task.done()
        ):
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        self._guard_keeper_task = loop.create_task(self._guard_keeper_loop())

    def _cancel_guard_keeper_locked(self) -> asyncio.Task[None] | None:
        task = self._guard_keeper_task
        self._guard_keeper_task = None
        if task is not None and not task.done():
            task.cancel()
        return task

    async def _guard_keeper_loop(self) -> None:
        current = asyncio.current_task()
        try:
            while not self._closed and not getattr(
                self._pool, "closed", False
            ):
                await asyncio.sleep(0.15)
                if (
                    self._closed
                    or getattr(self._pool, "closed", False)
                    or self._total_active_dispatches <= 0
                ):
                    break
                async with self._guard_lock:
                    if (
                        self._closed
                        or getattr(self._pool, "closed", False)
                        or self._total_active_dispatches <= 0
                    ):
                        break
                    try:
                        await self._ensure_guard_locks_on_conn(
                            None, op_timeout=0.75
                        )
                    except asyncio.CancelledError:
                        raise
                    except Exception:
                        pass
        except asyncio.CancelledError:
            return
        finally:
            if self._guard_keeper_task is current:
                self._guard_keeper_task = None

    async def aclose(self) -> None:
        self._closed = True
        async with self._guard_lock:
            keeper = self._cancel_guard_keeper_locked()
            self._device_ref_counts.clear()
            self._total_active_dispatches = 0
            if self._guard_conn is not None:
                await self._return_guard_conn(close_first=True)
        if keeper is not None and keeper is not asyncio.current_task():
            await asyncio.gather(keeper, return_exceptions=True)

    async def _release_dispatch_guard(self, dev_id: str) -> None:
        keeper_to_cancel: asyncio.Task[None] | None = None
        async with self._guard_lock:
            prev = self._device_ref_counts.get(dev_id, 0)
            if prev <= 0:
                return
            nxt = prev - 1
            if nxt == 0:
                self._device_ref_counts.pop(dev_id, None)
            else:
                self._device_ref_counts[dev_id] = nxt
            self._total_active_dispatches = max(
                0, self._total_active_dispatches - 1
            )

            if (
                nxt == 0
                and self._guard_conn is not None
                and dev_id in self._locked_on_conn
            ):
                if not self._is_conn_healthy(self._guard_conn):
                    await self._return_guard_conn(close_first=True)
                else:
                    try:
                        cur = await self._guard_conn.execute(
                            "SELECT pg_advisory_unlock_shared(hashtext('simp_sms_dispatch'), hashtext(%s))",
                            (dev_id,),
                        )
                        row = await cur.fetchone()
                        if not self._guard_conn.autocommit:
                            await self._guard_conn.commit()
                        self._locked_on_conn.discard(dev_id)
                        if row is None or not bool(row[0]):
                            await self._return_guard_conn(close_first=True)
                    except Exception:
                        await self._return_guard_conn(close_first=True)

            if self._total_active_dispatches == 0:
                keeper_to_cancel = self._cancel_guard_keeper_locked()
                if self._guard_conn is not None:
                    await self._return_guard_conn(
                        close_first=bool(self._locked_on_conn)
                    )
            elif (
                self._guard_conn is None
                and self._device_ref_counts
                and getattr(self._pool, "max_size", 0) > 1
            ):
                try:
                    await self._ensure_guard_locks_on_conn(
                        None, op_timeout=0.75
                    )
                except Exception:
                    pass

        if (
            keeper_to_cancel is not None
            and keeper_to_cancel is not asyncio.current_task()
        ):
            await asyncio.gather(keeper_to_cancel, return_exceptions=True)

    async def acquire_dispatch_guard(
        self, device_id: str
    ) -> Callable[[], Awaitable[None]]:
        async def _noop() -> None:
            return None

        if not is_uuid(device_id) or getattr(self._pool, "max_size", 0) <= 1:
            return _noop

        dev_id = canonical_id(device_id)
        async with self._guard_lock:
            await self._ensure_guard_locks_on_conn(dev_id)
            self._device_ref_counts[dev_id] = (
                self._device_ref_counts.get(dev_id, 0) + 1
            )
            self._total_active_dispatches += 1
            self._ensure_guard_keeper_locked()

        released = False

        async def _release() -> None:
            nonlocal released
            if released:
                return
            released = True
            rel_task = asyncio.create_task(
                self._release_dispatch_guard(dev_id)
            )
            rel_task.add_done_callback(
                lambda f: None if f.cancelled() else f.exception()
            )
            await asyncio.shield(rel_task)

        return _release

    async def has_active_dispatch(self, device_id: str) -> bool:
        if not is_uuid(device_id):
            return False
        dev_id = canonical_id(device_id)
        if getattr(self._pool, "max_size", 0) <= 1:
            return self._device_ref_counts.get(dev_id, 0) > 0
        async with self._pool.connection() as conn:
            cur = await conn.execute(
                """
                SELECT CASE
                    WHEN pg_try_advisory_lock(hashtext('simp_sms_dispatch'), hashtext(%s))
                    THEN NOT pg_advisory_unlock(hashtext('simp_sms_dispatch'), hashtext(%s))
                    ELSE TRUE
                END
                """,
                (dev_id, dev_id),
            )
            row = await cur.fetchone()
            if not conn.autocommit:
                await conn.commit()
            return bool(row[0]) if row is not None else False

    async def create_batch(self, input: NewSmsBatch) -> SmsBatch:
        now = utc_now()
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    INSERT INTO sms_batches (
                        device_id, message, recipient_count, recipient_preview,
                        status, success_count, failure_count, updated_at
                    )
                    VALUES (%s, %s, %s, %s, %s, 0, 0, %s)
                    RETURNING *
                    """,
                    (
                        canonical_id(input.device_id),
                        input.message,
                        input.recipient_count,
                        input.recipient_preview,
                        input.status or "pending",
                        now,
                    ),
                )
                row = await cur.fetchone()
                if row is None:
                    raise RuntimeError("INSERT INTO sms_batches returned no row")
                return _row_to_batch(row)

    async def create_batch_with_messages(
        self, batch: NewSmsBatch, messages: Sequence[NewSms]
    ) -> tuple[SmsBatch, list[Sms]]:
        now = utc_now()
        target_dev = canonical_id(batch.device_id)
        row_placeholder = sql.SQL(
            "(%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)"
        )
        async with self._pool.connection() as conn:
            async with conn.transaction():
                async with conn.cursor(row_factory=dict_row) as cur:
                    await cur.execute(
                        """
                        INSERT INTO sms_batches (
                            device_id, message, recipient_count, recipient_preview,
                            status, success_count, failure_count, updated_at
                        )
                        VALUES (%s, %s, %s, %s, %s, 0, 0, %s)
                        RETURNING *
                        """,
                        (
                            target_dev,
                            batch.message,
                            batch.recipient_count,
                            batch.recipient_preview,
                            batch.status or "pending",
                            now,
                        ),
                    )
                    raw_batch = await cur.fetchone()
                    if raw_batch is None:
                        raise RuntimeError(
                            "INSERT INTO sms_batches returned no row"
                        )
                    created_batch = _row_to_batch(raw_batch)
                    created_messages: list[Sms] = []
                    if messages:
                        chunk_size = 250
                        for start in range(0, len(messages), chunk_size):
                            chunk = messages[start : start + chunk_size]
                            values_sql = sql.SQL(", ").join(
                                [row_placeholder] * len(chunk)
                            )
                            insert_query = sql.SQL(
                                """
                                INSERT INTO sms (
                                    id, device_id, sms_batch_id, message, subject, attachments,
                                    type, recipient, sender, status, metadata,
                                    received_at, requested_at, updated_at
                                )
                                VALUES {}
                                RETURNING *
                                """
                            ).format(values_sql)
                            params: list[Any] = []
                            for item in chunk:
                                if item.id is not None and not is_uuid(item.id):
                                    raise HttpError(400, "Invalid smsId")
                                item_id = (
                                    canonical_id(item.id)
                                    if item.id is not None
                                    else str(uuid.uuid4())
                                )
                                default_status = (
                                    "received"
                                    if item.type == "RECEIVED"
                                    else "pending"
                                )
                                wire_atts = (
                                    _jsonb(
                                        [a.to_wire() for a in item.attachments]
                                    )
                                    if item.attachments is not None
                                    else None
                                )
                                wire_meta = (
                                    _jsonb(item.metadata)
                                    if item.metadata is not None
                                    else None
                                )
                                params.extend(
                                    (
                                        item_id,
                                        canonical_id(item.device_id),
                                        canonical_id(item.sms_batch_id)
                                        if item.sms_batch_id
                                        else created_batch.id,
                                        item.message,
                                        item.subject,
                                        wire_atts,
                                        item.type,
                                        item.recipient,
                                        item.sender,
                                        item.status or default_status,
                                        wire_meta,
                                        item.received_at,
                                        item.requested_at,
                                        now,
                                    )
                                )
                            await cur.execute(insert_query, params)
                            rows = await cur.fetchall()
                            if len(rows) != len(chunk):
                                raise RuntimeError(
                                    "Bulk INSERT INTO sms returned mismatched row count"
                                )
                            created_messages.extend(
                                _row_to_sms(r) for r in rows
                            )
                    return created_batch, created_messages

    async def get_batch_by_id(self, id: str) -> SmsBatch | None:
        if not is_uuid(id):
            return None
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM sms_batches WHERE id = %s LIMIT 1",
                    (canonical_id(id),),
                )
                row = await cur.fetchone()
                return _row_to_batch(row) if row is not None else None

    async def update_batch(
        self, id: str, patch: SmsBatchUpdate
    ) -> SmsBatch | None:
        if not is_uuid(id):
            return None
        sets: list[sql.Composable] = [sql.SQL("updated_at = %s")]
        params: list[Any] = [utc_now()]
        for col in (
            "status",
            "error",
            "completed_at",
            "success_count",
            "failure_count",
        ):
            val = getattr(patch, col)
            if not isinstance(val, _UnsetType):
                sets.append(sql.SQL("{} = %s").format(sql.Identifier(col)))
                params.append(val)
        params.append(canonical_id(id))

        query = sql.SQL(
            "UPDATE sms_batches SET {} WHERE id = %s RETURNING *"
        ).format(sql.SQL(", ").join(sets))
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(query, params)
                row = await cur.fetchone()
                return _row_to_batch(row) if row is not None else None

    async def create(self, input: NewSms) -> Sms:
        if input.id is not None and not is_uuid(input.id):
            raise HttpError(400, "Invalid smsId")
        target_id = (
            canonical_id(input.id)
            if input.id is not None
            else str(uuid.uuid4())
        )
        now = utc_now()
        default_status = "received" if input.type == "RECEIVED" else "pending"
        wire_atts = (
            _jsonb([a.to_wire() for a in input.attachments])
            if input.attachments is not None
            else None
        )
        wire_meta = _jsonb(input.metadata) if input.metadata is not None else None
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    INSERT INTO sms (
                        id, device_id, sms_batch_id, message, subject, attachments,
                        type, recipient, sender, status, metadata,
                        received_at, requested_at, updated_at
                    )
                    VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                    ON CONFLICT (id) DO NOTHING
                    RETURNING *
                    """,
                    (
                        target_id,
                        canonical_id(input.device_id),
                        canonical_id(input.sms_batch_id)
                        if input.sms_batch_id
                        else None,
                        input.message,
                        input.subject,
                        wire_atts,
                        input.type,
                        input.recipient,
                        input.sender,
                        input.status or default_status,
                        wire_meta,
                        input.received_at,
                        input.requested_at,
                        now,
                    ),
                )
                row = await cur.fetchone()
                if row is None:
                    raise HttpError(409, "smsId already exists")
                return _row_to_sms(row)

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
        devices: Any = None,
    ) -> tuple[Sms, bool, bool]:
        _ = devices
        if not is_uuid(id):
            raise HttpError(400, "Invalid smsId")
        if not is_uuid(device_id):
            raise HttpError(400, "Invalid device id")
        target_id = canonical_id(id)
        target_dev = canonical_id(device_id)
        target_received_at = ensure_utc(received_at)
        target_att_sig_json = json.dumps(
            [[a.content_type, a.name, a.size] for a in (attachments or ())],
            separators=(",", ":"),
        )
        wire_atts = (
            _jsonb([a.to_wire() for a in attachments])
            if attachments is not None
            else None
        )

        async with self._pool.connection() as conn:
            async with conn.transaction():
                async with conn.cursor(row_factory=dict_row) as cur:
                    await cur.execute(
                        "SELECT id FROM devices WHERE id = %s FOR UPDATE",
                        (target_dev,),
                    )
                    dev_row = await cur.fetchone()
                    if dev_row is None:
                        raise HttpError(404, "Device not found")

                    await cur.execute(
                        "SELECT * FROM sms WHERE id = %s LIMIT 1",
                        (target_id,),
                    )
                    existing_by_id = await cur.fetchone()
                    if existing_by_id is not None:
                        if (
                            canonical_id(str(existing_by_id["device_id"]))
                            != target_dev
                            or str(existing_by_id["type"] or "").upper()
                            != "RECEIVED"
                        ):
                            raise HttpError(409, "smsId already exists")
                        return (
                            _row_to_sms(existing_by_id),
                            False,
                            bool(atomic_webhook_event),
                        )

                    if not explicit_sms_id and deduplicate_by_timestamp:
                        await cur.execute(
                            """
                            SELECT * FROM sms
                            WHERE device_id = %s
                              AND type = 'RECEIVED'
                              AND received_at = %s
                              AND sender = %s
                              AND COALESCE(message, '') = %s
                              AND subject IS NOT DISTINCT FROM %s
                              AND COALESCE(
                                (
                                  SELECT jsonb_agg(
                                    jsonb_build_array(
                                      elem->'contentType',
                                      COALESCE(elem->'name', 'null'::jsonb),
                                      elem->'size'
                                    )
                                    ORDER BY ord
                                  )
                                  FROM jsonb_array_elements(
                                    CASE
                                      WHEN jsonb_typeof(attachments) = 'array' THEN attachments
                                      ELSE '[]'::jsonb
                                    END
                                  ) WITH ORDINALITY AS att_elem(elem, ord)
                                ),
                                '[]'::jsonb
                              ) = %s::jsonb
                            ORDER BY created_at ASC, id ASC
                            LIMIT 1
                            """,
                            (
                                target_dev,
                                target_received_at,
                                sender,
                                message or "",
                                subject,
                                target_att_sig_json,
                            ),
                        )
                        matched_row = await cur.fetchone()
                        if matched_row is not None:
                            return (
                                _row_to_sms(matched_row),
                                False,
                                bool(atomic_webhook_event),
                            )

                    now = utc_now()
                    await cur.execute(
                        """
                        INSERT INTO sms (
                            id, device_id, message, subject, attachments,
                            type, status, sender, received_at,
                            created_at, updated_at
                        )
                        VALUES (%s, %s, %s, %s, %s, 'RECEIVED', 'received', %s, %s, %s, %s)
                        ON CONFLICT (id) DO NOTHING
                        RETURNING *
                        """,
                        (
                            target_id,
                            target_dev,
                            message,
                            subject,
                            wire_atts,
                            sender,
                            target_received_at,
                            now,
                            now,
                        ),
                    )
                    inserted = await cur.fetchone()
                    if inserted is None:
                        await cur.execute(
                            "SELECT * FROM sms WHERE id = %s LIMIT 1",
                            (target_id,),
                        )
                        raced = await cur.fetchone()
                        if raced is None or (
                            canonical_id(str(raced["device_id"])) != target_dev
                            or str(raced["type"] or "").upper() != "RECEIVED"
                        ):
                            raise HttpError(409, "smsId already exists")
                        return (
                            _row_to_sms(raced),
                            False,
                            bool(atomic_webhook_event),
                        )

                    await cur.execute(
                        """
                        UPDATE devices
                        SET received_sms_count = received_sms_count + 1,
                            updated_at = %s
                        WHERE id = %s
                        """,
                        (now, target_dev),
                    )

                    if atomic_webhook_event:
                        await _insert_atomic_sms_webhooks_pg(
                            cur,
                            event=atomic_webhook_event,
                            sms_id=target_id,
                            now=now,
                        )

                    return (
                        _row_to_sms(inserted),
                        True,
                        bool(atomic_webhook_event),
                    )

    async def get_by_id(self, id: str) -> Sms | None:
        if not is_uuid(id):
            return None
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM sms WHERE id = %s LIMIT 1",
                    (canonical_id(id),),
                )
                row = await cur.fetchone()
                return _row_to_sms(row) if row is not None else None

    async def update(self, id: str, patch: SmsUpdate) -> Sms | None:
        if not is_uuid(id):
            return None
        sets: list[sql.Composable] = [sql.SQL("updated_at = %s")]
        params: list[Any] = [utc_now()]
        for col in (
            "status",
            "sent_at",
            "delivered_at",
            "failed_at",
            "error_code",
            "error_message",
        ):
            val = getattr(patch, col)
            if not isinstance(val, _UnsetType):
                sets.append(sql.SQL("{} = %s").format(sql.Identifier(col)))
                params.append(val)
        params.append(canonical_id(id))

        query = sql.SQL("UPDATE sms SET {} WHERE id = %s RETURNING *").format(
            sql.SQL(", ").join(sets)
        )
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(query, params)
                row = await cur.fetchone()
                return _row_to_sms(row) if row is not None else None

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
        target_dev = canonical_id(device_id)
        target_sms = canonical_id(sms_id)
        target_batch = canonical_id(batch_id) if batch_id is not None else None
        enqueued_in_tx = False
        result_sms: Sms | None = None

        async with self._pool.connection() as conn:
            async with conn.transaction():
                async with conn.cursor(row_factory=dict_row) as cur:
                    # Unlocked pre-read to validate existence/ownership and establish
                    # strict parent(sms_batches) -> child(sms) lock order without deadlocks.
                    await cur.execute(
                        "SELECT id, device_id, sms_batch_id, type, status FROM sms WHERE id = %s LIMIT 1",
                        (target_sms,),
                    )
                    pre = await cur.fetchone()
                    if pre is None:
                        raise HttpError(404, "SMS not found")
                    if canonical_id(str(pre["device_id"])) != target_dev:
                        raise HttpError(403, "SMS does not belong to this device")

                    actual_batch_id = (
                        canonical_id(str(pre["sms_batch_id"]))
                        if pre["sms_batch_id"] is not None
                        else None
                    )
                    rollup_batch_id: str | None = None
                    if target_batch is not None:
                        await cur.execute(
                            "SELECT id, device_id FROM sms_batches WHERE id = %s LIMIT 1",
                            (target_batch,),
                        )
                        b_pre = await cur.fetchone()
                        if (
                            b_pre is not None
                            and canonical_id(str(b_pre["device_id"])) != target_dev
                        ):
                            raise HttpError(
                                403, "SMS batch does not belong to this device"
                            )
                        if str(pre["type"] or "").upper() == "RECEIVED" or (
                            str(pre["status"] or "").lower() == "received"
                        ):
                            raise HttpError(
                                400, "Cannot update status of a received SMS"
                            )
                        if (
                            actual_batch_id is None
                            or actual_batch_id != target_batch
                        ):
                            raise HttpError(
                                400, "smsBatchId does not match SMS batch"
                            )
                        rollup_batch_id = target_batch
                    else:
                        if str(pre["type"] or "").upper() == "RECEIVED" or (
                            str(pre["status"] or "").lower() == "received"
                        ):
                            raise HttpError(
                                400, "Cannot update status of a received SMS"
                            )
                        rollup_batch_id = actual_batch_id

                    # Lock parent sms_batches row FIRST (if any), then child sms row SECOND.
                    locked_batch: dict[str, Any] | None = None
                    if rollup_batch_id is not None:
                        await cur.execute(
                            "SELECT * FROM sms_batches WHERE id = %s FOR UPDATE",
                            (rollup_batch_id,),
                        )
                        locked_batch = await cur.fetchone()

                    await cur.execute(
                        "SELECT * FROM sms WHERE id = %s FOR UPDATE",
                        (target_sms,),
                    )
                    existing = await cur.fetchone()
                    if existing is None:
                        raise HttpError(404, "SMS not found")
                    if canonical_id(str(existing["device_id"])) != target_dev:
                        raise HttpError(403, "SMS does not belong to this device")

                    now = utc_now()
                    current = str(existing["status"] or "").strip().lower()
                    norm_rank = _SMS_STATUS_RANK[normalized]
                    curr_rank = _SMS_STATUS_RANK.get(current, 0)

                    if (
                        only_from_pending or error_code == "COMMAND_EXPIRED"
                    ) and current != "pending":
                        return _row_to_sms(existing), False

                    if norm_rank <= curr_rank or current in _SMS_TERMINAL_STATUSES:
                        if (
                            normalized == "sent"
                            and sent_at is not None
                            and existing["sent_at"] is None
                        ):
                            await cur.execute(
                                "UPDATE sms SET sent_at = %s, updated_at = %s WHERE id = %s RETURNING *",
                                (ensure_utc(sent_at), now, target_sms),
                            )
                            backfilled = await cur.fetchone()
                            if backfilled is None:
                                raise HttpError(404, "SMS not found")
                            return _row_to_sms(backfilled), False
                        return _row_to_sms(existing), False

                    sets: list[sql.Composable] = [
                        sql.SQL("status = %s"),
                        sql.SQL("updated_at = %s"),
                    ]
                    params: list[Any] = [normalized, now]

                    if normalized == "sent":
                        if sent_at is not None and existing["sent_at"] is None:
                            sets.append(sql.SQL("sent_at = %s"))
                            params.append(ensure_utc(sent_at))
                    elif normalized == "delivered":
                        if sent_at is not None and existing["sent_at"] is None:
                            sets.append(sql.SQL("sent_at = %s"))
                            params.append(ensure_utc(sent_at))
                        if (
                            delivered_at is not None
                            and existing["delivered_at"] is None
                        ):
                            sets.append(sql.SQL("delivered_at = %s"))
                            params.append(ensure_utc(delivered_at))
                    elif normalized == "failed":
                        if failed_at is not None:
                            if existing["failed_at"] is None:
                                sets.append(sql.SQL("failed_at = %s"))
                                params.append(ensure_utc(failed_at))
                            sets.append(sql.SQL("error_code = %s"))
                            params.append(error_code)
                            sets.append(sql.SQL("error_message = %s"))
                            params.append(error_message or "Unknown error")
                        else:
                            if error_code is not None:
                                sets.append(sql.SQL("error_code = %s"))
                                params.append(error_code)
                            if error_message is not None:
                                sets.append(sql.SQL("error_message = %s"))
                                params.append(error_message)

                    where_clauses: list[sql.Composable] = [sql.SQL("id = %s")]
                    params.append(target_sms)
                    if only_from_pending or error_code == "COMMAND_EXPIRED":
                        where_clauses.append(sql.SQL("status = 'pending'"))
                    if (
                        only_from_pending
                        and error_code == "DISPATCH_INTERRUPTED"
                    ):
                        where_clauses.append(
                            sql.SQL(
                                "pg_try_advisory_xact_lock(hashtext('simp_sms_dispatch'), hashtext(device_id::text))"
                            )
                        )
                    upd_query = sql.SQL(
                        "UPDATE sms SET {} WHERE {} RETURNING *"
                    ).format(
                        sql.SQL(", ").join(sets),
                        sql.SQL(" AND ").join(where_clauses),
                    )
                    await cur.execute(upd_query, params)
                    updated_row = await cur.fetchone()
                    if updated_row is None:
                        if only_from_pending or error_code == "COMMAND_EXPIRED":
                            return _row_to_sms(existing), False
                        raise HttpError(404, "SMS not found")

                    if rollup_batch_id is not None and locked_batch is not None:
                        await cur.execute(
                            "SELECT status, attachments FROM sms WHERE sms_batch_id = %s",
                            (rollup_batch_id,),
                        )
                        siblings = await cur.fetchall()
                        if siblings:
                            success_count = 0
                            failure_count = 0
                            for sib in siblings:
                                st = str(sib["status"] or "").strip().lower()
                                raw_atts = sib["attachments"]
                                is_mms = isinstance(raw_atts, list) and len(raw_atts) > 0
                                if st == "failed":
                                    failure_count += 1
                                elif st == "delivered" or (is_mms and st == "sent"):
                                    success_count += 1

                            if success_count + failure_count == len(siblings):
                                all_failed = failure_count == len(siblings)
                                batch_status = (
                                    "failed" if all_failed else "completed"
                                )
                                await cur.execute(
                                    """
                                    UPDATE sms_batches
                                    SET status = %s,
                                        success_count = %s,
                                        failure_count = %s,
                                        completed_at = COALESCE(completed_at, %s),
                                        updated_at = %s
                                    WHERE id = %s
                                    """,
                                    (
                                        batch_status,
                                        success_count,
                                        failure_count,
                                        now,
                                        now,
                                        rollup_batch_id,
                                    ),
                                )
                            else:
                                await cur.execute(
                                    """
                                    UPDATE sms_batches
                                    SET success_count = %s,
                                        failure_count = %s,
                                        updated_at = %s
                                    WHERE id = %s
                                    """,
                                    (
                                        success_count,
                                        failure_count,
                                        now,
                                        rollup_batch_id,
                                    ),
                                )

                    if atomic_webhook_event:
                        await _insert_atomic_sms_webhooks_pg(
                            cur,
                            event=atomic_webhook_event,
                            sms_id=target_sms,
                            now=now,
                        )
                        enqueued_in_tx = True

                    result_sms = _row_to_sms(updated_row)

        if enqueued_in_tx and webhooks_enqueued_out is not None:
            webhooks_enqueued_out.append(True)
        assert result_sms is not None
        return result_sms, True

    async def list_by_device(
        self, device_id: str, opts: ListSmsOptions | None = None
    ) -> Paginated[Sms]:
        options = opts or ListSmsOptions()
        page = max(1, options.page if options.page is not None else 1)
        limit = min(200, max(1, options.limit if options.limit is not None else 50))
        offset = (page - 1) * limit
        if not is_uuid(device_id):
            return Paginated(
                meta=PageMeta(page=page, limit=limit, total=0, total_pages=0),
                data=[],
            )

        clauses: list[sql.Composable] = [sql.SQL("device_id = %s")]
        params: list[Any] = [canonical_id(device_id)]
        if options.type == "sent":
            clauses.append(sql.SQL("type = 'SENT'"))
        elif options.type == "received":
            clauses.append(sql.SQL("type = 'RECEIVED'"))
        where_sql = sql.SQL(" AND ").join(clauses)

        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    sql.SQL("SELECT COUNT(*) AS c FROM sms WHERE {}").format(
                        where_sql
                    ),
                    params,
                )
                count_row = await cur.fetchone()
                total = int(count_row["c"]) if count_row else 0
                total_pages = math.ceil(total / limit) if total > 0 else 0
                if total == 0 or offset >= total or offset > PG_INT8_MAX:
                    return Paginated(
                        meta=PageMeta(
                            page=page,
                            limit=limit,
                            total=total,
                            total_pages=total_pages,
                        ),
                        data=[],
                    )

                await cur.execute(
                    sql.SQL(
                        "SELECT * FROM sms WHERE {} ORDER BY created_at DESC, id DESC LIMIT %s OFFSET %s"
                    ).format(where_sql),
                    [*params, limit, offset],
                )
                rows = await cur.fetchall()
                return Paginated(
                    meta=PageMeta(
                        page=page,
                        limit=limit,
                        total=total,
                        total_pages=total_pages,
                    ),
                    data=[_row_to_sms(r) for r in rows],
                )

    async def list_for_batch(self, batch_id: str) -> list[Sms]:
        if not is_uuid(batch_id):
            return []
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM sms WHERE sms_batch_id = %s ORDER BY created_at DESC, id DESC",
                    (canonical_id(batch_id),),
                )
                rows = await cur.fetchall()
                return [_row_to_sms(r) for r in rows]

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
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                if (
                    after_created_at is not None
                    and after_id is not None
                    and is_uuid(after_id)
                ):
                    cursor_ts = ensure_utc(after_created_at)
                    await cur.execute(
                        """
                        SELECT * FROM sms
                        WHERE device_id = %s
                          AND type = 'SENT'
                          AND status = 'pending'
                          AND COALESCE(requested_at, created_at) <= %s
                          AND (created_at > %s OR (created_at = %s AND id > %s::uuid))
                        ORDER BY created_at ASC, id ASC
                        LIMIT %s
                        """,
                        (
                            target_dev,
                            cutoff,
                            cursor_ts,
                            cursor_ts,
                            canonical_id(after_id),
                            bounded_limit,
                        ),
                    )
                else:
                    await cur.execute(
                        """
                        SELECT * FROM sms
                        WHERE device_id = %s
                          AND type = 'SENT'
                          AND status = 'pending'
                          AND COALESCE(requested_at, created_at) <= %s
                        ORDER BY created_at ASC, id ASC
                        LIMIT %s
                        """,
                        (target_dev, cutoff, bounded_limit),
                    )
                rows = await cur.fetchall()
                return [_row_to_sms(r) for r in rows]

    async def save_media(self, input: NewMedia) -> MmsAttachment:
        raw = bytes(input.data)
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    INSERT INTO sms_media (device_id, content_type, name, size, data)
                    VALUES (%s, %s, %s, %s, %s)
                    RETURNING id, content_type, name, size
                    """,
                    (
                        canonical_id(input.device_id),
                        input.content_type,
                        input.name,
                        len(raw),
                        raw,
                    ),
                )
                row = await cur.fetchone()
                if row is None:
                    raise RuntimeError("INSERT INTO sms_media returned no row")
                return MmsAttachment(
                    id=canonical_id(str(row["id"])),
                    content_type=str(row["content_type"]),
                    name=row["name"],
                    size=int(row["size"]),
                )

    async def get_media(self, id: str) -> StoredMedia | None:
        if not is_uuid(id):
            return None
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM sms_media WHERE id = %s LIMIT 1",
                    (canonical_id(id),),
                )
                row = await cur.fetchone()
                if row is None:
                    return None
                return StoredMedia(
                    id=canonical_id(str(row["id"])),
                    device_id=canonical_id(str(row["device_id"])),
                    content_type=str(row["content_type"]),
                    name=row["name"],
                    size=int(row["size"]),
                    data=bytes(row["data"]),
                    created_at=ensure_utc(row["created_at"]),
                )


class PostgresWebhookStore:
    def __init__(self, pool: AsyncConnectionPool[Any]) -> None:
        self._pool = pool

    async def create_subscription(
        self, input: NewWebhookSubscription
    ) -> WebhookSubscription:
        now = utc_now()
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    INSERT INTO webhook_subscriptions (
                        is_active, events, delivery_url, signing_secret,
                        successful_delivery_count, delivery_failure_count,
                        delivery_attempt_count, updated_at
                    )
                    VALUES (%s, %s, %s, %s, 0, 0, 0, %s)
                    RETURNING *
                    """,
                    (
                        input.is_active,
                        list(input.events),
                        input.delivery_url,
                        input.signing_secret,
                        now,
                    ),
                )
                row = await cur.fetchone()
                if row is None:
                    raise RuntimeError(
                        "INSERT INTO webhook_subscriptions returned no row"
                    )
                return _row_to_subscription(row)

    async def get_subscription(self, id: str) -> WebhookSubscription | None:
        if not is_uuid(id):
            return None
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM webhook_subscriptions WHERE id = %s LIMIT 1",
                    (canonical_id(id),),
                )
                row = await cur.fetchone()
                return _row_to_subscription(row) if row is not None else None

    async def list_subscriptions(self) -> list[WebhookSubscription]:
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    "SELECT * FROM webhook_subscriptions ORDER BY created_at ASC"
                )
                rows = await cur.fetchall()
                return [_row_to_subscription(r) for r in rows]

    async def update_subscription(
        self, id: str, patch: WebhookSubscriptionUpdate
    ) -> WebhookSubscription | None:
        if not is_uuid(id):
            return None
        sets: list[sql.Composable] = [sql.SQL("updated_at = %s")]
        params: list[Any] = [utc_now()]
        for col in ("is_active", "events", "delivery_url", "signing_secret"):
            val = getattr(patch, col)
            if not isinstance(val, _UnsetType):
                sets.append(sql.SQL("{} = %s").format(sql.Identifier(col)))
                params.append(list(val) if col == "events" else val)
        params.append(canonical_id(id))

        query = sql.SQL(
            "UPDATE webhook_subscriptions SET {} WHERE id = %s RETURNING *"
        ).format(sql.SQL(", ").join(sets))
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(query, params)
                row = await cur.fetchone()
                return _row_to_subscription(row) if row is not None else None

    async def list_active_subscriptions_for_event(
        self, event: str
    ) -> list[WebhookSubscription]:
        if has_invalid_text(event):
            return []
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    SELECT * FROM webhook_subscriptions
                    WHERE is_active = TRUE AND %s = ANY(events)
                    ORDER BY created_at ASC
                    """,
                    (event,),
                )
                rows = await cur.fetchall()
                return [_row_to_subscription(r) for r in rows]

    async def increment_subscription_delivery_stats(
        self, id: str, ok: bool
    ) -> None:
        if not is_uuid(id):
            return
        now = utc_now()
        async with self._pool.connection() as conn:
            if ok:
                await conn.execute(
                    """
                    UPDATE webhook_subscriptions
                    SET delivery_attempt_count = delivery_attempt_count + 1,
                        successful_delivery_count = successful_delivery_count + 1,
                        last_delivery_attempt_at = %s,
                        last_delivery_success_at = %s,
                        updated_at = %s
                    WHERE id = %s
                    """,
                    (now, now, now, canonical_id(id)),
                )
            else:
                await conn.execute(
                    """
                    UPDATE webhook_subscriptions
                    SET delivery_attempt_count = delivery_attempt_count + 1,
                        delivery_failure_count = delivery_failure_count + 1,
                        last_delivery_attempt_at = %s,
                        last_delivery_failure_at = %s,
                        updated_at = %s
                    WHERE id = %s
                    """,
                    (now, now, now, canonical_id(id)),
                )

    async def create_notification(
        self, input: NewWebhookNotification
    ) -> WebhookNotification:
        now = utc_now()
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    INSERT INTO webhook_notifications (
                        webhook_subscription_id, event, payload, sms_id,
                        next_delivery_attempt_at, delivery_attempt_count, updated_at
                    )
                    VALUES (%s, %s, %s, %s, %s, 0, %s)
                    RETURNING *
                    """,
                    (
                        canonical_id(input.webhook_subscription_id),
                        input.event,
                        _jsonb(input.payload),
                        canonical_id(input.sms_id) if input.sms_id else None,
                        input.next_delivery_attempt_at,
                        now,
                    ),
                )
                row = await cur.fetchone()
                if row is None:
                    raise RuntimeError(
                        "INSERT INTO webhook_notifications returned no row"
                    )
                return _row_to_notification(row)

    async def list_notifications(
        self, opts: ListNotificationsOptions | None = None
    ) -> Paginated[WebhookNotification]:
        options = opts or ListNotificationsOptions()
        page = max(1, options.page if options.page is not None else 1)
        limit = min(200, max(1, options.limit if options.limit is not None else 50))
        offset = (page - 1) * limit

        clauses: list[sql.Composable] = []
        params: list[Any] = []
        if options.webhook_subscription_id is not None:
            if not is_uuid(options.webhook_subscription_id):
                return Paginated(
                    meta=PageMeta(page=page, limit=limit, total=0, total_pages=0),
                    data=[],
                )
            clauses.append(sql.SQL("webhook_subscription_id = %s"))
            params.append(canonical_id(options.webhook_subscription_id))
        if options.event is not None:
            if has_invalid_text(options.event):
                return Paginated(
                    meta=PageMeta(page=page, limit=limit, total=0, total_pages=0),
                    data=[],
                )
            clauses.append(sql.SQL("event = %s"))
            params.append(options.event)
        where_sql = (
            sql.SQL("WHERE ") + sql.SQL(" AND ").join(clauses)
            if clauses
            else sql.SQL("")
        )

        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    sql.SQL(
                        "SELECT COUNT(*) AS c FROM webhook_notifications {}"
                    ).format(where_sql),
                    params,
                )
                count_row = await cur.fetchone()
                total = int(count_row["c"]) if count_row else 0
                total_pages = math.ceil(total / limit) if total > 0 else 0
                if total == 0 or offset >= total or offset > PG_INT8_MAX:
                    return Paginated(
                        meta=PageMeta(
                            page=page,
                            limit=limit,
                            total=total,
                            total_pages=total_pages,
                        ),
                        data=[],
                    )

                await cur.execute(
                    sql.SQL(
                        """
                        SELECT * FROM webhook_notifications
                        {}
                        ORDER BY created_at DESC, id DESC
                        LIMIT %s OFFSET %s
                        """
                    ).format(where_sql),
                    [*params, limit, offset],
                )
                rows = await cur.fetchall()
                return Paginated(
                    meta=PageMeta(
                        page=page,
                        limit=limit,
                        total=total,
                        total_pages=total_pages,
                    ),
                    data=[_row_to_notification(r) for r in rows],
                )

    async def list_due_notifications(
        self, limit: int
    ) -> list[WebhookNotification]:
        clamped_limit = max(0, min(limit, PG_INT4_MAX))
        if clamped_limit == 0:
            return []
        async with self._pool.connection() as conn:
            async with conn.cursor(row_factory=dict_row) as cur:
                await cur.execute(
                    """
                    SELECT n.* FROM webhook_notifications n
                    WHERE n.next_delivery_attempt_at IS NOT NULL
                      AND n.next_delivery_attempt_at <= %s
                      AND n.delivered_at IS NULL
                      AND n.delivery_attempt_aborted_at IS NULL
                      AND n.webhook_subscription_id IN (
                          SELECT id FROM webhook_subscriptions
                      )
                    ORDER BY n.next_delivery_attempt_at ASC
                    LIMIT %s
                    """,
                    (utc_now(), clamped_limit),
                )
                rows = await cur.fetchall()
                return [_row_to_notification(r) for r in rows]

    async def claim_due_notifications(
        self,
        now: datetime,
        limit: int,
        lease_until: datetime,
        *,
        max_per_subscription: int | None = None,
        exclude_subscription_ids: Sequence[str] | None = None,
    ) -> list[WebhookNotification]:
        clamped_limit = max(0, min(limit, PG_INT4_MAX))
        if clamped_limit == 0:
            return []
        excluded = [
            canonical_id(s)
            for s in (exclude_subscription_ids or ())
            if is_uuid(s)
        ]
        per_sub = max(
            1,
            min(
                max_per_subscription
                if max_per_subscription is not None
                else clamped_limit,
                PG_INT4_MAX,
            ),
        )
        now_utc = ensure_utc(now)
        lease_utc = ensure_utc(lease_until)
        async with self._pool.connection() as conn:
            async with conn.transaction():
                async with conn.cursor(row_factory=dict_row) as cur:
                    await cur.execute(
                        """
                        WITH due_subs AS (
                            SELECT DISTINCT n.webhook_subscription_id AS sub_id
                            FROM webhook_notifications n
                            WHERE n.next_delivery_attempt_at IS NOT NULL
                              AND n.next_delivery_attempt_at <= %s
                              AND n.delivered_at IS NULL
                              AND n.delivery_attempt_aborted_at IS NULL
                              AND NOT (n.webhook_subscription_id = ANY(%s::uuid[]))
                              AND EXISTS (
                                  SELECT 1 FROM webhook_subscriptions s
                                  WHERE s.id = n.webhook_subscription_id
                              )
                            ORDER BY sub_id ASC
                        ),
                        unlocked AS (
                            SELECT
                                ds.sub_id,
                                u.id,
                                u.prev_due_at,
                                u.prev_created_at
                            FROM due_subs ds
                            CROSS JOIN LATERAL (
                                SELECT
                                    n.id,
                                    n.next_delivery_attempt_at AS prev_due_at,
                                    n.created_at AS prev_created_at
                                FROM webhook_notifications n
                                WHERE n.webhook_subscription_id = ds.sub_id
                                  AND n.next_delivery_attempt_at IS NOT NULL
                                  AND n.next_delivery_attempt_at <= %s
                                  AND n.delivered_at IS NULL
                                  AND n.delivery_attempt_aborted_at IS NULL
                                ORDER BY n.next_delivery_attempt_at ASC, n.created_at ASC, n.id ASC
                                LIMIT %s
                                FOR UPDATE OF n SKIP LOCKED
                            ) u
                        ),
                        ranked AS (
                            SELECT
                                id,
                                prev_due_at,
                                prev_created_at,
                                ROW_NUMBER() OVER (
                                    PARTITION BY sub_id
                                    ORDER BY prev_due_at ASC, prev_created_at ASC, id ASC
                                ) AS sub_rn
                            FROM unlocked
                        ),
                        due AS (
                            SELECT id, sub_rn, prev_due_at, prev_created_at
                            FROM ranked
                            ORDER BY sub_rn ASC, prev_due_at ASC, prev_created_at ASC, id ASC
                            LIMIT %s
                        ),
                        claimed AS (
                            UPDATE webhook_notifications wn
                            SET next_delivery_attempt_at = %s,
                                updated_at = %s
                            FROM due
                            WHERE wn.id = due.id
                              AND wn.delivered_at IS NULL
                              AND wn.delivery_attempt_aborted_at IS NULL
                              AND wn.next_delivery_attempt_at IS NOT NULL
                              AND wn.next_delivery_attempt_at <= %s
                            RETURNING wn.*, due.sub_rn, due.prev_due_at, due.prev_created_at
                        )
                        SELECT * FROM claimed
                        ORDER BY sub_rn ASC, prev_due_at ASC, prev_created_at ASC, id ASC
                        """,
                        (
                            now_utc,
                            excluded,
                            now_utc,
                            per_sub,
                            clamped_limit,
                            lease_utc,
                            now_utc,
                            now_utc,
                        ),
                    )
                    rows = await cur.fetchall()
                    return [_row_to_notification(r) for r in rows]

    async def update_notification(
        self, id: str, patch: WebhookNotificationUpdate
    ) -> None:
        if not is_uuid(id):
            return
        sets: list[sql.Composable] = [sql.SQL("updated_at = %s")]
        params: list[Any] = [utc_now()]
        for col in (
            "delivered_at",
            "last_delivery_attempt_at",
            "next_delivery_attempt_at",
            "delivery_attempt_count",
            "delivery_attempt_aborted_at",
        ):
            val = getattr(patch, col)
            if not isinstance(val, _UnsetType):
                sets.append(sql.SQL("{} = %s").format(sql.Identifier(col)))
                params.append(val)
        params.append(canonical_id(id))

        query = sql.SQL(
            "UPDATE webhook_notifications SET {} WHERE id = %s AND delivered_at IS NULL AND delivery_attempt_aborted_at IS NULL"
        ).format(sql.SQL(", ").join(sets))
        async with self._pool.connection() as conn:
            await conn.execute(query, params)


class PostgresStores(Stores):
    def __init__(self, pool: AsyncConnectionPool[Any]) -> None:
        self._pg_sms = PostgresSmsStore(pool)
        super().__init__(
            devices=PostgresDeviceStore(pool),
            sms=self._pg_sms,
            webhooks=PostgresWebhookStore(pool),
        )
        self.pool = pool

    async def aclose(self) -> None:
        await self._pg_sms.aclose()


class PostgresStateStore:
    """Row-locked PostgreSQL `simp_state` implementation of `StateStore`."""

    def __init__(self, pool: AsyncConnectionPool[Any]) -> None:
        self._pool = pool

    async def transact(
        self, key: str, mutate: Callable[[dict[str, Any]], T]
    ) -> T:
        dev_lock_id = (
            canonical_id(key[7:])
            if key.startswith("device:") and is_uuid(key[7:])
            else None
        )
        if dev_lock_id is not None and not has_active_sms_dispatch(dev_lock_id):
            dev_lock_id = None
        async with self._pool.connection() as conn:
            async with conn.transaction():
                if dev_lock_id is not None:
                    async with conn.cursor() as lock_cur:
                        await lock_cur.execute(
                            "SELECT pg_advisory_xact_lock_shared(hashtext('simp_sms_dispatch'), hashtext(%s))",
                            (dev_lock_id,),
                        )
                await conn.execute(
                    """
                    INSERT INTO simp_state (id, data)
                    VALUES (%s, '{}'::jsonb)
                    ON CONFLICT (id) DO NOTHING
                    """,
                    (key,),
                )
                cur = await conn.execute(
                    "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                    (key,),
                )
                row = await cur.fetchone()
                raw_data = row[0] if row is not None else {}
                data = (
                    copy.deepcopy(raw_data)
                    if isinstance(raw_data, dict)
                    else {}
                )
                result = mutate(data)
                await conn.execute(
                    "UPDATE simp_state SET data = %s WHERE id = %s",
                    (_jsonb(data), key),
                )
                return result

    async def transact_with_device_event_webhook(
        self,
        key: str,
        webhooks: Any,
        mutate: Callable[
            [dict[str, Any]], tuple[T, dict[str, Any] | None]
        ],
    ) -> T:
        dev_lock_id = (
            canonical_id(key[7:])
            if key.startswith("device:") and is_uuid(key[7:])
            else None
        )
        if dev_lock_id is not None and not has_active_sms_dispatch(dev_lock_id):
            dev_lock_id = None
        async with self._pool.connection() as conn:
            async with conn.transaction():
                if dev_lock_id is not None:
                    async with conn.cursor() as lock_cur:
                        await lock_cur.execute(
                            "SELECT pg_advisory_xact_lock_shared(hashtext('simp_sms_dispatch'), hashtext(%s))",
                            (dev_lock_id,),
                        )
                await conn.execute(
                    """
                    INSERT INTO simp_state (id, data)
                    VALUES (%s, '{}'::jsonb)
                    ON CONFLICT (id) DO NOTHING
                    """,
                    (key,),
                )
                cur = await conn.execute(
                    "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                    (key,),
                )
                row = await cur.fetchone()
                raw_data = row[0] if row is not None else {}
                data = (
                    copy.deepcopy(raw_data)
                    if isinstance(raw_data, dict)
                    else {}
                )
                result, wh_req = mutate(data)

                if (
                    wh_req is not None
                    and isinstance(webhooks, PostgresWebhookStore)
                    and webhooks._pool is self._pool
                ):
                    try:
                        async with conn.transaction():
                            ev = wh_req["event"]
                            dev_id = canonical_id(str(wh_req["device_id"]))
                            ev_type = str(ev["type"])
                            ev_id = str(ev["id"])
                            target_ev_id = canonical_id(ev_id)
                            if not has_invalid_text(ev_type):
                                async with conn.cursor(
                                    row_factory=dict_row
                                ) as wh_cur:
                                    await wh_cur.execute(
                                        """
                                        SELECT id FROM webhook_subscriptions
                                        WHERE is_active = TRUE AND %s = ANY(events)
                                        ORDER BY created_at ASC
                                        """,
                                        (ev_type,),
                                    )
                                    sub_rows = await wh_cur.fetchall()
                                    if sub_rows:
                                        now = utc_now()
                                        wh_payload = _jsonb(
                                            {
                                                "event": ev_type,
                                                "deviceId": dev_id,
                                                "eventId": ev_id,
                                                "sequence": int(
                                                    ev["sequence"]
                                                ),
                                                "data": dict(ev["data"]),
                                                "createdAt": int(
                                                    ev["createdAt"]
                                                ),
                                            }
                                        )
                                        for sub_row in sub_rows:
                                            sub_id = canonical_id(
                                                str(sub_row["id"])
                                            )
                                            await wh_cur.execute(
                                                """
                                                INSERT INTO webhook_notifications (
                                                    webhook_subscription_id, event, payload, sms_id,
                                                    next_delivery_attempt_at, delivery_attempt_count,
                                                    created_at, updated_at
                                                )
                                                SELECT
                                                    %s::uuid,
                                                    %s::text,
                                                    %s::jsonb,
                                                    NULL::uuid,
                                                    %s::timestamptz,
                                                    0,
                                                    %s::timestamptz,
                                                    %s::timestamptz
                                                WHERE NOT EXISTS (
                                                    SELECT 1 FROM webhook_notifications wn
                                                    WHERE wn.webhook_subscription_id = %s::uuid
                                                      AND wn.event = %s::text
                                                      AND LOWER(wn.payload->>'eventId') = %s::text
                                                )
                                                """,
                                                (
                                                    sub_id,
                                                    ev_type,
                                                    wh_payload,
                                                    now,
                                                    now,
                                                    now,
                                                    sub_id,
                                                    ev_type,
                                                    target_ev_id,
                                                ),
                                            )
                            mark_cb = wh_req.get("mark_enqueued")
                            if callable(mark_cb):
                                mark_cb()
                    except psycopg.OperationalError:
                        raise
                    except Exception:
                        if (
                            conn.broken
                            or conn.closed
                            or conn.pgconn.status != pq.ConnStatus.OK
                        ):
                            raise

                await conn.execute(
                    "UPDATE simp_state SET data = %s WHERE id = %s",
                    (_jsonb(data), key),
                )
                return result

    async def read(self, key: str, view: Callable[[dict[str, Any]], T]) -> T:
        async with self._pool.connection() as conn:
            cur = await conn.execute(
                "SELECT data FROM simp_state WHERE id = %s",
                (key,),
            )
            row = await cur.fetchone()
            raw_data = row[0] if row is not None else {}
            data = (
                copy.deepcopy(raw_data) if isinstance(raw_data, dict) else {}
            )
            return view(data)


async def open_postgres_adapter(
    conninfo: str,
    *,
    min_size: int = 1,
    max_size: int = 10,
    timeout: float = 10.0,
) -> tuple[AsyncConnectionPool[Any], PostgresStores, PostgresStateStore]:
    """Open an AsyncConnectionPool and construct `(pool, PostgresStores, PostgresStateStore)`."""
    pool: AsyncConnectionPool[Any] = AsyncConnectionPool(
        conninfo=conninfo,
        kwargs={"autocommit": True},
        min_size=min_size,
        max_size=max_size,
        timeout=timeout,
        check=AsyncConnectionPool.check_connection,
        open=False,
    )
    await pool.open()
    return pool, PostgresStores(pool), PostgresStateStore(pool)


__all__ = [
    "PostgresDeviceStore",
    "PostgresSmsStore",
    "PostgresStateStore",
    "PostgresStores",
    "PostgresWebhookStore",
    "open_postgres_adapter",
]
