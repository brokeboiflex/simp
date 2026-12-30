# Session Handoff — SIMP Phases 0–6 & Bundled Wireless-ADB Privileged Broker

*Updated: 2026-12-27*

## 1. Current Repository & Release State

- **Versions**: `@brokeboiflex/simp` `0.4.0` (`sdk/js/`), `simp-sdk` `0.4.0` (`sdk/python/`), `github.com/brokeboiflex/simp/sdk/go` (`sdk/go/`), `@anytech/simp-cli` `0.3.0` (`cli/`), `@anytech/simp-mcp` `0.3.0` (`simp-mcp/`), OpenAPI spec `0.4.0` (`spec/openapi.yaml`), Android `1.3.0` (`versionCode 4`).
- **Completed & live-accepted scope**: All **7 capability modules** (`sms`, `voice`, `notifications`, `signals`, `ui`, `screen`, `data`), **42 command types**, **6 event types** (`voice.call`, `voice.health`, `notifications.posted`, `notifications.removed`, `signals.status`, `screen.session`), **66 unified CLI/MCP commands** (`cli/src/commands.ts`), the **bundled Wireless-ADB `uid 2000` privileged broker** (`android/privileged/`, including 4-step readiness checklist, `AdbMdns` stale-port discovery-bounce recovery, and hands-free `adb reboot` + `MY_PACKAGE_REPLACED` auto-start without external Shizuku), and **Phase 6 multi-language SDKs** (`sdk/js/`, `sdk/python/`, `sdk/go/`) with live cross-SDK wire and handset interoperability. See `docs/validation.md` for full evidence and the tested boundary.

---

## 2. Key Architectural Decisions & File Map (Do Not Re-Discover)

