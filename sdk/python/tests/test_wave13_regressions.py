from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Callable
import hashlib
import json
import os
from pathlib import Path
import socket
import struct
import time
from typing import Any, cast
import urllib.parse
import uuid

import httpx
import psycopg
import pytest
import uvicorn

from simp import (
    ALL_SCOPES,
    AsyncSimpClient,
    ControlPlane,
    FcmConfig,
    FcmSendResponse,
    FcmSingleResponse,
    Gateway,
    GatewayConfig,
    HttpError,
    ListNotificationsOptions,
    ListSmsOptions,
    MemoryStateStore,
    MemoryStores,
    NewSms,
    NewSmsBatch,
    NewWebhookSubscription,
    SimpClientError,
    create_gateway,
    deliver_due_webhooks_once,
    enqueue_webhook,
    hash_api_key,
    utc_now,
    verify_command_delivery,
)
from simp.adapters.postgres import (
    PostgresSmsStore,
    PostgresStateStore,
    PostgresStores,
    open_postgres_adapter,
)

DEFAULT_PG_URL = "postgresql://simp:simp@127.0.0.1:55439/simp_py_test"


async def _ok_fcm(
    messages: list[dict[str, Any]], _dev_id: str | None = None
) -> FcmSendResponse:
    return FcmSendResponse(
        success_count=len(messages),
        failure_count=0,
        responses=[
            FcmSingleResponse(success=True, message_id="w13-fcm-ok")
            for _ in messages
        ],
    )


async def _start_uvicorn(
    app: Gateway,
) -> tuple[str, uvicorn.Server, asyncio.Task[None], socket.socket]:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    sock.listen(128)
    port = sock.getsockname()[1]
    cfg = uvicorn.Config(
        app,
        host="127.0.0.1",
        port=port,
        log_level="critical",
        ws="websockets-sansio",
        ws_max_size=16 * 1024 * 1024,
    )
    server = uvicorn.Server(cfg)
    server.install_signal_handlers = lambda: None  # type: ignore[method-assign]
    serve_task = asyncio.create_task(server.serve(sockets=[sock]))
    for _ in range(300):
        if server.started:
            break
        await asyncio.sleep(0.01)
    return f"http://127.0.0.1:{port}", server, serve_task, sock


async def _stop_uvicorn(
    server: uvicorn.Server,
    serve_task: asyncio.Task[None],
    sock: socket.socket,
) -> None:
    server.should_exit = True
    try:
        await asyncio.wait_for(serve_task, timeout=4.0)
    except Exception:
        serve_task.cancel()
        await asyncio.gather(serve_task, return_exceptions=True)
    finally:
        sock.close()


async def _truncate_pg(pool: Any) -> None:
    async with pool.connection() as conn:
        await conn.execute(
            """
            TRUNCATE TABLE
                webhook_notifications,
                webhook_subscriptions,
                sms_media,
                sms,
                sms_batches,
                devices,
                simp_state
            CASCADE
            """
        )


class _FaultInjectingTcpProxy:
    """Controllable local TCP proxy to PostgreSQL supporting instant RST and packet blackholes."""

    def __init__(self, target_host: str, target_port: int) -> None:
        self._target_host = target_host
        self._target_port = target_port
        self._server: asyncio.Server | None = None
        self.port: int = 0
        self._client_writers: set[asyncio.StreamWriter] = set()
        self._upstream_writers: set[asyncio.StreamWriter] = set()
        self._pipe_tasks: set[asyncio.Task[Any]] = set()
        self.blackhole_client_to_upstream = False
        self.blackhole_upstream_to_client = False

    async def start(self) -> None:
        self._server = await asyncio.start_server(
            self._handle_client, "127.0.0.1", 0
        )
        self.port = int(self._server.sockets[0].getsockname()[1])

    @staticmethod
    def _hard_reset_writer(writer: asyncio.StreamWriter) -> None:
        sock = writer.get_extra_info("socket")
        if sock is not None:
            try:
                sock.setsockopt(
                    socket.SOL_SOCKET,
                    socket.SO_LINGER,
                    struct.pack("ii", 1, 0),
                )
            except OSError:
                pass
        try:
            transport = writer.transport
            if transport is not None:
                transport.abort()
                return
        except Exception:
            pass
        try:
            writer.close()
        except Exception:
            pass

    def reset_all(
        self,
        *,
        reset_clients: bool = True,
        reset_upstreams: bool = True,
    ) -> None:
        if reset_clients:
            for cw in list(self._client_writers):
                self._hard_reset_writer(cw)
            self._client_writers.clear()
        if reset_upstreams:
            for uw in list(self._upstream_writers):
                self._hard_reset_writer(uw)
            self._upstream_writers.clear()

    async def _handle_client(
        self,
        client_reader: asyncio.StreamReader,
        client_writer: asyncio.StreamWriter,
    ) -> None:
        self._client_writers.add(client_writer)
        upstream_writer: asyncio.StreamWriter | None = None
        try:
            if (
                self.blackhole_client_to_upstream
                and self.blackhole_upstream_to_client
            ):
                # Hold accepted TCP socket silent while blackholed until healed or reset
                while (
                    self.blackhole_client_to_upstream
                    and self.blackhole_upstream_to_client
                    and not client_writer.is_closing()
                ):
                    await asyncio.sleep(0.05)
                if client_writer.is_closing():
                    return
            upstream_reader, upstream_writer = await asyncio.open_connection(
                self._target_host, self._target_port
            )
            self._upstream_writers.add(upstream_writer)

            async def _pipe_c2u() -> None:
                assert upstream_writer is not None
                try:
                    while True:
                        data = await client_reader.read(16384)
                        if not data:
                            break
                        if self.blackhole_client_to_upstream:
                            continue
                        upstream_writer.write(data)
                        await upstream_writer.drain()
                except Exception:
                    pass
                finally:
                    if not self.blackhole_upstream_to_client:
                        try:
                            upstream_writer.close()
                        except Exception:
                            pass

            async def _pipe_u2c() -> None:
                try:
                    while True:
                        data = await upstream_reader.read(16384)
                        if not data:
                            break
                        if self.blackhole_upstream_to_client:
                            continue
                        client_writer.write(data)
                        await client_writer.drain()
                except Exception:
                    pass
                finally:
                    if not self.blackhole_client_to_upstream:
                        try:
                            client_writer.close()
                        except Exception:
                            pass

            t1 = asyncio.create_task(_pipe_c2u())
            t2 = asyncio.create_task(_pipe_u2c())
            self._pipe_tasks.update({t1, t2})
            t1.add_done_callback(self._pipe_tasks.discard)
            t2.add_done_callback(self._pipe_tasks.discard)
            await asyncio.gather(t1, t2, return_exceptions=True)
        except Exception:
            pass
        finally:
            self._client_writers.discard(client_writer)
            try:
                client_writer.close()
            except Exception:
                pass
            if upstream_writer is not None:
                self._upstream_writers.discard(upstream_writer)
                try:
                    upstream_writer.close()
                except Exception:
                    pass

    async def stop(self) -> None:
        self.blackhole_client_to_upstream = False
        self.blackhole_upstream_to_client = False
        self.reset_all(reset_clients=True, reset_upstreams=True)
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()
        for t in list(self._pipe_tasks):
            if not t.done():
                t.cancel()
        if self._pipe_tasks:
            await asyncio.gather(*self._pipe_tasks, return_exceptions=True)


def _proxy_pg_url(raw_url: str, proxy_port: int) -> str:
    parsed = urllib.parse.urlsplit(raw_url)
    userinfo = ""
    if parsed.username:
        userinfo = urllib.parse.quote(parsed.username, safe="")
        if parsed.password is not None:
            userinfo += f":{urllib.parse.quote(parsed.password, safe='')}"
        userinfo += "@"
    netloc = f"{userinfo}127.0.0.1:{proxy_port}"
    return urllib.parse.urlunsplit(
        (parsed.scheme, netloc, parsed.path, parsed.query, parsed.fragment)
    )


# ──────────────────────────────────────────────────────────────────────────
# 1. Live PostgreSQL Multi-Gateway Compound Fault Scenarios (R13 Blocking #3)
# ──────────────────────────────────────────────────────────────────────────


