# Express rewrite (gateway + webhooks + api keys)

Runs an Express.js server compatible with the existing Android + client contracts:

- Base path: `/api/v1`
- Auth: `x-api-key: <apiKey>` header (or `?apiKey=`)
- Gateway: devices + send/receive/status endpoints
- Webhooks: subscriptions + notifications + delivery retries

## Setup

From repo root:

1. `cp rewrite/.env.example rewrite/.env` (or create it manually on Windows)
2. Fill `MONGO_URI` (and Firebase vars if you want to send SMS via FCM)
3. Install + run:
   - `pnpm -C rewrite install`
   - `pnpm -C rewrite dev`

## Create your first API key

This rewrite has no user signup/login; bootstrap an API key via the script:

- `pnpm -C rewrite create-api-key`
- Or for an existing user id: `pnpm -C rewrite create-api-key -- --user <userObjectId>`

The script prints `{ apiKey, apiKeyId, userId }`. Use `apiKey` for requests.

## Routes (covered)

All routes are under `/api/v1` and require API key auth.

- `GET /gateway/stats`
- `POST /gateway/devices`
- `GET /gateway/devices`
- `PATCH /gateway/devices/:id`
- `DELETE /gateway/devices/:id` (returns `{}`; does not delete, matches legacy)
- `POST /gateway/devices/:id/send-sms` (also `/sendSMS`)
- `POST /gateway/devices/:id/send-bulk-sms`
- `POST /gateway/devices/:id/receive-sms` (also `/receiveSMS`)
- `GET /gateway/devices/:id/get-received-sms` (also `/getReceivedSMS`)
- `GET /gateway/devices/:id/messages`
- `PATCH /gateway/devices/:id/sms-status`
- `GET /gateway/devices/:id/sms/:smsId`
- `GET /gateway/devices/:id/sms-batch/:smsBatchId`

Webhooks:

- `GET /webhooks`
- `GET /webhooks/notifications`
- `GET /webhooks/:webhookId`
- `POST /webhooks`
- `PATCH /webhooks/:webhookId`

API keys (requires an API key already):

- `GET /api-keys`
- `POST /api-keys`

