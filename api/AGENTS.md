# API (NestJS) agent notes

This guide applies to everything under `api/`.

## Fast loop

From repo root:

- Install: `pnpm -C api install`
- Dev server: `pnpm -C api start:dev`
- Single unit test file: `pnpm -C api test -- gateway.service.spec.ts`
- Format: `pnpm -C api format`
- Lint (autofix): `pnpm -C api lint`

## Routing + auth (don't rediscover this)

- Base path is `/api/v1` (see `api/src/main.ts`).
- `AuthGuard` accepts:
  - `Authorization: Bearer <jwt>`, or
  - `x-api-key: <apiKey>` header (or `?apiKey=`).
- Device-scoped routes should use `@UseGuards(AuthGuard, CanModifyDevice)` (ownership/admin).

## Gateway API cheat sheet (routes + code owners)

All routes below are under `/api/v1`:

- `POST /gateway/devices` -> register device (`api/src/gateway/gateway.controller.ts`, `api/src/gateway/gateway.service.ts`)
- `PATCH /gateway/devices/:id` -> update device (same)
- `POST /gateway/devices/:id/send-sms` (also legacy `sendSMS`) -> send SMS (`GatewayService.sendSMS`)
- `POST /gateway/devices/:id/send-bulk-sms` -> bulk send (`GatewayService.sendBulkSMS`)
- `POST /gateway/devices/:id/receive-sms` (also legacy `receiveSMS`) -> receive SMS (`GatewayService.receiveSMS`)
- `PATCH /gateway/devices/:id/sms-status` -> update outgoing status (`GatewayService.updateSMSStatus`)
- `GET /gateway/devices/:id/get-received-sms` (also legacy `getReceivedSMS`) -> paginated receive list (`GatewayService.getReceivedSMS`)
- `GET /gateway/devices/:id/messages` -> paginated message history (`GatewayService.getMessages`)

## FCM payload contract (server -> android)

Backend sends FCM data messages with:

- `data.smsData`: JSON string containing `smsId`, `smsBatchId`, `message`, `simNumber?`, `recipients: string[]`.
- Legacy fields still included: `smsBody`, `receivers` (don't remove without updating Android + old clients).

If you change the payload shape or key name (`smsData`), update Android `FCMService` + `SMSPayload` in the same patch.

## Queue behavior (bulk / rate limiting)

- Enable with `USE_SMS_QUEUE=true` in env.
- Optional env `MAX_SMS_BATCH_SIZE` controls messages per Bull job (default 5).
- Queue name: `sms`, job name: `send-sms` (`api/src/gateway/queue/*`).

## Response / error conventions (keep contracts stable)

- Controllers usually return `{ data }` (don't remove the wrapper unless asked).
- Many gateway errors include `{ success: false, error: string }` in the body.
- Gateway routes often keep both old + new paths (array of route strings) for backwards compatibility.

## Testing notes

- Unit tests are colocated under `api/src/**` and end with `.spec.ts` (Jest `rootDir` is `src`).
- `api/src/gateway/gateway.service.spec.ts` already mocks `firebase-admin` + Mongoose models; follow that pattern.

## Don'ts

- Don't edit `api/dist/` or `api/node_modules/` (generated).
- Don't change route names, response shapes, or legacy payload fields unless the task explicitly calls for it.