async def test_pg_multi_gateway_guard_killed_during_5s_lock_with_16_concurrent_sends() -> None:
    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool1, stores1, state1 = await open_postgres_adapter(
        db_url, min_size=1, max_size=6
    )
    pool2, stores2, state2 = await open_postgres_adapter(
        db_url, min_size=1, max_size=6
    )
    assert isinstance(stores1.sms, PostgresSmsStore)
    assert isinstance(stores2.sms, PostgresSmsStore)
    await _truncate_pg(pool1)

    secret = "w13-pg-compound-1"
    gw1 = create_gateway(
        GatewayConfig(
            stores=stores1,
            state=state1,
            server_secret=secret,
            fcm=FcmConfig(project_id="w13-p1", transport=_ok_fcm),
        )
    )
    gw2 = create_gateway(
        GatewayConfig(
            stores=stores2,
            state=state2,
            server_secret=secret,
            fcm=FcmConfig(project_id="w13-p1", transport=_ok_fcm),
        )
    )
    url1, srv1, task1, sock1 = await _start_uvicorn(gw1)
    url2, srv2, task2, sock2 = await _start_uvicorn(gw2)

    try:
        reg = await gw1.control.register(
            {"fcmToken": "tok-w13-16"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        wh_sub = await gw1.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/w13-16",
                "signingSecret": "whsec_w13_16",
                "events": ["message.failed"],
            }
        )

        # Ensure device state row exists before acquiring FOR UPDATE lock
        await state1.transact(f"device:{dev_id}", lambda _s: None)

        async with (
            httpx.AsyncClient(timeout=25.0) as http,
            await psycopg.AsyncConnection.connect(
                db_url, autocommit=False
            ) as lock_conn,
            await psycopg.AsyncConnection.connect(
                db_url, autocommit=True
            ) as admin_conn,
        ):
            async with lock_conn.transaction():
                await lock_conn.execute(
                    "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                    (f"device:{dev_id}",),
                )

                # Launch 16 concurrent send-sms calls against Gateway 1
                send_tasks = [
                    asyncio.create_task(
                        http.post(
                            f"{url1}/devices/{dev_id}/send-sms",
                            headers={"x-server-secret": secret},
                            json={
                                "recipients": [f"+4851100{i:04d}"],
                                "message": f"W13 concurrent send #{i}",
                            },
                        )
                    )
                    for i in range(16)
                ]

                # Wait until all 16 pending SENT rows are committed in `sms`
                for _ in range(150):
                    page = await stores2.sms.list_by_device(
                        dev_id, ListSmsOptions(type="sent", page=1, limit=50)
                    )
                    if page.meta.total == 16:
                        break
                    await asyncio.sleep(0.02)
                else:
                    pytest.fail("Timed out waiting for 16 pending Sms rows")

                assert stores1.sms._guard_conn is not None
                assert stores1.sms._guard_keeper_task is not None
                assert not stores1.sms._guard_keeper_task.done()
                first_guard_pid = stores1.sms._guard_conn.info.backend_pid

                stall_start = time.monotonic()
                killed_once = False
                killed_twice = False
                reconnected_pids: list[int] = []
                sweeps = 0

                while time.monotonic() - stall_start < 5.1:
                    elapsed = time.monotonic() - stall_start
                    if elapsed >= 0.8 and not killed_once:
                        killed_once = True
                        await admin_conn.execute(
                            "SELECT pg_terminate_backend(%s)",
                            (first_guard_pid,),
                        )
                        # Even immediately after killing _guard_conn, Gateway 1's blocked
                        # StateStore.transact holds pg_advisory_xact_lock_shared!
                        assert (
                            await stores2.sms.has_active_dispatch(dev_id)
                            is True
                        )

                    if elapsed >= 2.6 and not killed_twice:
                        # Confirm background keeper reconnected _guard_conn after first kill
                        assert stores1.sms._guard_conn is not None
                        second_pid = stores1.sms._guard_conn.info.backend_pid
                        assert second_pid != first_guard_pid
                        reconnected_pids.append(second_pid)
                        killed_twice = True
                        await admin_conn.execute(
                            "SELECT pg_terminate_backend(%s)",
                            (second_pid,),
                        )
                        assert (
                            await stores2.sms.has_active_dispatch(dev_id)
                            is True
                        )

                    # Direct SQL predicate test: transition_status(DISPATCH_INTERRUPTED) MUST refuse!
                    sample_page = await stores2.sms.list_by_device(
                        dev_id, ListSmsOptions(type="sent", page=1, limit=5)
                    )
                    _, direct_transitioned = (
                        await stores2.sms.transition_status(
                            device_id=dev_id,
                            sms_id=sample_page.data[0].id,
                            batch_id=sample_page.data[0].sms_batch_id,
                            normalized="failed",
                            sent_at=None,
                            delivered_at=None,
                            failed_at=utc_now(),
                            error_code="DISPATCH_INTERRUPTED",
                            error_message="Direct sweep attempt during live lock",
                            only_from_pending=True,
                        )
                    )
                    assert direct_transitioned is False

                    # Gateway 2 sweeps both directly and via GET /messages
                    await gw2.reconcile_expired_sms(dev_id)
                    r_msgs = await http.get(
                        f"{url2}/devices/{dev_id}/messages?type=sent&limit=50",
                        headers={"x-server-secret": secret},
                    )
                    assert r_msgs.status_code == 200
                    data_rows = r_msgs.json()["data"]["data"]
                    assert len(data_rows) == 16
                    assert all(r["status"] == "pending" for r in data_rows)
                    sweeps += 1
                    await asyncio.sleep(0.20)

                assert killed_once and killed_twice
                assert len(reconnected_pids) == 1
                assert sweeps >= 15

            # Release 5s simp_state lock -> all 16 concurrent sends complete 200 OK
            responses = await asyncio.gather(*send_tasks)

        assert all(r.status_code == 200 for r in responses)
        for r in responses:
            payload = r.json()["data"]
            assert payload["fcm"]["successCount"] == 1
            assert payload["fcm"]["failureCount"] == 0

        # Keeper task and guard connection cleaned up immediately on 0 active dispatches
        assert stores1.sms._total_active_dispatches == 0
        assert stores1.sms._guard_conn is None
        assert stores1.sms._guard_keeper_task is None

        final_page = await stores2.sms.list_by_device(
            dev_id, ListSmsOptions(type="sent", page=1, limit=50)
        )
        assert final_page.meta.total == 16
        assert all(
            m.status == "pending" and m.error_code is None
            for m in final_page.data
        )
        assert len(await gw2.control.pending(dev_id)) == 16

        notifs = await stores2.webhooks.list_notifications(
            ListNotificationsOptions(
                webhook_subscription_id=wh_sub.id, event="message.failed"
            )
        )
        assert notifs.meta.total == 0
    finally:
        await _stop_uvicorn(srv1, task1, sock1)
        await _stop_uvicorn(srv2, task2, sock2)
        gw1.stop()
        gw2.stop()
        await stores1.aclose()
        await stores2.aclose()
        await pool1.close()
        await pool2.close()