### A. Bundled Wireless-ADB Privileged Broker (`android/privileged/`)
- **Why**: Closes sleeping-screen wake (`ui.global { action: "wake" }`), anti-accessibility app detection (`ui.service { enabled: false | true }`), games/Canvas/Flutter screen & input control (`screen`), background clipboard & silent APK/shell-file management (`data`), and MediaTek Shizuku 13.6.0 `LoadedApk.makeApplicationInner` crashes (`voice`) in **one single APK** without requiring `Shizuku.apk`, a PC/USB cable, or root. External Shizuku v13+ remains an automatic fallback.
- **Zero-NDK, Zero-BouncyCastle Crypto & ADB Client**:
  - `adb/Spake25519.kt` — Pure-JVM Twisted Edwards Curve25519 port of Google BoringSSL's `Apache-2.0` `crypto/curve25519/spake25519.cc` (`M`/`N` points, 8-cofactor ephemeral shift, sequential `l`/`2l`/`4l` password-scalar cofactor hack, canonical/small-order point validation, length-prefixed SHA-512 transcript).
  - `adb/X509SelfSignedCert.kt` & `adb/AdbKey.kt` — Pure-JVM DER X.509v3 RSA-2048 self-signer (eliminates ~6 MB BouncyCastle) + `AndroidKeyStore` AES-256-GCM encrypted key storage + 524-byte ADB `RSAPublicKey` struct + `NONEwithRSA` DigestInfo SHA-1 `A_AUTH` signing.
  - `adb/AdbPairingClient.kt`, `adb/AdbPairingCrypto.kt`, `adb/AdbClient.kt`, `adb/AdbMdns.kt` — Uses Android 11+/12+ public `SSLSockets.exportKeyingMaterial` (with API 30 Conscrypt fallback), fixes upstream Shizuku `AdbClient` socket-shadowing leak & `A_AUTH` short-circuit bug, and adds `SerialResolveQueue` (`FAILURE_ALREADY_ACTIVE` retry on API 30–33), IPv6 link-local scope preservation, and passive `EADDRINUSE` port checks (avoiding burning `adbd`'s `kMaxPairingAttempts = 20`).
- **Private `uid 2000` Daemon & Reboot Auto-Starter**:
  - `SimpBrokerMain.java`, `PrivilegedBroker.java`, `ShellAttribution.java`, `PrivilegedBinderProvider.kt`, `PrivilegedRuntime.kt` — Launched via `app_process` with `trap '' HUP`, `cd /`, `setsid`/`nohup`, and `Os.setsid()`/`chdir("/")`. Authenticated via `INTERACT_ACROSS_USERS_FULL` + `uid in {2000, 0}` + constant-time 256-bit launch token + SHA-256 APK fingerprint (`sourceDir|lastUpdateTime|longVersionCode`, superseding old daemons on `MY_PACKAGE_REPLACED`), plus `Binder.getCallingUid() == ownerUid` on every RPC and multi-user `ownerUserId = ownerUid / 100_000`.
  - `PrivilegedSetupActivity.kt`, `PrivilegedSetupChecklist.kt` & `WirelessAdbPairingService.kt` — Self-confirming 4-step Auto-start checklist with top status-dot verdict card (`Ready · Auto-start after reboot armed`), `X of 4 steps complete` counter, `"Verified: …"` step confirmations, `com.miui.securitycenter` MIUI/HyperOS vs Xiaomi Android Go / AOSP detection (+ `"I enabled it · Continue"` escape hatch), Android 14+ `shortService` `RemoteInput` 6-digit notification pairing, manual port+code fallback, and automatic `WRITE_SECURE_SETTINGS` + `ACCESS_RESTRICTED_SETTINGS` + `adb_allowed_connection_time=0` self-grants. All 9 internal settings/setup activities across modules also carry `src/debug/AndroidManifest.xml` overlays (`android:exported="true" android:permission="android.permission.DUMP"`) for automated UI testability while remaining `exported="false"` in `release`.
  - `PrivilegedBootReceiver.kt` & `PrivilegedAutoStarter.kt` — OS-anchored `JobScheduler` (`JOB_ID = 0x53494D50`, isolated from `WorkManager`'s `0..1_000_000` range in `SMSGatewayApplication.java`), attempts Wireless-ADB startup on `TRANSPORT_WIFI` even while Swipe/keyguard-locked on trusted Wi-Fi, defers with capped exponential backoff (`1m -> 5m -> 15m -> 60m`, max 5) + `ACTION_USER_PRESENT` when locked on untrusted Wi-Fi, pre-registers an `adb_wifi_enabled` `ContentObserver`, and crash-safely restores `adb_wifi_enabled = 0` once bound.

### B. Phase 3 — UI Automation (`spec/modules/ui/README.md`, `android/providers/ui/`)
- Hybrid `AccessibilityService` snapshot/action engine combining Maestro's `ui_schema`, `isShowingHintText`, and `WebView` visibility semantics with `8crsk/openclaw-android`'s (`MIT`) z-ordered window `OcclusionCalculator.kt`, `snapshotId + nodeId` cache (`SnapshotCache.kt`), password redaction & selector-oracle blocking, SIMP self-window exclusion, headless API 30+ `takeScreenshot` (`ScreenshotEncoder.kt`), `simp-mcp` `ImageContent` split (`simp-mcp/src/server.ts`), `ui.global { action: "wake" }`, and consented stealth toggle `ui.service { enabled }`.

### C. Phase 4 — Live Screen Capture & Input (`spec/modules/screen/README.md`, `android/providers/screen/`, `sdk/js/screen/`, `sdk/python/src/simp/screen.py`, `sdk/go/screen/`)
- Embeds unmodified official `scrcpy-server-v3.3.3.jar` (`90,164` bytes, SHA-256 `7e70323ba7f259649dd4acce97ac4fefbae8102b2c6d91e2e7be613fd5354be0`) strictly inside `android/providers/screen/src/main/assets/`.
- `ScrcpyLauncher.java` verifies SHA-256 in memory, stages into `0700` `/data/local/tmp/simp-scrcpy-<ownerUid>` (`O_NOFOLLOW`, `0400`, atomic rename + re-verify), binds abstract `LocalServerSocket("scrcpy_" + scidHex)`, accepts 1 (`control=false`) or 2 (`control=true`) sockets, bridges via `ParcelFileDescriptor.createSocketPair()`, and links `clientDeathToken`.
- `ScreenEngine.kt` and all three SDK gateways (`sdk/js`, `sdk/python`, `sdk/go`) multiplex `0x01` video and `0x02` control/device messages over `GET /devices/{id}/screen/{sessionId}` (`2 MiB` frame cap, `4 MiB` backpressure cap, `5 s` soft-stall teardown, `<= 2` concurrent sessions/device, per-device `control: false` policy isolation).
- `@brokeboiflex/simp/screen` (`sdk/js/screen/index.ts`), `simp.screen` (`sdk/python/src/simp/screen.py`), and `sdk/go/screen` (`sdk/go/screen/screen.go`) provide full bidirectional `scrcpy-server-v3.3.3` video demuxing and control/device-message codecs.

### D. Phase 5 — Device Data & App Management (`spec/modules/data/README.md`, `android/providers/data/`)
- **Ephemeral Paired HTTP Stream Pipe** (`GET|PUT /devices/{id}/streams/{streamId}` across `sdk/js`, `sdk/python`, and `sdk/go`): pull-driven backpressure forwarding up to `512 MiB` with zero DB/Firestore persistence, role/method symmetry, per-device `O(1)` `burnedStreams` head-sweep, `dataAuthEpoch` revocation race guard, `ensurePutEofDrain()` for Android `OkHttp` `FixedLengthSource` early byte-`N` closes, and mid-stream truncation propagation.
- **Tiered Android Provider (`:providers:data` + `:privileged`)**:
  - Contacts: direct Java-8 `ContactsContract` repository (`DataContactsRepository.kt`, avoiding `contacts-android`'s 222 Java-17 classes and `GET_ACCOUNTS`).
  - Clipboard: foreground `ClipboardManager` + adapted `scrcpy` v3.3.3 `ShellClipboardBridge.java` (`item.getText()` only — never dereferences untrusted `content://` URIs under `uid 2000`).
  - Files: `com.github.topjohnwu.libsu:nio:6.0.0` (scoped JitPack) + owner-gated `IPrivilegedBroker.truncateFile` (avoiding `libsu`'s root-only `RemoteFileChannel` FIFO `EACCES` under `uid 2000`) + `DataSecurityGuard.kt` (blocks SIMP private dirs lexically and via ancestor/canonical symlinks; non-following recursive delete; protected root delete rejection).
  - Apps: `PackageManager` (`list`, `launch`) + `PrivilegedPackageInstaller.java` & `ApkManifestInspector.java` (reliable-pipe `closeWithError`-before-`close` ordering + private `0700` `O_NOFOLLOW` `/data/local/tmp/simp-pkg-<ownerUid>` staging under `uid 2000` avoiding AOSP `shell.te`'s SELinux `{ read }` denial on `apk_tmp_file` `session.openRead("base.apk")`, with `FileChannel` ZIP Central-Directory `AndroidManifest.xml` inspection blocking decoy-LFH/self-package installs).

### E. Phase 6 — Multi-Language SDKs (`sdk/js/`, `sdk/python/`, `sdk/go/`)
- Full backend gateways, storage contracts + PostgreSQL adapters (`drizzle`, `psycopg`, `pgx/v5`), typed admin/device clients, and `scrcpy` screen clients across TypeScript (`sdk/js`), Python (`sdk/python`), and Go (`sdk/go`).
- Verified across the automated suite (`231` TS tests + `28` live Firestore-emulator `simp-mcp` tests, `141` Python tests including live PostgreSQL 16, all `5` Go packages with `go test -race` including live PostgreSQL 16, and `341` Android JVM unit tests + `0` `lintDebug` errors across all 10 Android modules), including the 3×3 cross-SDK interoperability suite in `server/tests/cross-sdk-interop.test.ts`, two-gateway rolling-restart & TCP/DB fault-injection hardening, and live 5-host (`Bun`, packed `Node`, `Firestore`, `Python`, `Go`) production-readiness verification.

---

## 3. Environment & Verification Commands (macOS Host)

```bash
# 1. Spec OpenAPI lint, TypeScript codegen, and JS SDK ESM/CJS build
(cd sdk/js && bun run lint:spec && bun run gen:types && bun run build)

# 2. Full TypeScript workspace typecheck & Bun tests (incl. 3x3 cross-SDK interop)
#    Set SIMP_REQUIRE_ALL_SDKS=1 to fail instead of skipping if uv or go is missing.
bun run typecheck && bun test

# 3. Python SDK typecheck & tests (set SIMP_TEST_DATABASE_URL for live PostgreSQL adapter tests)
make test-python

# 4. Go SDK vet & uncached race tests (set SIMP_TEST_DATABASE_URL for live PostgreSQL adapter tests)
make test-go

# 5. All backend/SDK checks together
make test-all

# 6. Full 7-feature Android build, all 10 JVM unit-test suites, and all 10 module lint suites
(cd android && \
  ANDROID_HOME="$HOME/Library/Android/sdk" JAVA_HOME=/opt/homebrew/opt/openjdk@17 \
  ./gradlew :app:assembleDevDebug :app:testDevDebugUnitTest :core:testDebugUnitTest \
  :privileged:testDebugUnitTest :providers:sms:testDebugUnitTest :providers:voice:testDebugUnitTest \
  :providers:notifications:testDebugUnitTest :providers:signals:testDebugUnitTest \
  :providers:ui:testDebugUnitTest :providers:screen:testDebugUnitTest :providers:data:testDebugUnitTest \
  :app:lintDevDebug :core:lintDebug :privileged:lintDebug :providers:sms:lintDebug \
  :providers:voice:lintDebug :providers:notifications:lintDebug :providers:signals:lintDebug \
  :providers:ui:lintDebug :providers:screen:lintDebug :providers:data:lintDebug --console=plain)

# 7. Branded / feature-trimmed APK build verification
ANDROID_HOME="$HOME/Library/Android/sdk" JAVA_HOME=/opt/homebrew/opt/openjdk@17 \
  tools/make-apk.sh --brand simp --features sms
```

- **ADB binary**: `$HOME/Library/Android/sdk/platform-tools/adb`
- **Reference test handset**: `Xiaomi 23129RN51X` (Android 14 / API 34, HyperOS; single-SIM).

---

## 4. Known Unverified Boundaries & Optional Future Work

Phases 0–6 and the bundled Wireless-ADB `uid 2000` broker are complete and live-accepted on one single-SIM Android 14 handset (`docs/validation.md`). Remaining unverified boundaries and strictly optional future work:

1. **Additional Hardware / OEM Verification**:
   - Dual-active-SIM routing (`simNumber: 1` vs `simNumber: 2` under live carrier delivery) and multi-OEM Android 11–15 / Stock Pixel / Samsung One UI images remain unverified beyond the single tested `Xiaomi 23129RN51X` (Android 14 / HyperOS) handset.
   - Always honor `AGENTS.md`: never silently grant Accessibility, Shizuku, Wireless-ADB, Contacts, Storage, or Dialer role via `adb` — perform or prompt explicit local consent on the phone.
2. **Deferred Protocol / Optional Consumers**:
   - Protobuf / gRPC transport remains deliberately deferred per `spec/evaluations/protobuf.md`.
   - Optional browser WebCodecs / TinyH264 live viewer example consuming `@brokeboiflex/simp/screen`.
3. **Unified Bottom-Navbar Phone, SMS & Contacts UI (`MainActivity`, `:providers:voice`, `:providers:sms`) — implemented 2026-12-30**:
   - Redesigned `MainActivity` around a persistent compact top status bar + pinned requires-attention strip (`SetupAlerts`) and a feature-driven bottom navbar (`Calls`, `Messages`, `Contacts`, `Settings`; automatically omits uncompiled tabs and hides the bar in Settings-only builds such as `-PsimpFeatures=ui`).
   - Moved gateway switches, capability provider rows (`GatewayRuntime.attachSettings(activity, container)`), and connection settings (`Server`, `Device ID`, `Scan new setup code`) into the unified `Settings` tab while preserving first-run 3-step onboarding.
   - `:providers:voice` supplies `Calls` (call history with filters, inline actions, `MissedCallReceiver`), a slide-up `Keypad` sheet (T9 matching, `tel:` routing via `VoiceDialerEntryActivity`), and the redesigned `GatewayCallActivity` (dual red/green `Decline`/`Answer` buttons, live timer, `Gateway · Raw PCM`/`SIP` badge, M3E morphing `Keypad`/`Mute`/`Speaker`/`Hold` controls, in-call DTMF, and `localAnswer()` detaching gateway ownership cleanly).
   - `:providers:sms` supplies non-default `Messages` (no `ROLE_SMS`, reads SMS & MMS threads/parts via `content://mms-sms/conversations?simple=true` + `content://mms/part`, sends manual replies via local-only `LocalSmsSender` without backend `sms-status` PATCHes).
   - `:app` supplies opt-in `Contacts` (`READ_CONTACTS` over Android's shared `ContactsContract` with Favorites, A–Z grouped containers, 1-tap Call/Message gated by compiled features, and `+` delegating to `ContactsContract.Intents.Insert.ACTION`).
   - Verified on `Xiaomi 23129RN51X` (Android 14) in both dark and light DayNight themes, across all 10 Android module unit-test + lint suites (0 errors), and trimmed `-PsimpFeatures=sms` / `-PsimpFeatures=ui` builds. Live carrier active-call audio controls and live manual SMS send remain to be exercised during a real carrier call/SMS.

---

## 5. Working Agreements Carried Forward

- **Spec first**: Any protocol change edits `spec/` first, then runs `cd sdk/js && bun run lint:spec && bun run gen:types`, then ports to `sdk/js/`, `sdk/python/`, `sdk/go/`, `cli/src/commands.ts` (single CLI + `simp-mcp` command table), and `android/`.
- **Quality-first Gauntlet Loop**: Inspect upstream permissive (`Apache-2.0` / `MIT`) solutions first, document any vendored/adapted code with `vendor/<name>/README.md` commit SHAs + `assets/licenses/<name>.txt`, keep diffs tight, and verify every piece with a **Builder → Fresh-Context Critic** loop.
- **Visual work**: Always inspect real reference screenshots before building/editing UI, and capture + visually inspect actual rendered screenshots on hardware afterward.
