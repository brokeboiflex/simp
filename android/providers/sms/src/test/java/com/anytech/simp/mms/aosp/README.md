# AOSP MMS PDU parser (test oracle)

Copied from AOSP `platform/packages/apps/Messaging`, `src/com/android/messaging/mmslib/`
(`refs/heads/main`, fetched 2026-11-10), Apache License 2.0; each file keeps its
original license header. Used only by unit tests, to decode PDUs that SIMP's own
encoder writes. Not shipped in any APK.

Changes made by SIMP: the package is `com.anytech.simp.mms.aosp`; imports of the
original package were removed; `android.util.SparseArray` is replaced by the local
`SparseArray` (the JVM unit-test stub of the Android class stores nothing);
`androidx.collection.SimpleArrayMap` is replaced by `java.util.HashMap`; and the
three `ContentType` constants the parser uses are in the local `ContentType`.