async def test_pg_multi_gateway_all_gw1_connections_reset_during_5s_lock_and_8s_proxy_blackhole() -> None:
    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    parsed_db = urllib.parse.urlsplit(db_url)
    pg_host = parsed_db.hostname or "127.0.0.1"
    pg_port = parsed_db.port or 55439

    proxy1 = _FaultInjectingTcpProxy(pg_host, pg_port)
    await proxy1.start()
    proxy_db_url = _proxy_pg_url(db_url, proxy1.port)

    pool1, stores1, state1 = await open_postgres_adapter(
        proxy_db_url, min_size=1, max_size=6, timeout=3.0
    )
    pool2, stores2, state2 = await open_postgres_adapter(
        db_url, min_size=1, max_size=6
    )
    await _truncate_pg(pool2)

    secret = "w13-pg-proxy-compound"
    gw1 = create_gateway(
        GatewayConfig(
            stores=stores1,
            state=state1,
            server_secret=secret,
            fcm=FcmConfig(project_id="w13-p2", transport=_ok_fcm),
        )
    )
    gw2 = create_gateway(
        GatewayConfig(
            stores=stores2,
            state=state2,
            server_secret=secret,
            fcm=FcmConfig(project_id="w13-p2", transport=_ok_fcm),
        )
    )
    url1, srv1, task1, sock1 = await _start_uvicorn(gw1)
    url2, srv2, task2, sock2 = await _start_uvicorn(gw2)

    try:
        reg = await gw1.control.register(
            {"fcmToken": "tok-w13-proxy"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        api_key_hash = hash_api_key(reg.api_key)
        await state2.transact(f"device:{dev_id}", lambda _s: None)

        # ── Part A: ALL Gateway 1 connections (both _guard_conn and StateStore.transact)
        #    reset mid-stall during a 5s `simp_state` lock while Gateway 2 sweeps every 60ms! ──
        async with (
            httpx.AsyncClient(timeout=30.0) as http,
            await psycopg.AsyncConnection.connect(
                db_url, autocommit=False
            ) as lock_conn,
        ):
            async with lock_conn.transaction():
                await lock_conn.execute(
                    "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                    (f"device:{dev_id}",),
                )

                send_tasks_a = [
                    asyncio.create_task(
                        http.post(
                            f"{url1}/devices/{dev_id}/send-sms",
                            headers={"x-server-secret": secret},
                            json={
                                "recipients": [f"+4852200{i:04d}"],
                                "message": f"All-conn-reset #{i}",
                            },
                        )
                    )
                    for i in range(6)
                ]

                for _ in range(100):
                    page_a = await stores2.sms.list_by_device(
                        dev_id, ListSmsOptions(type="sent", page=1, limit=20)
                    )
                    if page_a.meta.total == 6:
                        break
                    await asyncio.sleep(0.02)
                else:
                    pytest.fail("Timed out waiting for 6 Sms rows in Part A")

                stall_t0 = time.monotonic()
                did_total_reset = False
                while time.monotonic() - stall_t0 < 5.0:
                    await gw2.reconcile_expired_sms(dev_id)
                    if (
                        not did_total_reset
                        and time.monotonic() - stall_t0 >= 2.3
                    ):
                        did_total_reset = True
                        # Hard-reset ALL TCP connections between Gateway 1 and Postgres!
                        proxy1.reset_all(
                            reset_clients=True, reset_upstreams=True
                        )
                    # Sweep immediately (within milliseconds of total TCP reset!)
                    await gw2.reconcile_expired_sms(dev_id)
                    check_a = await stores2.sms.list_by_device(
                        dev_id, ListSmsOptions(type="sent", page=1, limit=20)
                    )
                    assert all(m.status == "pending" for m in check_a.data)
                    await asyncio.sleep(0.06)

                assert did_total_reset is True

            resps_a = await asyncio.gather(*send_tasks_a)

        assert all(r.status_code == 200 for r in resps_a)
        after_a = await stores2.sms.list_by_device(
            dev_id, ListSmsOptions(type="sent", page=1, limit=20)
        )
        assert after_a.meta.total == 6
        assert all(
            m.status == "pending" and m.error_code is None for m in after_a.data
        )
        pending_deliveries_a = await gw2.control.pending(dev_id)
        assert len(pending_deliveries_a) == 6

        # ── Part B: 8-second TCP proxy blackhole + RST while Gateway 2 sweeps ──
        # Variant B1 (symmetric 8s packet blackhole + RST at 8s): upstream sockets stay open
        # in Postgres during the 8s blackhole, then RST fires at 8.0s and proxy heals ->
        # Gateway 1 pre-retry guard + 2s post-active grace allow clean retry (200 OK, 0 false fails).
        reg_b1 = await gw2.control.register(
            {"fcmToken": "tok-w13-b1"}, list(ALL_SCOPES)
        )
        dev_b1 = reg_b1.device.id
        await state2.transact(f"device:{dev_b1}", lambda _s: None)

        async with (
            httpx.AsyncClient(timeout=30.0) as http,
            await psycopg.AsyncConnection.connect(
                db_url, autocommit=False
            ) as lock_conn_b1,
        ):
            async with lock_conn_b1.transaction():
                await lock_conn_b1.execute(
                    "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                    (f"device:{dev_b1}",),
                )
                send_b1 = asyncio.create_task(
                    http.post(
                        f"{url1}/devices/{dev_b1}/send-sms",
                        headers={"x-server-secret": secret},
                        json={
                            "recipients": ["+48533000001"],
                            "message": "8s symmetric blackhole + RST",
                        },
                    )
                )
                for _ in range(100):
                    p_b1 = await stores2.sms.list_by_device(
                        dev_b1, ListSmsOptions(type="sent", page=1, limit=10)
                    )
                    if p_b1.meta.total == 1:
                        break
                    await asyncio.sleep(0.02)
                else:
                    pytest.fail("Timed out waiting for Variant B1 Sms row")

                # Start 8.0s blackhole on proxy1 (dropping packets both ways without closing upstream yet)
                proxy1.blackhole_client_to_upstream = True
                proxy1.blackhole_upstream_to_client = True

            # Release simp_state lock on Postgres while proxy1 remains blackholed for 8.0s
            bh_start = time.monotonic()
            while time.monotonic() - bh_start < 8.0:
                await gw2.reconcile_expired_sms(dev_b1)
                p_mid = await stores2.sms.list_by_device(
                    dev_b1, ListSmsOptions(type="sent", page=1, limit=10)
                )
                assert p_mid.data[0].status == "pending"
                await asyncio.sleep(0.35)

            # At 8.0s: heal blackhole and send hard TCP RST across proxy1!
            proxy1.blackhole_client_to_upstream = False
            proxy1.blackhole_upstream_to_client = False
            proxy1.reset_all(reset_clients=True, reset_upstreams=True)

            # Immediately sweep on gw2 during reconnect race window
            await gw2.reconcile_expired_sms(dev_b1)
            resp_b1 = await send_b1

        assert resp_b1.status_code == 200
        b1_rows = await stores2.sms.list_by_device(
            dev_b1, ListSmsOptions(type="sent", page=1, limit=10)
        )
        assert len(b1_rows.data) == 1
        assert b1_rows.data[0].status == "pending"
        assert b1_rows.data[0].error_code is None
        assert len(await gw2.control.pending(dev_b1)) == 1

        # Variant B2 (asymmetric split-brain 8s blackhole + RST): upstream Postgres sockets
        # are reset immediately while Gateway 1's client sockets are blackholed for 8s so
        # Gateway 2 legitimately sweeps the uncommitted orphan after >2s; when Gateway 1
        # receives RST at 8s and heals, Defense 1d checks `sms_store.get_by_id` under guard,
        # sees `status == "failed"`, queues ZERO commands to the phone, and returns HTTP 500!
        reg_b2 = await gw2.control.register(
            {"fcmToken": "tok-w13-b2"}, list(ALL_SCOPES)
        )
        dev_b2 = reg_b2.device.id
        key_hash_b2 = hash_api_key(reg_b2.api_key)
        await state2.transact(f"device:{dev_b2}", lambda _s: None)

        async with (
            httpx.AsyncClient(timeout=30.0) as http,
            await psycopg.AsyncConnection.connect(
                db_url, autocommit=False
            ) as lock_conn_b2,
        ):
            async with lock_conn_b2.transaction():
                await lock_conn_b2.execute(
                    "SELECT data FROM simp_state WHERE id = %s FOR UPDATE",
                    (f"device:{dev_b2}",),
                )
                send_b2 = asyncio.create_task(
                    http.post(
                        f"{url1}/devices/{dev_b2}/send-sms",
                        headers={"x-server-secret": secret},
                        json={
                            "recipients": ["+48533000002"],
                            "message": "8s split-brain blackhole + RST",
                        },
                    )
                )
                for _ in range(100):
                    p_b2 = await stores2.sms.list_by_device(
                        dev_b2, ListSmsOptions(type="sent", page=1, limit=10)
                    )
                    if p_b2.meta.total == 1:
                        break
                    await asyncio.sleep(0.02)
                else:
                    pytest.fail("Timed out waiting for Variant B2 Sms row")

                # Blackhole Gateway 1 AND reset upstream Postgres sockets so Postgres drops locks
                proxy1.blackhole_client_to_upstream = True
                proxy1.blackhole_upstream_to_client = True
                proxy1.reset_all(reset_clients=False, reset_upstreams=True)

            bh2_start = time.monotonic()
            while time.monotonic() - bh2_start < 8.0:
                await gw2.reconcile_expired_sms(dev_b2)
                await asyncio.sleep(0.40)

            # Confirm Gateway 2 swept the uncommitted orphan during the 8s partition
            swept_mid = await stores2.sms.list_by_device(
                dev_b2, ListSmsOptions(type="sent", page=1, limit=10)
            )
            assert swept_mid.data[0].status == "failed"
            assert swept_mid.data[0].error_code == "DISPATCH_INTERRUPTED"

            # Heal proxy1 and RST Gateway 1's stalled client sockets at 8.0s
            proxy1.blackhole_client_to_upstream = False
            proxy1.blackhole_upstream_to_client = False
            proxy1.reset_all(reset_clients=True, reset_upstreams=False)

            resp_b2 = await send_b2

        # Gateway 1 MUST return 500 (never 200 or 400) and MUST queue ZERO commands for the failed Sms!
        assert resp_b2.status_code == 500
        pending_b2 = await gw2.control.pending(dev_b2)
        assert pending_b2 == [], (
            f"Expected 0 queued commands for already-failed Sms, got {[verify_command_delivery(d, key_hash_b2) for d in pending_b2]}"
        )
        _ = api_key_hash
    finally:
        await _stop_uvicorn(srv1, task1, sock1)
        await _stop_uvicorn(srv2, task2, sock2)
        gw1.stop()
        gw2.stop()
        await stores1.aclose()
        await stores2.aclose()
        await pool1.close()
        await pool2.close()
        await proxy1.stop()


async def test_reconcile_expired_sms_fails_closed_when_has_active_dispatch_errors() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
    now_box = [1_700_000_000_000]
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="fail-closed-sec",
            fcm=FcmConfig(project_id="fc", transport=_ok_fcm),
        )
    )
    gw.control._now = lambda: now_box[0]  # type: ignore[assignment]
    try:
        reg = await gw.control.register({"fcmToken": "tok-fc"}, ["sms"])
        dev_id = reg.device.id
        batch = await stores.sms.create_batch(
            NewSmsBatch(
                device_id=dev_id,
                message="Uncommitted pending during DB hiccup",
                recipient_count=1,
                recipient_preview="+48500123456",
            )
        )
        sms_row = await stores.sms.create(
            NewSms(
                device_id=dev_id,
                sms_batch_id=batch.id,
                message="Uncommitted pending during DB hiccup",
                type="SENT",
                recipient="+48500123456",
                status="pending",
                requested_at=utc_now(),
            )
        )

        # Advance 10s (> 2s orphan grace, < 120s active dispatch grace)
        now_box[0] = int(sms_row.created_at.timestamp() * 1000) + 10_000

        async def _broken_has_active(_dev_id: str) -> bool:
            raise ConnectionError("Transient advisory lock query error")

        setattr(stores.sms, "has_active_dispatch", _broken_has_active)
        await gw.reconcile_expired_sms(dev_id)

        # Fail-closed (`True`) MUST prevent false DISPATCH_INTERRUPTED transition!
        still_pending = await stores.sms.get_by_id(sms_row.id)
        assert still_pending is not None
        assert still_pending.status == "pending"
        assert still_pending.error_code is None

        # Once `has_active_dispatch` recovers and returns `False` AND 2s post-active
        # grace passes, the orphan reconciles cleanly.
        async def _healthy_inactive(_dev_id: str) -> bool:
            return False

        setattr(stores.sms, "has_active_dispatch", _healthy_inactive)
        now_box[0] += 2_500
        await gw.reconcile_expired_sms(dev_id)

        reconciled = await stores.sms.get_by_id(sms_row.id)
        assert reconciled is not None
        assert reconciled.status == "failed"
        assert reconciled.error_code == "DISPATCH_INTERRUPTED"

        # Verify `_last_active_dispatch_at` is strictly bounded to 4,096 entries
        async def _always_active(_dev_id: str) -> bool:
            return True

        setattr(stores.sms, "has_active_dispatch", _always_active)
        for _ in range(4200):
            await gw.reconcile_expired_sms(str(uuid.uuid4()))
        assert len(gw._last_active_dispatch_at) == 4096
    finally:
        gw.stop()


