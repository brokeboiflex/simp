# SIMP Go SDK (`github.com/brokeboiflex/simp/sdk/go`)

Complete Go backend & client SDK for the **SIMP** protocol (`spec/`), covering Phases 0–5 (`sms`, `voice`, `notifications`, `signals`, `ui`, `screen`, `data`), durable HMAC-signed commands, WebSocket relays, the ephemeral binary HTTP stream pipe, PostgreSQL storage, `scrcpy-server-v3.3.3` video/control framing, and a typed HTTP/WebSocket client.

> **Authoritative specification:** [`../../spec/`](../../spec/) is the protocol source of truth.

## Package Layout

| Package | Description | External Dependencies |
|---|---|---|
| `github.com/brokeboiflex/simp/sdk/go` | Core domain types, `Stores` & `StateStore` contracts, `MemoryStores` & `MemoryStateStore`, auth (`sk_` keys, constant-time SHA-256), SMS/MMS, HMAC webhooks, FCM HTTP v1 RS256 client, and `ControlPlane` (all 7 scopes, 43 commands, 6 events). | **None** (pure Go stdlib) |
| `github.com/brokeboiflex/simp/sdk/go/gateway` | Standard `net/http.Handler` implementing all REST routes, control/audio/screen WebSockets, and the unbuffered `GET\|PUT /devices/{id}/streams/{streamId}` binary stream pipe. | `github.com/gorilla/websocket` |
| `github.com/brokeboiflex/simp/sdk/go/adapters/postgres` | `pgxpool.Pool` implementation of `DeviceStore`, `SmsStore`, `WebhookStore`, `Stores`, and row-locked `StateStore` (`simp_state`). | `github.com/jackc/pgx/v5` |
| `github.com/brokeboiflex/simp/sdk/go/screen` | `scrcpy-server-v3.3.3` 76-byte video header parser, 12-byte Annex-B packet demuxer, incremental `0x02` `DeviceMessageDecoder`, `ControlSerializer`, and WebSocket `ScreenClient`. | `github.com/gorilla/websocket` |
| `github.com/brokeboiflex/simp/sdk/go/client` | Typed admin/device client covering every REST endpoint, all 43 capability commands, `UIScreenshotToFile`, `ScreenConnect`, `ScreenRecord`, `FilesPull`, `FilesPush`, and `AppsInstall`. | `github.com/gorilla/websocket` |

## Hosting the Gateway with PostgreSQL

Apply [`schema.sql`](./schema.sql) once (`psql "$DATABASE_URL" -f schema.sql`), then mount `gateway.New(...)` on any standard Go `net/http` server:

```go
package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"time"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/brokeboiflex/simp/sdk/go/adapters/postgres"
	"github.com/brokeboiflex/simp/sdk/go/gateway"
	"github.com/jackc/pgx/v5/pgxpool"
)

func main() {
	ctx := context.Background()
	pool, err := pgxpool.New(ctx, os.Getenv("DATABASE_URL"))
	if err != nil {
		log.Fatal(err)
	}
	defer pool.Close()

	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: os.Getenv("SERVER_SECRET"),
		Fcm: simp.FcmConfig{
			ProjectID:   os.Getenv("FIREBASE_PROJECT_ID"),
			ClientEmail: os.Getenv("FIREBASE_CLIENT_EMAIL"),
			PrivateKey:  os.Getenv("FIREBASE_PRIVATE_KEY"),
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	defer gw.Close()

	stopWebhooks := gw.Sender.StartWebhookDelivery(ctx, 5*time.Second)
	defer stopWebhooks()

	log.Fatal(http.ListenAndServe(":3000", gw))
}
```

The gateway automatically accepts requests mounted at `/`, `/api/v1/sender/`, or `/gateway/`.

## Using the Typed Client

```go
cli, err := client.New(client.Options{
	URL:    "http://127.0.0.1:3000/api/v1/sender/",
	Secret: os.Getenv("SERVER_SECRET"),
})

// Enroll a phone across all 7 scopes and print its QR setup link:
enr, err := cli.Enroll(ctx, simp.AllScopes)
fmt.Println(enr.SetupLink)

// Headless UI screenshot saved safely without clobbering existing files:
_, path, err := cli.UIScreenshotToFile(ctx, deviceID, "./screen.webp", nil, "", 15*time.Second)

// Record 5s of pure Annex-B H.264 video from scrcpy-server-v3.3.3:
rec, err := cli.ScreenRecord(ctx, deviceID, client.ScreenRecordInput{
	OutPath:  "./capture.h264",
	Duration: 5 * time.Second,
})

// Stream files to/from the device with SHA-256 integrity verification:
pushed, err := cli.FilesPush(ctx, deviceID, client.FilesPushInput{
	InPath:     "./local.bin",
	RemotePath: "/sdcard/Download/remote.bin",
})
pulled, err := cli.FilesPull(ctx, deviceID, client.FilesPullInput{
	RemotePath: "/sdcard/Download/remote.bin",
	OutPath:    "./downloaded.bin",
})
```

## Verification

```bash
cd sdk/go
go vet ./...
SIMP_TEST_DATABASE_URL="postgresql://simp:simp@127.0.0.1:55439/simp_go_test" go test -race -v ./...
```
