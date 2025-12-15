# Agent operating guide (to move fast)

This repo contains two apps:

- `api/` - NestJS + MongoDB backend (REST API, billing, queue, webhooks, Firebase Admin / FCM)
- `android/` - Android (Java) app that registers a device and sends/receives SMS on-device

Scoped guides (read when working in those folders):

- `api/AGENTS.md`
- `android/AGENTS.md`

## Quick commands

### Backend (`api/`)

- Install deps: `pnpm -C api install`
- Dev server: `pnpm -C api start:dev`
- Format: `pnpm -C api format`
- Lint (autofix): `pnpm -C api lint`
- Unit tests: `pnpm -C api test`
- Run one test file: `pnpm -C api test -- gateway.service.spec.ts`
- E2E tests: `pnpm -C api test:e2e`

### Android (`android/`) (Windows)

From `android/`:

- Dev debug: `.\gradlew.bat assembleDevDebug`
- Prod debug: `.\gradlew.bat assembleProdDebug`
- Unit tests: `.\gradlew.bat test`

## Non-obvious repo facts (don't rediscover these)

- API base path is `/api/v1` (global prefix `api` + URI versioning) - see `api/src/main.ts`.
- Auth: `Authorization: Bearer <jwt>` OR `x-api-key: <apiKey>` (also supports `?apiKey=`) - see `api/src/auth/guards/auth.guard.ts`.
- Android Retrofit base URL already includes `/api/v1/` via `BuildConfig.API_BASE_URL` - see `android/app/build.gradle`.
- Server -> phone uses FCM **data** messages with key `smsData` containing a JSON string - see `api/src/gateway/gateway.service.ts` and `android/app/src/main/java/com/vernu/sms/services/FCMService.java`.
- Gateway routes commonly keep both legacy and new paths (camelCase + kebab-case) to avoid breaking older clients.

## End-to-end flows (source of truth)

### Device registration / enablement

1. Android registers/updates device via API key.
2. Backend persists `Device` in Mongo; sending requires:
   - `device.enabled === true`
   - a valid `device.fcmToken`

Relevant files:

- Backend: `api/src/gateway/gateway.controller.ts`, `api/src/gateway/gateway.service.ts`, `api/src/gateway/schemas/device.schema.ts`
- Android: `android/app/src/main/java/com/vernu/sms/activities/MainActivity.java`, `android/app/src/main/java/com/vernu/sms/services/FCMService.java`

### Sending an SMS (server -> phone)

1. Client calls `POST /api/v1/gateway/devices/:id/send-sms` with `{ recipients, message, simNumber? }`.
2. Backend creates `SMSBatch` + one `SMS` per recipient and sends an FCM data message to `Device.fcmToken`.
3. Payload contract (Android expects):
   - FCM data key: `smsData`
   - JSON string fields: `smsId`, `smsBatchId`, `message`, `simNumber?`, `recipients`
   - Legacy fields still included: `smsBody`, `receivers`
4. Android `FCMService` parses `smsData`, sends SMS via `SMSHelper`, then reports status back.
5. Status updates: `PATCH /api/v1/gateway/devices/:id/sms-status` updates `SMS.status`/timestamps and may update `SMSBatch.status`.

Relevant files:

- Backend: `api/src/gateway/gateway.service.ts` (`sendSMS`, `sendBulkSMS`, `updateSMSStatus`)
- Android: `android/app/src/main/java/com/vernu/sms/services/FCMService.java`, `android/app/src/main/java/com/vernu/sms/helpers/SMSHelper.java`, `android/app/src/main/java/com/vernu/sms/receivers/SMSStatusReceiver.java`

### Receiving an SMS (phone -> server)

1. Android `SMSBroadcastReceiver` captures inbound SMS and enqueues `SMSReceivedWorker`.
2. Backend stores an `SMS` with `type=RECEIVED` and triggers webhook delivery.

Relevant files:

- Backend: `api/src/gateway/gateway.service.ts` (`receiveSMS`)
- Android: `android/app/src/main/java/com/vernu/sms/receivers/SMSBroadcastReceiver.java`, `android/app/src/main/java/com/vernu/sms/workers/SMSReceivedWorker.java`

## Code conventions (speed + consistency)

- Do not edit generated artifacts: `api/dist/`, `api/node_modules/`, `android/.gradle/`, `android/**/build/`, `android/app/release/`.
- Backend formatting is Prettier-driven (single quotes, no semicolons): after TS edits, prefer `pnpm -C api format`.
- Keep diffs tight: avoid drive-by refactors/reformatting outside the requested change.

## Debugging shortcuts

- Send request succeeds but phone does nothing: verify `Device.enabled`, `Device.fcmToken`, and Firebase Admin env vars in `api/.env`.
- Status never updates: check Android `SMSStatusReceiver` + WorkManager (`SMSStatusUpdateWorker`), and that deviceId/apiKey are stored.
- Received SMS not arriving: ensure Receive SMS is enabled in-app and permissions are granted.

## Docker note

`docker-compose.yaml` can bring up MongoDB/Redis + the API, but it references a `web/` service which may be missing in this checkout.