async def test_pre_retry_guard_verification_failure_and_partial_batch_non_pending_exclusion() -> None:
    from simp import IndeterminateDispatchError
    from simp.abstractions import SmsUpdate

    stores = MemoryStores()
    state = MemoryStateStore()
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret="pre-retry-sec",
            fcm=FcmConfig(project_id="pr", transport=_ok_fcm),
        )
    )
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-pr"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        key_hash = hash_api_key(reg.api_key)

        # Part 1: 2-recipient batch where initial submit_batch fails (0 committed),
        # recipient #1 was already marked `failed` before retry, while recipient #2 is still `pending` ->
        # retry MUST queue ONLY recipient #2 and NEVER queue recipient #1!
        real_tx = state.transact
        attempt_count = 0

        async def _intervene_on_first_submit(
            key: str, mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            nonlocal attempt_count
            if (
                key == f"device:{dev_id}"
                and getattr(mutate, "__name__", "") != "_inspect_and_abort"
            ):
                attempt_count += 1
                if attempt_count == 1:
                    # Mark the first pending Sms row `failed` before failing initial submit_batch
                    current_rows = await stores.sms.list_by_device(
                        dev_id, ListSmsOptions(type="sent", page=1, limit=10)
                    )
                    ordered = sorted(
                        current_rows.data, key=lambda r: r.recipient or ""
                    )
                    await stores.sms.update(
                        ordered[0].id,
                        SmsUpdate(
                            status="failed",
                            failed_at=utc_now(),
                            error_code="DISPATCH_INTERRUPTED",
                            error_message="Already failed",
                        ),
                    )
                    raise ConnectionError("Initial submit_batch lost socket")
            return await real_tx(key, mutate)

        state.transact = _intervene_on_first_submit  # type: ignore[method-assign]
        res = await gw.sender.send_sms(
            {
                "deviceId": dev_id,
                "recipients": ["+48590000001", "+48590000002"],
                "message": "Partial pre-retry filter",
            }
        )
        state.transact = real_tx  # type: ignore[method-assign]

        assert res.fcm.success_count == 1
        assert res.fcm.failure_count == 1
        deliveries = await gw.control.pending(dev_id)
        assert len(deliveries) == 1
        queued_env = verify_command_delivery(deliveries[0], key_hash)
        assert queued_env["params"]["recipients"] == ["+48590000002"]

        # Part 2: If pre-retry guard verification fails (has_active_dispatch returns False / raises),
        # raise IndeterminateDispatchError (500) and queue NOTHING!
        submit_calls = 0

        async def _fail_first_submit_only(
            key: str, mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            nonlocal submit_calls
            if (
                key == f"device:{dev_id}"
                and getattr(mutate, "__name__", "") != "_inspect_and_abort"
            ):
                submit_calls += 1
                if submit_calls == 1:
                    raise ConnectionError("Initial submit_batch dropped")
            return await real_tx(key, mutate)

        state.transact = _fail_first_submit_only  # type: ignore[method-assign]

        async def _unverified_guard(_dev_id: str) -> bool:
            return False

        setattr(stores.sms, "has_active_dispatch", _unverified_guard)

        with pytest.raises(IndeterminateDispatchError):
            await gw.sender.send_sms(
                {
                    "deviceId": dev_id,
                    "recipients": ["+48590000003"],
                    "message": "Must not retry without verified guard",
                }
            )
        # submit_calls == 1 proves retry `submit_batch` was NEVER called!
        assert submit_calls == 1
        assert len(await gw.control.pending(dev_id)) == 1
    finally:
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 2. Storage Fault During `send-sms` Returns 500 (Not 400) (R13 Smaller #1)
# ──────────────────────────────────────────────────────────────────────────


async def test_storage_fault_during_send_sms_returns_500_while_domain_refusal_returns_400() -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
    secret = "w13-500-vs-400-sec"
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=secret,
            fcm=FcmConfig(project_id="w13-err", transport=_ok_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register({"fcmToken": "tok-err"}, ["sms"])
        dev_id = reg.device.id
        wh_sub = await gw.sender.create_webhook(
            {
                "deliveryUrl": "https://hooks.example.test/w13-500",
                "signingSecret": "whsec_w13_500",
                "events": ["message.failed"],
            }
        )

        # Inject a non-HttpError database write fault on `submit_batch` while allowing
        # read-only `_inspect_and_abort` recovery to confirm 0 commands committed!
        real_transact = state.transact
        fail_writes = True

        async def _write_fault_tx(
            key: str, mutate: Callable[[dict[str, Any]], Any]
        ) -> Any:
            if (
                fail_writes
                and key == f"device:{dev_id}"
                and getattr(mutate, "__name__", "") != "_inspect_and_abort"
            ):
                raise psycopg.OperationalError(
                    "disk full writing simp_state row"
                )
            return await real_transact(key, mutate)

        state.transact = _write_fault_tx  # type: ignore[method-assign]

        # 1. Direct `sender.send_sms` re-raises the underlying `OperationalError` (not 400 HttpError!)
        with pytest.raises(
            psycopg.OperationalError, match="disk full writing simp_state row"
        ):
            await gw.sender.send_sms(
                {
                    "deviceId": dev_id,
                    "recipients": ["+48601000001"],
                    "message": "Direct send during DB write fault",
                }
            )

        # 2. HTTP `POST /devices/{id}/send-sms` returns HTTP 500 (never 400!)
        async with httpx.AsyncClient(timeout=10.0) as http:
            r_500 = await http.post(
                f"{base_url}/devices/{dev_id}/send-sms",
                headers={"x-server-secret": secret},
                json={
                    "recipients": ["+48601000002", "+48601000003"],
                    "message": "HTTP send during DB write fault",
                },
            )
            assert r_500.status_code == 500

        fail_writes = False
        state.transact = real_transact  # type: ignore[method-assign]

        # All 3 unqueued reachable Sms rows were marked failed (DISPATCH_INTERRUPTED),
        # their batches rolled up to failed with batch.error set, and message.failed webhooks enqueued!
        sent_rows = await stores.sms.list_by_device(
            dev_id, ListSmsOptions(type="sent", page=1, limit=20)
        )
        assert sent_rows.meta.total == 3
        for m in sent_rows.data:
            assert m.status == "failed"
            assert m.error_code == "DISPATCH_INTERRUPTED"
            assert m.sms_batch_id is not None
            b = await stores.sms.get_batch_by_id(m.sms_batch_id)
            assert b is not None
            assert b.status == "failed"
            assert "disk full writing simp_state row" in (b.error or "")

        wh_notifs = await stores.webhooks.list_notifications(
            ListNotificationsOptions(
                webhook_subscription_id=wh_sub.id, event="message.failed"
            )
        )
        assert wh_notifs.meta.total == 3

        # 3. Domain / grant refusal ("Device has no sms grant") STILL returns 400 Failed to send SMS!
        await gw.control.grant(dev_id, ["ui"])
        with pytest.raises(HttpError) as grant_err:
            await gw.sender.send_sms(
                {
                    "deviceId": dev_id,
                    "recipients": ["+48601000004"],
                    "message": "No sms grant refusal",
                }
            )
        assert grant_err.value.status == 400
        assert grant_err.value.message == "Failed to send SMS"

        async with httpx.AsyncClient(timeout=10.0) as http:
            r_400 = await http.post(
                f"{base_url}/devices/{dev_id}/send-sms",
                headers={"x-server-secret": secret},
                json={
                    "recipients": ["+48601000005"],
                    "message": "HTTP no sms grant refusal",
                },
            )
            assert r_400.status_code == 400
            assert r_400.json()["error"] == "Failed to send SMS"
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 3. `200` Webhook With Truncated / Stalled Body Recorded Delivered (R13 Smaller #3)
# ──────────────────────────────────────────────────────────────────────────


async def test_webhook_200_with_truncated_or_stalled_body_recorded_delivered_without_retry() -> None:
    mode_box = ["truncated_chunked"]

    async def _raw_webhook_server(
        reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        try:
            hdrs = await reader.readuntil(b"\r\n\r\n")
            cl = 0
            for line in hdrs.decode("latin1").split("\r\n"):
                if line.lower().startswith("content-length:"):
                    cl = int(line.split(":", 1)[1].strip())
            if cl > 0:
                await reader.readexactly(cl)

            mode = mode_box[0]
            if mode == "truncated_chunked":
                # Send 200 OK + incomplete chunked body, then hard-close socket mid-chunk!
                writer.write(
                    b"HTTP/1.1 200 OK\r\n"
                    b"Content-Type: text/plain\r\n"
                    b"Transfer-Encoding: chunked\r\n"
                    b"Connection: close\r\n\r\n"
                    b"a\r\ntrunc"
                )
                await writer.drain()
                _FaultInjectingTcpProxy._hard_reset_writer(writer)
                return
            if mode == "stalled_content_length":
                # Claim 2048 bytes after 200 OK, send 4 bytes, and stall > 0.25s drain timeout
                writer.write(
                    b"HTTP/1.1 200 OK\r\n"
                    b"Content-Type: application/json\r\n"
                    b"Content-Length: 2048\r\n\r\n"
                    b'{"ok'
                )
                await writer.drain()
                await asyncio.sleep(1.5)
                return
            # 502 with truncated body MUST still be recorded as failure (`ok = False`)
            writer.write(
                b"HTTP/1.1 502 Bad Gateway\r\n"
                b"Transfer-Encoding: chunked\r\n\r\n"
                b"5\r\noops"
            )
            await writer.drain()
        except Exception:
            pass
        finally:
            try:
                writer.close()
            except Exception:
                pass

    server = await asyncio.start_server(_raw_webhook_server, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]

    stores = MemoryStores()
    sub = await stores.webhooks.create_subscription(
        NewWebhookSubscription(
            events=["message.received"],
            delivery_url=f"http://127.0.0.1:{port}/hook",
            signing_secret="w13-trunc-secret",
            is_active=True,
        )
    )

    try:
        # 1. 200 OK + truncated chunked body (RemoteProtocolError / ReadError) -> ok = True!
        mode_box[0] = "truncated_chunked"
        sms_1 = str(uuid.uuid4())
        await enqueue_webhook(stores.webhooks, "message.received", sms_1)
        delivered_1 = await deliver_due_webhooks_once(
            stores.webhooks, timeout_seconds=3.0
        )
        assert delivered_1 == 1

        # 2. 200 OK + stalled Content-Length body -> bounded 0.25s drain, ok = True!
        mode_box[0] = "stalled_content_length"
        sms_2 = str(uuid.uuid4())
        await enqueue_webhook(stores.webhooks, "message.received", sms_2)
        t0 = time.monotonic()
        delivered_2 = await deliver_due_webhooks_once(
            stores.webhooks, timeout_seconds=5.0
        )
        elapsed_2 = time.monotonic() - t0
        assert delivered_2 == 1
        assert elapsed_2 < 1.2

        # Zero due retries remain for either 200 delivery!
        assert await stores.webhooks.list_due_notifications(10) == []
        notifs = await stores.webhooks.list_notifications(
            ListNotificationsOptions(webhook_subscription_id=sub.id)
        )
        assert notifs.meta.total == 2
        for n in notifs.data:
            assert n.delivered_at is not None
            assert n.next_delivery_attempt_at is None
            assert n.delivery_attempt_count == 1

        # 3. 502 Bad Gateway with truncated body STILL counts as failure and schedules retry!
        mode_box[0] = "502_truncated"
        sms_3 = str(uuid.uuid4())
        await enqueue_webhook(stores.webhooks, "message.received", sms_3)
        delivered_3 = await deliver_due_webhooks_once(
            stores.webhooks, timeout_seconds=3.0
        )
        assert delivered_3 == 0

        sub_stats = await stores.webhooks.get_subscription(sub.id)
        assert sub_stats is not None
        assert sub_stats.delivery_attempt_count == 3
        assert sub_stats.successful_delivery_count == 2
        assert sub_stats.delivery_failure_count == 1
    finally:
        server.close()
        await server.wait_closed()


# ──────────────────────────────────────────────────────────────────────────
# 4. Transient `502` on `GET /commands/{id}` During `files_pull` / `files_push` (R13 Smaller #6)
# ──────────────────────────────────────────────────────────────────────────


async def test_files_pull_and_files_push_survive_transient_502_429_and_transport_poll_errors(
    tmp_path: Path,
) -> None:
    stores = MemoryStores()
    state = MemoryStateStore()
    secret = "w13-stream-poll-sec"
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=secret,
            fcm=FcmConfig(project_id="w13-files", transport=_ok_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-files"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        key_hash = hash_api_key(dev_key)

        poll_fault_queue: list[str] = []
        observed_poll_faults: list[str] = []
        real_transport = httpx.AsyncHTTPTransport()

        class _FlakyCommandPollTransport(httpx.AsyncBaseTransport):
            async def handle_async_request(
                self, request: httpx.Request
            ) -> httpx.Response:
                if (
                    request.method == "GET"
                    and f"/devices/{dev_id}/commands/" in request.url.path
                    and poll_fault_queue
                ):
                    fault = poll_fault_queue.pop(0)
                    observed_poll_faults.append(fault)
                    if fault == "502":
                        return httpx.Response(
                            502,
                            headers={"content-type": "text/html"},
                            content=b"<html>502 Bad Gateway</html>",
                            request=request,
                        )
                    if fault == "503":
                        return httpx.Response(
                            503,
                            headers={"content-type": "application/json"},
                            content=b'{"error":"Service temporarily unavailable"}',
                            request=request,
                        )
                    if fault == "429":
                        return httpx.Response(
                            429,
                            headers={"content-type": "application/json"},
                            content=b'{"error":"Rate limited"}',
                            request=request,
                        )
                    if fault == "408":
                        return httpx.Response(
                            408,
                            headers={"content-type": "text/plain"},
                            content=b"Request Timeout",
                            request=request,
                        )
                    if fault == "transport":
                        raise httpx.ReadError(
                            "Transient TCP reset during command poll",
                            request=request,
                        )
                    if fault == "404":
                        return httpx.Response(
                            404,
                            headers={"content-type": "application/json"},
                            content=b'{"error":"Command not found"}',
                            request=request,
                        )
                return await real_transport.handle_async_request(request)

            async def aclose(self) -> None:
                await real_transport.aclose()

        custom_http = httpx.AsyncClient(
            transport=_FlakyCommandPollTransport(),
            follow_redirects=False,
            timeout=15.0,
        )
        async with (
            AsyncSimpClient(
                base_url, server_secret=secret, http_client=custom_http
            ) as admin,
            AsyncSimpClient(base_url, api_key=dev_key) as phone,
        ):
            # 1. `files_pull`: inject 502, 503, 429, 408, and ReadError while streaming 512 KiB
            pull_bytes = os.urandom(512 * 1024)
            pull_sha = hashlib.sha256(pull_bytes).hexdigest()
            pull_dest = tmp_path / "pulled_ok.bin"
            poll_fault_queue[:] = ["502", "503", "429", "408", "transport"]

            async def _phone_serve_pull() -> None:
                deliveries: list[dict[str, Any]] = []
                for _ in range(100):
                    deliveries = await phone.pending_commands(dev_id)
                    if deliveries:
                        break
                    await asyncio.sleep(0.01)
                assert deliveries
                env = verify_command_delivery(deliveries[0], key_hash)
                assert env["type"] == "data.files.pull"
                sid = env["params"]["streamId"]

                async def _slow_chunks() -> AsyncIterator[bytes]:
                    for off in range(0, len(pull_bytes), 65536):
                        await asyncio.sleep(0.04)
                        yield pull_bytes[off : off + 65536]

                async with httpx.AsyncClient(timeout=15.0) as dev_stream_http:
                    put_res = await dev_stream_http.put(
                        f"{base_url}/devices/{dev_id}/streams/{sid}",
                        headers={
                            "x-api-key": dev_key,
                            "Content-Type": "application/octet-stream",
                        },
                        content=_slow_chunks(),
                    )
                    assert put_res.status_code == 200
                await phone.complete_command(
                    dev_id,
                    env["id"],
                    "succeeded",
                    result={"size": len(pull_bytes), "sha256": pull_sha},
                )

            phone_pull_task = asyncio.create_task(_phone_serve_pull())
            pull_res = await admin.files_pull(
                dev_id,
                "/sdcard/Download/report.bin",
                pull_dest,
                wait_ms=10_000,
            )
            await phone_pull_task

            assert poll_fault_queue == []
            assert pull_res["status"] == "succeeded"
            assert pull_res["bytes"] == len(pull_bytes)
            assert pull_res["sha256"] == pull_sha
            assert pull_dest.read_bytes() == pull_bytes

            # 2. `files_push`: inject 502, transport error, 503, and 429 while uploading 512 KiB
            push_bytes = os.urandom(512 * 1024)
            push_sha = hashlib.sha256(push_bytes).hexdigest()
            push_src = tmp_path / "push_src.bin"
            push_src.write_bytes(push_bytes)
            poll_fault_queue[:] = ["502", "transport", "503", "429"]

            async def _phone_serve_push() -> None:
                deliveries: list[dict[str, Any]] = []
                for _ in range(100):
                    deliveries = await phone.pending_commands(dev_id)
                    if deliveries:
                        break
                    await asyncio.sleep(0.01)
                assert deliveries
                env = verify_command_delivery(deliveries[0], key_hash)
                assert env["type"] == "data.files.push"
                sid = env["params"]["streamId"]

                received = bytearray()
                async with httpx.AsyncClient(timeout=15.0) as dev_stream_http:
                    async with dev_stream_http.stream(
                        "GET",
                        f"{base_url}/devices/{dev_id}/streams/{sid}",
                        headers={"x-api-key": dev_key},
                    ) as gs:
                        assert gs.status_code == 200
                        async for chunk in gs.aiter_bytes():
                            await asyncio.sleep(0.04)
                            received.extend(chunk)
                assert bytes(received) == push_bytes
                await phone.complete_command(
                    dev_id,
                    env["id"],
                    "succeeded",
                    result={
                        "path": env["params"]["path"],
                        "size": len(received),
                        "sha256": push_sha,
                    },
                )

            phone_push_task = asyncio.create_task(_phone_serve_push())
            push_res = await admin.files_push(
                dev_id,
                push_src,
                "/sdcard/Download/uploaded.bin",
                wait_ms=10_000,
            )
            await phone_push_task

            assert poll_fault_queue == []
            assert push_res["status"] == "succeeded"
            assert push_res["bytes"] == len(push_bytes)
            assert push_res["result"]["sha256"] == push_sha

            # 3. Permanent 4xx (e.g. 404 Not Found) on poll STILL aborts immediately!
            poll_fault_queue[:] = ["404"]
            t_404 = time.monotonic()
            with pytest.raises(SimpClientError) as permanent_err:
                await admin.files_push(
                    dev_id,
                    push_src,
                    "/sdcard/Download/abort_404.bin",
                    wait_ms=10_000,
                )
            assert permanent_err.value.status == 404
            assert time.monotonic() - t_404 < 2.0

        await custom_http.aclose()
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()


# ──────────────────────────────────────────────────────────────────────────
# 5. Evicted Idempotency Key Replay Terminal Status & `schema.sql` Index
# ──────────────────────────────────────────────────────────────────────────


async def test_evicted_idempotency_key_replay_preserves_terminal_status_and_schema_index() -> None:
    # 1. Verify `schema.sql` defines `devices_api_key_hash_idx` and applies cleanly on Postgres
    schema_path = Path(__file__).resolve().parents[1] / "schema.sql"
    schema_sql = schema_path.read_text(encoding="utf-8")
    assert (
        "create index if not exists devices_api_key_hash_idx on devices (api_key_hash);"
        in schema_sql.lower()
    )

    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    async with await psycopg.AsyncConnection.connect(
        db_url, autocommit=True
    ) as pg_conn:
        await pg_conn.execute(cast(Any, schema_sql))
        cur = await pg_conn.execute(
            """
            SELECT indexname
            FROM pg_indexes
            WHERE schemaname = 'public'
              AND tablename = 'devices'
              AND indexname = 'devices_api_key_hash_idx'
            """
        )
        idx_row = await cur.fetchone()
        assert idx_row is not None and idx_row[0] == "devices_api_key_hash_idx"

    # 2. Verify evicted commands preserve terminal `status` (`succeeded`, `failed` + `error`,
    #    `indeterminate`, `expired`) and `finishedAt` on replay in BOTH `submit` and `submit_batch`
    stores = MemoryStores()
    state = MemoryStateStore()
    now_box = [1_700_000_000_000]
    cp = ControlPlane(
        stores.devices,
        state,
        now=lambda: now_box[0],
        webhooks=stores.webhooks,
    )
    reg = await cp.register({"fcmToken": "tok-evict-status"}, list(ALL_SCOPES))
    dev_id = reg.device.id

    # Create 4 commands via `submit` and 4 commands via `submit_batch` covering all 4 terminal states
    c_succ = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "home"},
            "idempotencyKey": "ev-submit-succeeded",
            "ttlMs": 300_000,
        },
    )
    c_fail = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "back"},
            "idempotencyKey": "ev-submit-failed",
            "ttlMs": 300_000,
        },
    )
    c_indet = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "recents"},
            "idempotencyKey": "ev-submit-indeterminate",
            "ttlMs": 300_000,
        },
    )
    c_exp = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "notifications"},
            "idempotencyKey": "ev-submit-expired",
            "ttlMs": 1_000,
        },
    )

    batch_init = await cp.submit_batch(
        dev_id,
        [
            {
                "type": "ui.global",
                "params": {"action": "home"},
                "idempotencyKey": "ev-batch-succeeded",
                "ttlMs": 300_000,
            },
            {
                "type": "ui.global",
                "params": {"action": "back"},
                "idempotencyKey": "ev-batch-failed",
                "ttlMs": 300_000,
            },
            {
                "type": "ui.global",
                "params": {"action": "recents"},
                "idempotencyKey": "ev-batch-indeterminate",
                "ttlMs": 300_000,
            },
        ],
    )
    b_succ, b_fail, b_indet = [rec for rec, _err in batch_init]
    assert b_succ is not None and b_fail is not None and b_indet is not None

    now_box[0] += 1_500  # Expires `c_exp` (`ttlMs=1000`) while others have `ttlMs=300000`
    fin_ts = now_box[0]

    await cp.complete(
        dev_id, {"commandId": c_succ["id"], "status": "succeeded"}
    )
    await cp.complete(
        dev_id,
        {
            "commandId": c_fail["id"],
            "status": "failed",
            "error": "Target view detached before tap",
        },
    )
    await cp.complete(
        dev_id,
        {
            "commandId": c_indet["id"],
            "status": "indeterminate",
            "error": "Process restarted after dispatch journal",
        },
    )
    await cp.complete(
        dev_id, {"commandId": b_succ["id"], "status": "succeeded"}
    )
    await cp.complete(
        dev_id,
        {
            "commandId": b_fail["id"],
            "status": "failed",
            "error": "Batch action rejected by window manager",
        },
    )
    await cp.complete(
        dev_id,
        {"commandId": b_indet["id"], "status": "indeterminate"},
    )

    # Complete 115 filler commands so all 7 commands above are evicted from the 100-command ring!
    for idx in range(115):
        now_box[0] += 5
        filler = await cp.submit(
            dev_id,
            {
                "type": "signals.status",
                "params": {},
                "idempotencyKey": f"ev-filler-{idx}",
                "ttlMs": 300_000,
            },
        )
        await cp.complete(
            dev_id, {"commandId": filler["id"], "status": "succeeded"}
        )

    target_ids = {
        c_succ["id"],
        c_fail["id"],
        c_indet["id"],
        c_exp["id"],
        b_succ["id"],
        b_fail["id"],
        b_indet["id"],
    }
    retained_ids = await state.read(
        f"device:{dev_id}",
        lambda raw: {c["id"] for c in (raw.get("commands") or [])},
    )
    assert target_ids.isdisjoint(retained_ids)

    # Replay via `submit`: terminal status, finishedAt, and error MUST be preserved!
    rep_succ = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "home"},
            "idempotencyKey": "ev-submit-succeeded",
            "ttlMs": 300_000,
        },
    )
    assert rep_succ["id"] == c_succ["id"]
    assert rep_succ["status"] == "succeeded"
    assert rep_succ["finishedAt"] == fin_ts

    rep_fail = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "back"},
            "idempotencyKey": "ev-submit-failed",
            "ttlMs": 300_000,
        },
    )
    assert rep_fail["id"] == c_fail["id"]
    assert rep_fail["status"] == "failed"
    assert rep_fail["finishedAt"] == fin_ts
    assert rep_fail["error"] == "Target view detached before tap"

    rep_indet = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "recents"},
            "idempotencyKey": "ev-submit-indeterminate",
            "ttlMs": 300_000,
        },
    )
    assert rep_indet["id"] == c_indet["id"]
    assert rep_indet["status"] == "indeterminate"
    assert rep_indet["finishedAt"] == fin_ts
    assert rep_indet["error"] == "Process restarted after dispatch journal"

    rep_exp = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "notifications"},
            "idempotencyKey": "ev-submit-expired",
            "ttlMs": 1_000,
        },
    )
    assert rep_exp["id"] == c_exp["id"]
    assert rep_exp["status"] == "expired"

    # Replay via `submit_batch`: terminal status, finishedAt, and error MUST also be preserved!
    batch_replay = await cp.submit_batch(
        dev_id,
        [
            {
                "type": "ui.global",
                "params": {"action": "home"},
                "idempotencyKey": "ev-batch-succeeded",
                "ttlMs": 300_000,
            },
            {
                "type": "ui.global",
                "params": {"action": "back"},
                "idempotencyKey": "ev-batch-failed",
                "ttlMs": 300_000,
            },
            {
                "type": "ui.global",
                "params": {"action": "recents"},
                "idempotencyKey": "ev-batch-indeterminate",
                "ttlMs": 300_000,
            },
        ],
    )
    rb_succ, err0 = batch_replay[0]
    rb_fail, err1 = batch_replay[1]
    rb_indet, err2 = batch_replay[2]
    assert err0 is None and rb_succ is not None
    assert rb_succ["id"] == b_succ["id"]
    assert rb_succ["status"] == "succeeded"
    assert rb_succ["finishedAt"] == fin_ts

    assert err1 is None and rb_fail is not None
    assert rb_fail["id"] == b_fail["id"]
    assert rb_fail["status"] == "failed"
    assert rb_fail["finishedAt"] == fin_ts
    assert rb_fail["error"] == "Batch action rejected by window manager"

    assert err2 is None and rb_indet is not None
    assert rb_indet["id"] == b_indet["id"]
    assert rb_indet["status"] == "indeterminate"
    assert rb_indet["finishedAt"] == fin_ts

    # Even after advancing clock past the original 300s TTL (so `evictedCommands` prunes them),
    # replaying `submit` keys still returns their terminal `succeeded` / `failed` status via `idempotency:`!
    now_box[0] += 400_000
    await cp.presence(dev_id, list(ALL_SCOPES), {})  # Triggers compaction
    rep_fail_post_ttl = await cp.submit(
        dev_id,
        {
            "type": "ui.global",
            "params": {"action": "back"},
            "idempotencyKey": "ev-submit-failed",
            "ttlMs": 300_000,
        },
    )
    assert rep_fail_post_ttl["id"] == c_fail["id"]
    assert rep_fail_post_ttl["status"] == "failed"
    assert rep_fail_post_ttl["error"] == "Target view detached before tap"
    assert await cp.pending(dev_id) == []


