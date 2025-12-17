# Express rewrite (gateway + webhooks)

Runs an Express.js server compatible with the existing Android + client contracts:

- Base path: `/api/v1`
- Auth: `x-server-secret: <secret>` (or `Authorization: Bearer <secret>`)
- Gateway: devices + send/receive/status endpoints
- Webhooks: subscriptions + notifications + delivery retries

## Setup

From repo root:

1. `cp rewrite/.env.example rewrite/.env` (or create it manually on Windows)
2. Create the tables in Supabase by running `rewrite/supabase.sql` in the Supabase SQL editor
3. Fill `DATABASE_URL` + `SERVER_SECRET` (and Firebase vars if you want to send SMS via FCM)
4. Install + run:
   - `cd rewrite`
   - `npm install`
   - `npm run dev`

## Routes (covered)

All routes are under `/api/v1` and require the server secret header.

Optional: add `x-user-id: <userId>` (or `?userId=<userId>`) to scope list/stats and enforce device ownership.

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
