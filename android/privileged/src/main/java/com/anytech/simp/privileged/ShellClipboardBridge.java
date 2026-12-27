package com.anytech.simp.privileged;

import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Background {@code uid 2000} ({@code com.android.shell}) clipboard reader/writer for
 * {@link PrivilegedBroker}.
 *
 * <p>Adapted from {@code Genymobile/scrcpy} {@code v3.3.3} ({@code FakeContext.java} and
 * {@code wrappers/ClipboardManager.java}, Apache-2.0), extended with multi-user
 * {@code ownerUserId} support, MIME-type inspection without dereferencing untrusted
 * {@code content://} URIs, and Android 7–16 {@code IClipboard} multi-overload reflection fallback.
 */
final class ShellClipboardBridge {
    private static final String TAG = "SIMP-ShellClip";
    static final String SHELL_PACKAGE = "com.android.shell";
    // 131,072 UTF-16 code units (~256 KiB in Binder Parcel): safely below Android's 1 MiB Binder
    // transaction buffer while strictly larger than DataClipboardRepository.MAX_JSON_ESCAPED_TEXT_BYTES
    // (96 KiB = 98,304 bytes) even for 100% 1-byte ASCII so downstream truncation detection always fires.
    static final int MAX_BINDER_TEXT_CHARS = 128 * 1024;
    static final int MAX_BINDER_MIME_TYPES = 64;
    static final int MAX_BINDER_MIME_TOTAL_CHARS = 4_096;

    static final class ClipSnapshot {
        final String text;
        final String[] mimeTypes;

        ClipSnapshot(String text, String[] mimeTypes) {
            this.text = text;
            this.mimeTypes = mimeTypes != null ? mimeTypes : new String[0];
        }
    }

    private final Context wrappedContext;
    private final int ownerUserId;
    private volatile ClipboardManager cachedManager;
    private volatile boolean managerResolved;
    private volatile IInterface cachedIClipboard;

    ShellClipboardBridge(Context shellContext, int ownerUserId) {
        this.ownerUserId = Math.max(0, ownerUserId);
        this.wrappedContext = shellContext != null ? new ShellFakeContext(shellContext, this.ownerUserId) : null;
    }

    ClipSnapshot readSnapshot() {
        ClipData clip = readPrimaryClipInternal();
        if (clip == null) {
            return new ClipSnapshot(null, new String[0]);
        }
        String[] mimes = extractMimeTypes(clip.getDescription());
        String text = null;
        if (clip.getItemCount() > 0) {
            ClipData.Item item = clip.getItemAt(0);
            if (item != null) {
                // Intentionally read item.getText() rather than coerceToText(context) so uid 2000
                // never opens a third-party ContentProvider URI placed on the clipboard.
                CharSequence cs = item.getText();
                if (cs != null) {
                    text = boundForBinderIpc(cs, MAX_BINDER_TEXT_CHARS);
                }
            }
        }
        return new ClipSnapshot(text, mimes);
    }

    /**
     * Bounds a clipboard {@link CharSequence} to at most {@code maxChars} UTF-16 code units without
     * ever splitting a surrogate pair, preventing Binder {@code TransactionTooLargeException} on
     * multi-megabyte clipboards while preserving downstream truncation detection.
     */
    static String boundForBinderIpc(CharSequence cs) {
        return boundForBinderIpc(cs, MAX_BINDER_TEXT_CHARS);
    }

    static String boundForBinderIpc(CharSequence cs, int maxChars) {
        if (cs == null) {
            return null;
        }
        if (maxChars <= 0) {
            return "";
        }
        int len = cs.length();
        if (len <= maxChars) {
            return cs.toString();
        }
        int end = maxChars;
        if (end > 0
                && Character.isHighSurrogate(cs.charAt(end - 1))
                && end < len
                && Character.isLowSurrogate(cs.charAt(end))) {
            end--;
        }
        return cs.subSequence(0, end).toString();
    }

    String getText() {
        return readSnapshot().text;
    }

    String[] getMimeTypes() {
        return readSnapshot().mimeTypes;
    }

    boolean setText(String text) {
        String safe = text != null ? text : "";
        ClipData clip = ClipData.newPlainText("simp", safe);

        // Prefer scrcpy v3.3.3's boot-jar ClipboardManager wrapper first (handles Android 7-16
        // and Samsung OneUI semclipboard natively when mContext injection succeeds).
        ClipboardManager mgr = resolveClipboardManager();
        if (mgr != null && ownerUserId == 0) {
            try {
                mgr.setPrimaryClip(clip);
                return true;
            } catch (Throwable t) {
                Log.v(TAG, "ClipboardManager.setPrimaryClip failed; trying IClipboard reflection: " + t.getMessage());
            }
        }

        if (setPrimaryClipReflective(clip)) {
            return true;
        }

        if (mgr != null && ownerUserId != 0) {
            try {
                mgr.setPrimaryClip(clip);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "Fallback ClipboardManager.setPrimaryClip failed for user " + ownerUserId, t);
            }
        }
        return false;
    }

    private ClipData readPrimaryClipInternal() {
        ClipboardManager mgr = resolveClipboardManager();
        if (mgr != null && ownerUserId == 0) {
            try {
                return mgr.getPrimaryClip();
            } catch (Throwable t) {
                Log.v(TAG, "ClipboardManager.getPrimaryClip failed; trying IClipboard reflection: " + t.getMessage());
            }
        }

        try {
            return getPrimaryClipReflective();
        } catch (Throwable t) {
            Log.v(TAG, "IClipboard.getPrimaryClip reflection failed: " + t.getMessage());
        }

        if (mgr != null && ownerUserId != 0) {
            try {
                return mgr.getPrimaryClip();
            } catch (Throwable t) {
                Log.w(TAG, "Fallback ClipboardManager.getPrimaryClip failed for user " + ownerUserId, t);
            }
        }
        return null;
    }

    static String[] extractMimeTypes(ClipDescription desc) {
        if (desc == null) {
            return new String[0];
        }
        int count = desc.getMimeTypeCount();
        if (count <= 0) {
            return new String[0];
        }
        int cappedCount = Math.min(count, MAX_BINDER_MIME_TYPES);
        List<String> out = new ArrayList<>(cappedCount);
        int totalChars = 0;
        for (int i = 0; i < count && out.size() < MAX_BINDER_MIME_TYPES; i++) {
            String mime = desc.getMimeType(i);
            if (mime == null || mime.isEmpty()) {
                continue;
            }
            if (totalChars + mime.length() > MAX_BINDER_MIME_TOTAL_CHARS) {
                break;
            }
            out.add(mime);
            totalChars += mime.length();
        }
        return out.toArray(new String[0]);
    }

    private ClipboardManager resolveClipboardManager() {
        if (managerResolved) {
            return cachedManager;
        }
        synchronized (this) {
            if (managerResolved) {
                return cachedManager;
            }
            ClipboardManager mgr = null;
            if (wrappedContext != null) {
                try {
                    mgr = (ClipboardManager) wrappedContext.getSystemService(Context.CLIPBOARD_SERVICE);
                } catch (Throwable t) {
                    Log.v(TAG, "Unable to obtain ClipboardManager from ShellFakeContext: " + t.getMessage());
                }
            }
            cachedManager = mgr;
            managerResolved = true;
            return mgr;
        }
    }

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
    private IInterface resolveIClipboard() {
        IInterface existing = cachedIClipboard;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedIClipboard != null) {
                return cachedIClipboard;
            }
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, Context.CLIPBOARD_SERVICE);
                if (binder == null) {
                    return null;
                }
                Class<?> stub = Class.forName("android.content.IClipboard$Stub");
                IInterface iface = (IInterface) stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
                cachedIClipboard = iface;
                return iface;
            } catch (Throwable t) {
                Log.w(TAG, "Unable to resolve IClipboard binder", t);
                return null;
            }
        }
    }

    private ClipData getPrimaryClipReflective() throws Exception {
        IInterface service = resolveIClipboard();
        if (service == null) {
            return null;
        }
        Class<?> cls = service.getClass();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Method m = cls.getMethod("getPrimaryClip", String.class);
            return (ClipData) m.invoke(service, SHELL_PACKAGE);
        }

        // Probe Android 10-16 + OEM overloads in most-common-first order.
        try {
            Method m = cls.getMethod("getPrimaryClip", String.class, String.class, int.class, int.class);
            return (ClipData) m.invoke(service, SHELL_PACKAGE, null, ownerUserId, 0);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            Method m = cls.getMethod("getPrimaryClip", String.class, String.class, int.class);
            return (ClipData) m.invoke(service, SHELL_PACKAGE, null, ownerUserId);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            Method m = cls.getMethod("getPrimaryClip", String.class, int.class);
            return (ClipData) m.invoke(service, SHELL_PACKAGE, ownerUserId);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            Method m = cls.getMethod("getPrimaryClip", String.class, int.class, String.class);
            return (ClipData) m.invoke(service, SHELL_PACKAGE, ownerUserId, null);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            Method m = cls.getMethod("getPrimaryClip", String.class, String.class, int.class, int.class, boolean.class);
            return (ClipData) m.invoke(service, SHELL_PACKAGE, null, ownerUserId, 0, true);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            Method m = cls.getMethod(
                    "getPrimaryClip",
                    String.class, String.class, String.class, String.class, int.class, int.class, boolean.class
            );
            return (ClipData) m.invoke(service, SHELL_PACKAGE, null, null, null, ownerUserId, 0, true);
        } catch (NoSuchMethodException ignored) {
        }
        Method m = cls.getMethod("getPrimaryClip", String.class, String.class, int.class, int.class, String.class);
        return (ClipData) m.invoke(service, SHELL_PACKAGE, null, ownerUserId, 0, null);
    }

    private boolean setPrimaryClipReflective(ClipData clip) {
        try {
            IInterface service = resolveIClipboard();
            if (service == null) {
                return false;
            }
            Class<?> cls = service.getClass();
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Method m = cls.getMethod("setPrimaryClip", ClipData.class, String.class);
                m.invoke(service, clip, SHELL_PACKAGE);
                return true;
            }
            try {
                Method m = cls.getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class, int.class);
                m.invoke(service, clip, SHELL_PACKAGE, null, ownerUserId, 0);
                return true;
            } catch (NoSuchMethodException ignored) {
            }
            try {
                Method m = cls.getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class);
                m.invoke(service, clip, SHELL_PACKAGE, null, ownerUserId);
                return true;
            } catch (NoSuchMethodException ignored) {
            }
            try {
                Method m = cls.getMethod("setPrimaryClip", ClipData.class, String.class, int.class);
                m.invoke(service, clip, SHELL_PACKAGE, ownerUserId);
                return true;
            } catch (NoSuchMethodException ignored) {
            }
            Method m = cls.getMethod(
                    "setPrimaryClip",
                    ClipData.class, String.class, String.class, int.class, int.class, boolean.class
            );
            m.invoke(service, clip, SHELL_PACKAGE, null, ownerUserId, 0, true);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "IClipboard.setPrimaryClip reflection failed", t);
            return false;
        }
    }

    private static final class ShellFakeContext extends ContextWrapper {
        private final int userId;

        ShellFakeContext(Context base, int userId) {
            super(base);
            this.userId = userId;
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public AttributionSource getAttributionSource() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                return new AttributionSource.Builder(Process.myUid())
                        .setPackageName(SHELL_PACKAGE)
                        .build();
            }
            return super.getAttributionSource();
        }

        // Overrides hidden ContextWrapper.getUserId() in boot.jar for multi-user attribution.
        @SuppressWarnings("unused")
        public int getUserId() {
            return userId;
        }

        @Override
        public int getDeviceId() {
            return 0;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public Context createPackageContext(String packageName, int flags) {
            return this;
        }

        @SuppressLint("SoonBlockedPrivateApi")
        @Override
        public Object getSystemService(String name) {
            Object service = super.getSystemService(name);
            if (service == null) {
                return null;
            }
            // Match scrcpy v3.3.3 FakeContext: inject this wrapper into ClipboardManager and
            // Samsung's internal "semclipboard" service (scrcpy issue #6224).
            if (Context.CLIPBOARD_SERVICE.equals(name) || "semclipboard".equals(name)) {
                injectContextField(service, this);
            }
            return service;
        }

        private static void injectContextField(Object service, Context replacement) {
            Class<?> current = service.getClass();
            while (current != null && current != Object.class) {
                try {
                    Field field = current.getDeclaredField("mContext");
                    field.setAccessible(true);
                    field.set(service, replacement);
                    return;
                } catch (NoSuchFieldException ignored) {
                    current = current.getSuperclass();
                } catch (Throwable t) {
                    Log.v(TAG, "Unable to replace mContext on " + service.getClass().getName() + ": " + t.getMessage());
                    return;
                }
            }
        }
    }
}