def _build_nested_ui_tree(depth: int, *, compact: bool = False) -> dict[str, Any]:
    node: dict[str, Any]
    if compact:
        node = {
            "i": depth,
            "c": "FrameLayout",
            "b": [0, 0, 1080, 2400],
            "t": f"leaf-{depth}",
        }
    else:
        node = {
            "id": depth,
            "className": "android.widget.FrameLayout",
            "resourceId": f"com.example:id/level_{depth}",
            "bounds": [0, 0, 1080, 2400],
            "clickable": True,
            "text": f"leaf-{depth}",
        }
    for lvl in range(depth - 1, 0, -1):
        if compact:
            node = {
                "i": lvl,
                "c": "FrameLayout",
                "b": [0, 0, 1080, 2400],
                "k": [node],
            }
        else:
            node = {
                "id": lvl,
                "className": "android.widget.FrameLayout",
                "resourceId": f"com.example:id/level_{lvl}",
                "bounds": [0, 0, 1080, 2400],
                "clickable": False,
                "children": [node],
            }
    return node


async def test_python_gateway_accepts_max_depth_50_ui_tree_over_http_and_ws_and_70_level_sms_metadata() -> None:
    import json as std_json
    import websockets

    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, state = await open_postgres_adapter(
        db_url, min_size=1, max_size=6
    )
    await _truncate_pg(pool)
    secret = "r14-depth-sec"
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=secret,
            fcm=FcmConfig(project_id="r14-depth", transport=_ok_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    ws_base = base_url.replace("http://", "ws://", 1)
    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-r14-depth"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        admin_hdrs = {"x-server-secret": secret}
        dev_hdrs = {"x-api-key": dev_key}

        async with httpx.AsyncClient(timeout=15.0) as http:
            # 1. HTTP POST /devices/{id}/results for ui.tree at maxDepth 31, 32, and 50 (json & compact)
            for depth in (30, 31, 32, 50):
                for fmt, is_compact in (("json", False), ("compact", True)):
                    sub_res = await http.post(
                        f"{base_url}/devices/{dev_id}/commands",
                        headers=admin_hdrs,
                        json={
                            "type": "ui.tree",
                            "params": {"format": fmt, "maxDepth": depth},
                            "idempotencyKey": f"http-ui-tree-{fmt}-{depth}",
                        },
                    )
                    assert sub_res.status_code == 202, sub_res.text
                    cmd_id = sub_res.json()["data"]["id"]

                    res_post = await http.post(
                        f"{base_url}/devices/{dev_id}/results",
                        headers=dev_hdrs,
                        json={
                            "commandId": cmd_id,
                            "status": "succeeded",
                            "result": {
                                "format": fmt,
                                "snapshotId": f"snap-http-{fmt}-{depth}",
                                "capturedAt": 1700000000000,
                                "windowCount": 1,
                                "nodeCount": depth,
                                "truncated": False,
                                "root": _build_nested_ui_tree(
                                    depth, compact=is_compact
                                ),
                            },
                        },
                    )
                    assert res_post.status_code == 200, (
                        f"HTTP ui.tree depth={depth} fmt={fmt} failed: {res_post.status_code} {res_post.text}"
                    )

                    got_cmd = await http.get(
                        f"{base_url}/devices/{dev_id}/commands/{cmd_id}",
                        headers=admin_hdrs,
                    )
                    assert got_cmd.status_code == 200
                    assert got_cmd.json()["data"]["status"] == "succeeded"

            # 2. WebSocket {kind:"result"} for ui.tree at maxDepth 32 and 50 (no 1008 close!)
            async with websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers=dev_hdrs,
            ) as ws:
                await ws.send(
                    std_json.dumps(
                        {
                            "kind": "hello",
                            "capabilities": ["sms", "ui"],
                            "health": {},
                        }
                    )
                )
                ready = std_json.loads(await ws.recv())
                assert ready["kind"] == "ready"

                for depth in (32, 50):
                    sub_res = await http.post(
                        f"{base_url}/devices/{dev_id}/commands",
                        headers=admin_hdrs,
                        json={
                            "type": "ui.tree",
                            "params": {"format": "json", "maxDepth": depth},
                            "idempotencyKey": f"ws-ui-tree-{depth}",
                        },
                    )
                    assert sub_res.status_code == 202
                    cmd_id = sub_res.json()["data"]["id"]
                    # Drain incoming command frame if delivered first
                    ack_seen = False
                    await ws.send(
                        std_json.dumps(
                            {
                                "kind": "result",
                                "commandId": cmd_id,
                                "status": "succeeded",
                                "result": {
                                    "format": "json",
                                    "snapshotId": f"snap-ws-{depth}",
                                    "capturedAt": 1700000000000,
                                    "windowCount": 1,
                                    "nodeCount": depth,
                                    "truncated": False,
                                    "root": _build_nested_ui_tree(depth),
                                },
                            }
                        )
                    )
                    for _ in range(5):
                        frame = std_json.loads(
                            await asyncio.wait_for(ws.recv(), timeout=5.0)
                        )
                        if (
                            frame.get("kind") == "result.ack"
                            and frame.get("commandId") == cmd_id
                        ):
                            ack_seen = True
                            break
                    assert ack_seen

            # 3. 70-level nested send-sms metadata succeeds (200) and round-trips on Postgres
            deep_meta: dict[str, Any] = {"leaf": "depth-70", "": 1, "__x__": 2}
            for lvl in range(69, 0, -1):
                deep_meta = {"lvl": lvl, "nested": deep_meta}

            sms_res = await http.post(
                f"{base_url}/devices/{dev_id}/send-sms",
                headers=admin_hdrs,
                json={
                    "recipients": ["+48500707070"],
                    "message": "70-level metadata test",
                    "metadata": deep_meta,
                },
            )
            assert sms_res.status_code == 200, sms_res.text
            sms_id = sms_res.json()["data"]["smsIds"][0]
            got_sms = await http.get(
                f"{base_url}/devices/{dev_id}/sms/{sms_id}",
                headers=admin_hdrs,
            )
            assert got_sms.status_code == 200
            assert got_sms.json()["data"]["metadata"] == deep_meta
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()
        await stores.aclose()
        await pool.close()


