# Android app agent notes

This guide applies to everything under `android/`.

## Fast loop (Windows)

From `android/`:

- Dev debug: `.\gradlew.bat assembleDevDebug`
- Prod debug: `.\gradlew.bat assembleProdDebug`
- Unit tests: `.\gradlew.bat test`

## Base URL / environments

- Retrofit uses `BuildConfig.API_BASE_URL` (see `android/app/build.gradle` product flavors).
- The base URL already includes `/api/v1/`, so Retrofit paths look like `gateway/devices/...`.

## Critical flows (where to look first)

- Incoming send command (FCM): `android/app/src/main/java/com/anytech/simp/services/FCMService.java`
  - Expects FCM data key `smsData` containing JSON parsed into `SMSPayload`.
  - Supports `simNumber` (1-based) and validates it against available SIM slots.
- Sending SMS + error reporting: `android/app/src/main/java/com/anytech/simp/helpers/SMSHelper.java`
- Status updates: `android/app/src/main/java/com/anytech/simp/receivers/SMSStatusReceiver.java` -> `android/app/src/main/java/com/anytech/simp/workers/SMSStatusUpdateWorker.java`
- Receiving SMS: `android/app/src/main/java/com/anytech/simp/receivers/SMSBroadcastReceiver.java` -> `android/app/src/main/java/com/anytech/simp/workers/SMSReceivedWorker.java`
- Retrofit API interface: `android/app/src/main/java/com/anytech/simp/services/GatewayApiService.java` (routes + `x-api-key`)

## Permissions + settings

- Required runtime permissions: `android/core/src/main/java/com/anytech/simp/AppConstants.java` (`SEND_SMS`, `RECEIVE_SMS`, `RECEIVE_MMS`, `READ_SMS`, `READ_PHONE_STATE`).
- Receive SMS is gated by SharedPreferences (`SHARED_PREFS_RECEIVE_SMS_ENABLED_KEY`).
- DeviceId + API key are stored in SharedPreferences (keys in `AppConstants`).

## Firebase config files

- `google-services.json` is intentionally not committed; it's ignored for:
  - `android/app/src/dev/google-services.json`
  - `android/app/src/prod/google-services.json`
  - `android/app/google-services.json`

## UI editing

- Layouts: `android/app/src/main/res/layout/*` (e.g. `activity_main.xml`).
- Wire-up: `android/app/src/main/java/com/anytech/simp/activities/MainActivity.java` (IDs must match layout).
- Setup checklists (main screen, voice setup) use core's `SetupStep` row; the app theme supplies
  its `simpStepOpen`/`simpStepDone` indicators. Setup codes are parsed by core's `SetupLink`
  (`spec/core/transport.md`, "Setup link").
- Provider screens (voice setup) can't see app resources. Their layouts use the `simp*` theme
  attributes from `android/core/src/main/res/values/attrs.xml`, which the app theme fills, plus
  the theme's default widget styles.
