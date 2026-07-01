# Anytech Sender — web prototype

A browser-based preview of the Android app, built for **fast iteration on
the phone-side layout and styling**. The Android app stays the canonical
phone implementation; this is a design tool, not a shipping client.

## Why

Browsers can't send real SMS or receive real FCM. But they can render UI
and talk HTTP. So this prototype:

- **Mirrors the Android layout 1:1** — same header, same cards, same
  switches, same settings screen. The CSS in `src/styles.css` is
  derived directly from `android/app/src/main/res/values/{colors.xml,
  themes.xml}`.
- **Talks the same REST endpoints** the Android app hits, with the
  same headers and request bodies as documented in [`/spec`](../spec/).
  The "Connect" / "Update" button calls `POST /devices` and
  `PATCH /devices/:id` exactly like `ApiManager` does on Android.
- **Stores device state in `localStorage`** under the same key names as
  the Android app's SharedPreferences. A dump from one is readable by
  the other.

## Run it

```bash
cd web
bun install
bun dev          # http://localhost:5173
```

In another terminal, run the backend:

```bash
cd sdk/bun
bun example/server.ts     # http://localhost:3000
```

The web prototype's `server.ts` proxies `/gateway/*` and `/health` to
`http://localhost:3000` so you don't need to enable CORS on the
backend. Override with `BACKEND_URL=http://host:port bun dev`. The page
**renders even with no backend running** — the proxy returns a clear
502 explaining what to start, but the UI itself is fully usable for
layout review.

Open the app, tap the gear icon, set the base URL. The default is
`http://10.0.2.2:3000/api/v1/sender/` (the same default the Android
app uses on the emulator → host loopback). When you're running the dev
server locally and want to use its own proxy, set it to
`http://localhost:5173/` — the proxy strips the prefix and forwards
the rest to the backend.

## Mapping to the Android app

| Web module | Android file | Role |
|---|---|---|
| `src/constants.ts` | `AppConstants.java` | SharedPreferences keys, default URL, permission list |
| `src/storage.ts` | `helpers/SharedPreferenceHelper.java` | K/V store; same key names |
| `src/api.ts` | `ApiManager.java` | HTTP client; resolves base URL from prefs |
| `src/types.ts` | `dtos/*.java` | DTO shapes |
| `src/views/main.ts` | `activities/MainActivity.java` + `res/layout/activity_main.xml` | Main screen — same cards, same order |
| `src/views/settings.ts` | `activities/SettingsActivity.java` + `res/layout/activity_settings.xml` | Settings screen — API base URL editor |
| `src/router.ts` | Android `Intent` navigation | `#/` ↔ Main, `#/settings` ↔ Settings |
| `src/styles.css` | `res/values/colors.xml` + `themes.xml` | Colors, card styles, spacing |

## What's intentionally not here

- **Real FCM**: the Android app listens to FCM in production. The web
  prototype doesn't have an FCM listener; there's no auto-arriving SMS
  to render.
- **Real SMS sending**: browsers can't dispatch a real SMS through a
  SIM, so the registration/update flow stops at the HTTP call.
- **QR scanning**: shows a snackbar instead of opening the camera.
- **Foreground services, broadcast receivers, sticky notifications**:
  Android-system-specific; irrelevant in a browser.

## Translating back to Android

When you tweak the layout here and want the same change in Android:

1. **State** — copy the key/value writes verbatim; `storage.ts` uses
   the same names as `SharedPreferenceHelper`.
2. **API calls** — `api.ts` mirrors `ApiManager.getApiService(...)` and
   the Retrofit annotations in `GatewayApiService.java`. Method names
   match. Replace `api.foo(...)` with the equivalent Retrofit
   `apiService.foo(...)`.
3. **Layout** — `views/main.ts` is laid out card-by-card the same way
   `activity_main.xml` is. Take the section structure from the TS file
   and rebuild it as XML.
4. **Colors** — every CSS variable in `styles.css` references a value
   from `colors.xml` / `themes.xml` with a comment pointing at it.
   Tweak there and re-derive the CSS.

The web prototype is a sketchpad; the Android app is the spec.