@pytest.mark.asyncio
async def test_wave17_postgres_inbound_mms_dedup_beyond_5_same_timestamp() -> None:
    """Replaying >5 distinct attachment-only MMS with the same sender and receivedAt and no smsId must not duplicate."""
    import base64

    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    secret = "w17-py-mms-dedup-secret"
    pool1, stores1, state1 = await open_postgres_adapter(
        db_url, min_size=1, max_size=4
    )
    await _truncate_pg(pool1)
    pool2, stores2, state2 = await open_postgres_adapter(
        db_url, min_size=1, max_size=4
    )
    gw1 = create_gateway(
        GatewayConfig(
            stores=stores1,
            state=state1,
            server_secret=secret,
            fcm=FcmConfig(project_id="w17-py-mms", transport=_ok_fcm),
        )
    )
    gw2 = create_gateway(
        GatewayConfig(
            stores=stores2,
            state=state2,
            server_secret=secret,
            fcm=FcmConfig(project_id="w17-py-mms", transport=_ok_fcm),
        )
    )
    url1, srv1, task1, sock1 = await _start_uvicorn(gw1)
    url2, srv2, task2, sock2 = await _start_uvicorn(gw2)

    try:
        async with httpx.AsyncClient(timeout=15.0) as http:
            admin_hdrs = {"x-server-secret": secret}
            reg = (
                await http.post(
                    f"{url1}/devices",
                    headers=admin_hdrs,
                    json={"enabled": True, "fcmToken": "tok-w17-py-mms"},
                )
            ).json()["data"]
            dev_id = reg["id"]
            dev_hdrs = {"x-api-key": reg["apiKey"]}

            fixed_ts = 1710000000456
            payloads: list[dict[str, Any]] = []
            for i in range(20):
                raw_bytes = bytes([((i + 1) & 0xFF)]) * (16 + i)
                att: dict[str, Any] = {
                    "contentType": "image/jpeg" if i % 2 == 0 else "image/png",
                    "data": base64.b64encode(raw_bytes).decode("ascii"),
                }
                if i % 3 != 0:
                    att["name"] = f"att-{i}.bin"
                payloads.append(
                    {
                        "sender": "+48500999888",
                        "receivedAtInMillis": fixed_ts,
                        "attachments": [att],
                    }
                )

            first_ids: list[str] = []
            for p in payloads:
                r1 = await http.post(
                    f"{url1}/devices/{dev_id}/receive-sms",
                    headers=dev_hdrs,
                    json=p,
                )
                assert r1.status_code == 200, r1.text
                first_ids.append(r1.json()["data"]["id"])
            assert len(set(first_ids)) == 20

            # Replay all 20 against gw2 (fresh process/store simulation, bypassing any in-memory cache)
            for i, p in enumerate(payloads):
                r2 = await http.post(
                    f"{url2}/devices/{dev_id}/receive-sms",
                    headers=dev_hdrs,
                    json=p,
                )
                assert r2.status_code == 200, r2.text
                assert r2.json()["data"]["id"] == first_ids[i]

            listed = await stores1.sms.list_by_device(
                dev_id, ListSmsOptions(type="received", page=1, limit=100)
            )
            assert listed.meta.total == 20
            assert len(listed.data) == 20

            stored_dev = await stores1.devices.get_by_id(dev_id)
            assert stored_dev is not None
            assert stored_dev.received_sms_count == 20
    finally:
        await _stop_uvicorn(srv2, task2, sock2)
        await _stop_uvicorn(srv1, task1, sock1)
        gw2.stop()
        gw1.stop()
        await stores2.aclose()
        await stores1.aclose()
        await pool2.close()
        await pool1.close()


