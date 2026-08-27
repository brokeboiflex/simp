# Anytech Sender - web prototype

A browser-based preview of the Android app, built for fast iteration on
the phone-side layout and styling. The Android app stays the canonical
phone implementation; this is a design tool, not a shipping client.

## Why

Browsers cannot send real SMS or receive real FCM. But they can render
UI and talk HTTP. This prototype:

- Mirrors Android app state through the same SharedPreferences key names,
  backed by `localStorage`.
- Talks the same REST endpoints the Android app hits, with the same
  headers and request bodies as documented in [`/spec`](../spec/).
- Uses a setup stepper for first-run state and one main utility sheet for
  endpoint, registration, permissions, gateway, and SIM controls.

## Run It

```bash
cd web
bun install
bun dev
```

Open [http://localhost:5173](http://localhost:5173).

In another terminal, run the backend:

```bash
cd sdk/bun
bun example/server.ts
```

The web prototype's `server.ts` proxies `/gateway/*` and `/health` to
`http://localhost:3000` so you do not need to enable CORS on the
backend. Override with `BACKEND_URL=http://host:port bun dev`.

The page renders even with no backend running. Backend calls only happen
when you use the connect/update controls.

For local browser testing through the dev proxy, set the backend URL to:

```text
http://localhost:5173/
```

The Android emulator default remains:

```text
http://10.0.2.2:3000/api/v1/sender/
```

## Mapping To The Android App

| Web module | Android file | Role |
|---|---|---|
| `src/constants.ts` | `AppConstants.java` | SharedPreferences keys, default URL, permission list |
| `src/storage.ts` | `helpers/SharedPreferenceHelper.java` | K/V store with the same key names |
| `src/api.ts` | `ApiManager.java` | HTTP client; resolves base URL from prefs |
| `src/types.ts` | `dtos/*.java` | DTO shapes |
| `src/views/setup.ts` | First-run setup flow | Permissions, server URL, registration |
| `src/views/main.ts` | `activities/MainActivity.java` plus runtime controls | Main utility sheet |
| `src/router.ts` | App entry coordinator | Setup when incomplete, main sheet otherwise |
| `src/styles.css` | `res/values/colors.xml` plus `themes.xml` | Visual system and layout |

## What's Intentionally Not Here

- Real FCM: the Android app listens to FCM in production. The web
  prototype does not have an FCM listener.
- Real SMS sending: browsers cannot dispatch SMS through a SIM, so the
  registration/update flow stops at the HTTP call.
- QR scanning: this prototype does not open the camera.
- Foreground services, broadcast receivers, sticky notifications:
  Android-system-specific behavior is represented as local state only.

## Translating Back To Android

1. State: copy the key/value writes verbatim; `storage.ts` uses the same
   names as `SharedPreferenceHelper`.
2. API calls: `api.ts` mirrors `ApiManager.getApiService(...)` and the
   Retrofit annotations in `GatewayApiService.java`.
3. Layout: use `views/setup.ts` for the setup flow and `views/main.ts`
   for the main utility sheet structure.
4. Colors: port the relevant CSS variables back to Android resources.

The web prototype is a sketchpad; the Android app is the spec.
