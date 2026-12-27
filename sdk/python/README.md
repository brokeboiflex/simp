# SIMP Python SDK (`simp-sdk`)

Production-grade Python 3.11+ backend gateway, storage adapters, `scrcpy-server-v3.3.3` binary screen codec, and typed client SDK for the SIMP v1 protocol (`spec/`).

## Features

- **Storage-neutral core (`simp`)**: Domain models, partial-update `UNSET` storage protocols, task-safe in-memory stores (`MemoryStores`, `MemoryStateStore`), constant-time authentication (`sk_` API keys & `x-server-secret`), SMS/MMS lifecycle, HMAC-SHA256 webhooks with 6-attempt exponential backoff, FCM HTTP v1 wake/transport, and the complete SIMP v1 `ControlPlane` (all 7 capability scopes, 42 command validators, and 6 device event types) with **zero database driver imports in core**.
- **Framework-neutral ASGI 3.0 gateway (`create_gateway`)**: Mountable directly in Uvicorn, Hypercorn, Starlette, FastAPI, or any ASGI 3.0 host. Serves all REST routes, all 3 WebSocket channels (`/socket`, `/audio/{callId}`, `/screen/{sessionId}`), and the bounded pull-driven binary HTTP stream pipe (`GET|PUT /devices/{id}/streams/{streamId}`).
- **PostgreSQL adapter (`simp.adapters.postgres`)**: Async `psycopg` v3 (`AsyncConnectionPool`) implementation of `DeviceStore`, `SmsStore`, `WebhookStore`, `Stores`, and row-locked `PostgresStateStore` (`SELECT ... FOR UPDATE`).
- **Live screen codec & session client (`simp.screen`)**: Exact `scrcpy-server-v3.3.3` 76-byte video header parser, incremental 12-byte frame demuxer, incremental `DeviceMessageDecoder`, binary `ScrcpyControlSerializer`, and async `ScreenClient`.
- **Typed client (`AsyncSimpClient` & `SimpClient`)**: Admin/device REST client plus helpers for all 42 commands, atomic non-clobber `ui_screenshot`, pure Annex-B `screen_record`, and concurrent SHA-256-verified `files_pull`, `files_push`, and `apps_install`.

## Installation

```bash
uv pip install simp-sdk
# With PostgreSQL and FCM service-account JWT extras:
uv pip install "simp-sdk[postgres,fcm]"
```

## Quick Start

### Running the ASGI Gateway with PostgreSQL

```python
import os
import uvicorn
from simp import FcmConfig, GatewayConfig, create_gateway
from simp.adapters.postgres import open_postgres_adapter


async def build_app():
    pool, stores, state = await open_postgres_adapter(os.environ["DATABASE_URL"])
    gateway = create_gateway(
        GatewayConfig(
            stores=stores,
            state=state,
            server_secret=os.environ["SERVER_SECRET"],
            fcm=FcmConfig(
                project_id=os.environ["FIREBASE_PROJECT_ID"],
                client_email=os.environ.get("FIREBASE_CLIENT_EMAIL"),
                private_key=os.environ.get("FIREBASE_PRIVATE_KEY"),
            ),
        )
    )
    gateway.sender.start_webhook_delivery()
    return gateway
```

Apply the PostgreSQL schema before booting:

```bash
psql "$DATABASE_URL" -f schema.sql
```

### Using the Typed Client

```python
from simp import AsyncSimpClient

async def main():
    async with AsyncSimpClient("http://127.0.0.1:3000", server_secret="secret") as client:
        enrollment = await client.enroll(["sms", "ui", "screen", "data"])
        print("Scan QR link:", enrollment["setupLink"])

        devices = await client.list_devices()
        if devices:
            dev_id = devices[0]["id"]
            await client.send_sms(dev_id, ["+48123456789"], "Hello from Python!")
            tree = await client.ui_tree(dev_id, wait_ms=5000)
            await client.files_pull(dev_id, "/sdcard/Download/report.pdf", "./report.pdf")
```

## Development & Verification

```bash
uv run pyright
SIMP_TEST_DATABASE_URL="postgresql://simp:simp@127.0.0.1:55439/simp_py_test" uv run pytest
```