@pytest.mark.asyncio
async def test_wave18_expired_command_idempotency_replay_returns_expired_without_ws_repush() -> None:
    """Replaying an expired command's idempotencyKey returns status='expired' (never 'pending') and never pushes the dead command to a connected phone."""
    import json as std_json
    import websockets

    db_url = os.environ.get("SIMP_TEST_DATABASE_URL", DEFAULT_PG_URL)
    pool, stores, state = await open_postgres_adapter(
        db_url, min_size=1, max_size=4
    )
    await _truncate_pg(pool)
    secret = "w18-py-expired-replay-secret"
    gw = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=secret,
            fcm=FcmConfig(project_id="w18-exp", transport=_ok_fcm),
        )
    )
    base_url, srv, task, sock = await _start_uvicorn(gw)
    ws_base = base_url.replace("http://", "ws://", 1)

    try:
        reg = await gw.control.register(
            {"fcmToken": "tok-w18-exp"}, list(ALL_SCOPES)
        )
        dev_id = reg.device.id
        dev_key = reg.api_key
        admin_hdrs = {"x-server-secret": secret}
        dev_hdrs = {"x-api-key": dev_key}

        async with httpx.AsyncClient(timeout=15.0) as http:
            # 1. Submit command with ttlMs=1000 while phone is offline
            cmd_payload = {
                "type": "ui.tree",
                "params": {"format": "json"},
                "ttlMs": 1000,
                "idempotencyKey": "w18-exp-key-1",
            }
            r1 = await http.post(
                f"{base_url}/devices/{dev_id}/commands",
                headers=admin_hdrs,
                json=cmd_payload,
            )
            assert r1.status_code == 202, r1.text
            cmd1 = r1.json()["data"]
            assert cmd1["status"] == "pending"
            cmd_id = cmd1["id"]

            # 2. Wait past TTL (1.25s), then connect phone WebSocket and complete hello/ready
            await asyncio.sleep(1.25)
            async with websockets.connect(
                f"{ws_base}/devices/{dev_id}/socket",
                additional_headers=dev_hdrs,
            ) as ws:
                await ws.send(
                    std_json.dumps(
                        {
                            "kind": "hello",
                            "capabilities": list(ALL_SCOPES),
                            "health": {},
                        }
                    )
                )
                ready_frame = std_json.loads(
                    await asyncio.wait_for(ws.recv(), timeout=5.0)
                )
                assert ready_frame["kind"] == "ready"

                # 3. Replay exact same idempotencyKey while command is still in ring:
                # MUST return status == "expired" (matching GET /commands/{id}) and push 0 frames over WS!
                r_replay = await http.post(
                    f"{base_url}/devices/{dev_id}/commands",
                    headers=admin_hdrs,
                    json=cmd_payload,
                )
                assert r_replay.status_code == 202, r_replay.text
                replay_data = r_replay.json()["data"]
                assert replay_data["id"] == cmd_id
                assert replay_data["status"] == "expired"

                r_get = await http.get(
                    f"{base_url}/devices/{dev_id}/commands/{cmd_id}",
                    headers=admin_hdrs,
                )
                assert r_get.status_code == 200
                assert r_get.json()["data"]["status"] == "expired"

                with pytest.raises(asyncio.TimeoutError):
                    await asyncio.wait_for(ws.recv(), timeout=0.25)

            # 4. Evict cmd_id out of both the 100-command ring and evictedCommands, then replay again -> still "expired"
            for i in range(110):
                sub_i = await http.post(
                    f"{base_url}/devices/{dev_id}/commands",
                    headers=admin_hdrs,
                    json={
                        "type": "voice.preflight",
                        "params": {},
                        "idempotencyKey": f"w18-evict-{i}",
                    },
                )
                assert sub_i.status_code == 202
                cid_i = sub_i.json()["data"]["id"]
                fin_i = await http.post(
                    f"{base_url}/devices/{dev_id}/results",
                    headers=dev_hdrs,
                    json={
                        "commandId": cid_i,
                        "status": "succeeded",
                        "result": {},
                    },
                )
                assert fin_i.status_code == 200

            r_replay_evicted = await http.post(
                f"{base_url}/devices/{dev_id}/commands",
                headers=admin_hdrs,
                json=cmd_payload,
            )
            assert r_replay_evicted.status_code == 202
            assert r_replay_evicted.json()["data"]["id"] == cmd_id
            assert r_replay_evicted.json()["data"]["status"] == "expired"
    finally:
        await _stop_uvicorn(srv, task, sock)
        gw.stop()
        await stores.aclose()
        await pool.close()
