`:providers:data` combines permissive upstream components exposed through
`:privileged` with lean, zero-bloat provider repositories:

- **Filesystem (`com.github.topjohnwu.libsu:nio:6.0.0`, Apache-2.0)** from
  https://github.com/topjohnwu/libsu at
  `8c3e80ffe466b89ff875471e542d77e6a1b480c5`: uses
  `FileSystemManager.getRemote(broker.fileSystemService)` under `uid 2000`
  (`com.android.shell`) when `PrivilegedBroker` is connected and
  `FileSystemManager.getLocal()` otherwise, wrapped by `DataSecurityGuard`
  enforcing lexical + canonical/symlink isolation of SIMP's own private app data
  directories, protected root deletion guards, non-following recursive directory
  deletion, and post-close pipe-flush length verification on `RemoteFile`
  writes.
- **Background Clipboard & Streaming `PackageInstaller`** via `:privileged`
  (`ShellClipboardBridge` adapted from `Genymobile/scrcpy` `v3.3.3` at
  `e5e58b1b307d92cbe3432431a9e22cd648f8d4d1`, Apache-2.0; and
  `PrivilegedPackageInstaller` adapted from `RikkaApps/Shizuku-API` at
  `5ab1d6f844ca6d24fff691bdaa3bc44c308ce1ca`, MIT). See
  `android/privileged/src/main/java/com/anytech/simp/privileged/vendor/README.md`
  and `assets/licenses/{libsu.txt,scrcpy-clipboard.txt,shizuku-api.txt}`.
- **Contacts (`DataContactsRepository`)**: after inspecting
  `vestrel00/contacts-android:0.3.2` (`383594d2708296f2fbc6ea1f10b117d3acd1f46a`,
  Apache-2.0 — 222 classes compiled to Java 17 classfile version 61.0 and
  referencing `GET_ACCOUNTS` for account operations), SIMP implements a direct
  Java-8-compatible `ContactsContract` repository (`PhoneLookup.CONTENT_FILTER_URI`
  + chunked single-pass `Data.CONTENT_URI` batch loading + atomic
  `ContentResolver.applyBatch` create/update replacing `StructuredName` cleanly
  without requiring `GET_ACCOUNTS`), keeping APK size minimal and deterministic
  JVM unit tests dependency-free.
