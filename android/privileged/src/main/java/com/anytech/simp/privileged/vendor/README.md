Wireless-ADB protocol framing, mDNS discovery, pairing UX, settings navigation,
and Wi-Fi-aware reboot auto-start are adapted from:

- https://github.com/RikkaApps/Shizuku at `b844bc491f1790c72328e1a8e5b2349f8978f0ea` (Apache-2.0)
- https://github.com/thedjchi/Shizuku at `15ade0e40042dc72f0e502d50b4cb16e3a19095e` (Apache-2.0)

SPAKE2 Curve25519 key agreement (`adb/Spake25519.kt`) is ported to pure JVM
Kotlin from:

- https://github.com/google/boringssl (`crypto/curve25519/spake25519.cc` and
  `crypto/curve25519/spake25519_test.cc`) at
  `f825229291043d674fffa6bad2086ebdc2a0b936` (Apache-2.0)

What was replaced and hardened over upstream:

- Zero NDK / CMake / native `.so` binaries: `adb_pairing.cpp`'s BoringSSL JNI
  wrapper is replaced with pure-JVM `Spake25519` (exact BoringSSL `M`/`N`
  points, 8-cofactor ephemeral scalar shift, sequential `l`/`2l`/`4l` password
  scalar cofactor-clearing hack, canonical `y < p` / `-0` / curve / small-order
  point checks, and length-prefixed SHA-512 transcript) plus `AdbPairingCrypto`
  (`HKDF-SHA256` + `AES-128-GCM` 12-byte little-endian sequence counter IV).
- Public `SSLSockets.exportKeyingMaterial` on Android 12+ (`API 31+`) with an
  API 30-only Conscrypt fallback for Android 11 Wireless-ADB pairing.
- Zero BouncyCastle (`bcpkix` / `bcprov`) dependency: `AdbKey` generates minimal
  RFC 5280 ASN.1 DER X.509v3 self-signed RSA-2048 certificates directly using
  `java.security.Signature` (`SHA256withRSA`) and `CertificateFactory`.
- Fixed upstream `AdbClient` socket leak (`val socket = Socket()` shadowing
  `this.socket` so `close()` never closed plain or failed sockets), fixed the
  unreachable `message.command != A_AUTH && message.arg0 != ADB_AUTH_TOKEN`
  short-circuit bug, added bounded connect/read timeouts, and capped frame
  payload lengths.
- Fixed upstream `AdbMdns` race where `stop()` before `onDiscoveryStarted`
  leaked `NsdManager` discovery sessions, guarded nullable
  `NetworkInterface.getNetworkInterfaces()`, and normalized IPv6 scope suffixes.
- Fixed upstream `AdbPairingService` key collision (`remoteInputResultKey` and
  `portKey` were both `"paring_code"`), switched to Android 14+
  `FOREGROUND_SERVICE_TYPE_SHORT_SERVICE` (no special-use FGS permission), and
  added an in-app manual port + pairing-code fallback.
- Fixed upstream `SettingsPage` missing `return` and case-sensitive
  `Build.BRAND` check on Xiaomi / Redmi / POCO devices.
- Replaced Shizuku's full multi-tenant manager server with `SimpBrokerMain` +
  `PrivilegedBroker`: a private `uid 2000` daemon authenticated to
  `${applicationId}.privileged` via `INTERACT_ACROSS_USERS_FULL`, `uid 2000`/`0`
  verification, a 256-bit `SecureRandom` launch token (`MessageDigest.isEqual`),
  and strict `Binder.getCallingUid() == ownerUid` checks on every IPC method.

Phase 5 (`data` scope) `uid 2000` filesystem, clipboard, and streaming package
installer extensions reuse and harden:

- `com.github.topjohnwu.libsu:nio:6.0.0` from
  https://github.com/topjohnwu/libsu (`nio/`) at
  `8c3e80ffe466b89ff875471e542d77e6a1b480c5` (Apache-2.0): exports a
  caller-gated `FileSystemManager.getService()` Binder in `PrivilegedBroker`
  paired with strict lexical and canonical/symlink self-directory isolation in
  `:providers:data`.
- `ShellClipboardBridge` adapted from
  https://github.com/Genymobile/scrcpy (`server/.../FakeContext.java` and
  `server/.../wrappers/ClipboardManager.java`) at `v3.3.3`
  `e5e58b1b307d92cbe3432431a9e22cd648f8d4d1` (Apache-2.0), extended with
  multi-user `ownerUserId` attribution, Samsung `semclipboard` context wrapping,
  MIME-type extraction, and Android 7–16 `IClipboard` multi-overload reflection
  fallback.
- `PrivilegedPackageInstaller` (`PackageInstaller` / `IPackageInstallerSession`
  constructor reflection and synchronous `IIntentSender` status receiver) adapted
  from https://github.com/RikkaApps/Shizuku-API
  (`demo/.../util/PackageInstallerUtils.java`, `IIntentSenderAdaptor.java`,
  `IntentSenderUtils.java`) at `5ab1d6f844ca6d24fff691bdaa3bc44c308ce1ca` (MIT):
  replaces `compileOnly` hidden-API stubs with a version-agnostic `Binder` +
  dynamic `IIntentSender` proxy (eliminating `AbstractMethodError` across OEM
  `IIntentSender.send` overloads), stages APK bytes through a private `0700`
  `O_NOFOLLOW` temp file under `/data/local/tmp/simp-pkg-<ownerUid>` under
  `uid 2000` (avoiding AOSP `shell.te`'s SELinux `{ read }` denial on
  `apk_tmp_file` `session.openRead("base.apk")`, while retaining zero-copy
  `session.openRead` when running as `uid 0` on API 27+), verifies reliable-pipe
  `checkError()` immediately after EOF before `fsync`/`commit`, performs
  authoritative ZIP Central-Directory binary `AndroidManifest.xml` inspection
  via seekable `FileChannel` to reject decoy-LFH and SIMP self-package
  (`ownerPackageName`) installs prior to commit, and guarantees
  `session.abandon()` on any abort or failure.

The Apache-2.0 and MIT license notices are bundled in APKs containing
`:privileged` at `assets/licenses/shizuku.txt`, `assets/licenses/boringssl.txt`,
`assets/licenses/libsu.txt`, `assets/licenses/scrcpy-clipboard.txt`, and
`assets/licenses/shizuku-api.txt`.
