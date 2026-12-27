package com.anytech.simp.privileged;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.input.InputManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.topjohnwu.superuser.nio.FileSystemManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Unified `uid 2000` privileged broker running inside `SimpBrokerMain` (`app_process`)
 * or as a Shizuku `UserService` fallback. Strictly private to [ownerUid] across primary
 * and secondary/work user profiles (`ownerUserId = ownerUid / 100000`).
 */
public final class PrivilegedBroker extends IPrivilegedBroker.Stub {
    private static final String TAG = "SIMP-PrivBroker";
    private static final int WAKE_REASON_APPLICATION = 2;
    private static final int PER_USER_RANGE = 100_000;
    static final int MAX_SHELL_OUTPUT_BYTES = 65_536;
    public static final String GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT = "sms_outgoing_check_max_count";
    public static final String GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS = "sms_outgoing_check_interval_ms";
    public static final int MAX_SMS_CHECK_INTERVAL_MS = 86_400_000;

    public interface TruncateSyscalls<H> {
        int callingUid();
        String readSymlinkTargetOrNull(String path) throws Exception;
        H openWriteNoFollow(String path) throws Exception;
        boolean isRegularFile(H handle) throws Exception;
        String resolveOpenHandlePath(H handle) throws Exception;
        void ftruncate(H handle, long size) throws Exception;
        void close(H handle) throws Exception;
    }

    private static int cloexecFlag() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 ? OsConstants.O_CLOEXEC : 0;
    }

    @SuppressLint("DiscouragedPrivateApi")
    private static int extractRawFdReflective(FileDescriptor fd) {
        if (fd == null) {
            return -1;
        }
        try {
            Method getInt = FileDescriptor.class.getDeclaredMethod("getInt$");
            Object val = getInt.invoke(fd);
            if (val instanceof Integer) {
                return (Integer) val;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static final TruncateSyscalls<FileDescriptor> ANDROID_TRUNCATE_SYSCALLS =
            new TruncateSyscalls<FileDescriptor>() {
                @Override
                public int callingUid() {
                    return Binder.getCallingUid();
                }

                @Override
                public String readSymlinkTargetOrNull(String path) {
                    try {
                        return Os.readlink(path);
                    } catch (ErrnoException ignored) {
                        return null;
                    }
                }

                @Override
                public FileDescriptor openWriteNoFollow(String path) throws Exception {
                    return Os.open(path, OsConstants.O_WRONLY | OsConstants.O_NOFOLLOW | cloexecFlag(), 0);
                }

                @Override
                public boolean isRegularFile(FileDescriptor fd) throws Exception {
                    StructStat st = Os.fstat(fd);
                    return st != null && OsConstants.S_ISREG(st.st_mode);
                }

                @Override
                public String resolveOpenHandlePath(FileDescriptor fd) throws Exception {
                    int fdInt = -1;
                    ParcelFileDescriptor dup = null;
                    try {
                        try {
                            dup = ParcelFileDescriptor.dup(fd);
                        } catch (Throwable ignored) {
                        }
                        if (dup != null) {
                            fdInt = dup.getFd();
                        }
                        if (fdInt < 0) {
                            fdInt = extractRawFdReflective(fd);
                        }
                        if (fdInt < 0) {
                            throw new SecurityException("Unable to extract numeric fd for /proc/self/fd verification");
                        }
                        String resolved = Os.readlink("/proc/self/fd/" + fdInt);
                        if (resolved == null || resolved.isEmpty() || !resolved.startsWith("/")) {
                            throw new SecurityException("Unable to verify opened fd path via /proc/self/fd/" + fdInt);
                        }
                        return resolved;
                    } catch (SecurityException se) {
                        throw se;
                    } catch (Throwable t) {
                        throw new SecurityException("Unable to verify opened fd path via /proc/self/fd/" + fdInt, t);
                    } finally {
                        if (dup != null) {
                            try {
                                dup.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }

                @Override
                public void ftruncate(FileDescriptor fd, long size) throws Exception {
                    Os.ftruncate(fd, size);
                }

                @Override
                public void close(FileDescriptor fd) throws Exception {
                    Os.close(fd);
                }
            };

    private final int ownerUid;
    private final int ownerUserId;
    private final String ownerPackageName;
    private final Context shell;
    private final AudioBroker audioBroker;
    private final ScrcpyLauncher scrcpyLauncher;
    private final ShellClipboardBridge clipboardBridge;
    private final PrivilegedPackageInstaller packageInstaller;
    private final TruncateSyscalls<?> truncateSyscalls;
    private final Set<String> exactOwnerProtectedPrefixes;
    private final Pattern ownerUserDataPattern;
    private final Pattern ownerUserDeDataPattern;
    private final Pattern ownerProfilePattern;
    private final AtomicBoolean rebootThreadScheduled = new AtomicBoolean(false);
    private IBinder ownerScopedFsBinder;

    /** Shizuku UserService constructor when external Shizuku is used as a fallback. */
    public PrivilegedBroker(Context context) throws Exception {
        this(
                context.getApplicationInfo().uid,
                context.getPackageName(),
                ShellAttribution.ensureShellContext()
        );
    }

    public PrivilegedBroker(int ownerUid, String ownerPackageName, Context shellContext) {
        this(
                ownerUid,
                ownerPackageName,
                shellContext,
                ANDROID_TRUNCATE_SYSCALLS,
                resolveOwnerProtectedDirs(shellContext, ownerPackageName, ownerUid / PER_USER_RANGE),
                true
        );
    }

    static Collection<String> resolveOwnerProtectedDirs(
            Context shellContext,
            String ownerPackageName,
            int ownerUserId
    ) {
        if (shellContext == null || ownerPackageName == null || ownerPackageName.trim().isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> dirs = new LinkedHashSet<>();
        ApplicationInfo appInfo = null;
        try {
            PackageManager pm = shellContext.getPackageManager();
            if (pm != null) {
                if (ownerUserId != 0) {
                    try {
                        Method getAsUser = pm.getClass().getMethod(
                                "getApplicationInfoAsUser",
                                String.class,
                                int.class,
                                int.class
                        );
                        Object resolved = getAsUser.invoke(pm, ownerPackageName, 0, ownerUserId);
                        if (resolved instanceof ApplicationInfo) {
                            appInfo = (ApplicationInfo) resolved;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (appInfo == null && ownerUserId == 0) {
                    appInfo = pm.getApplicationInfo(ownerPackageName, 0);
                }
            }
        } catch (Throwable ignored) {
        }
        if (appInfo == null) {
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                IBinder pmBinder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "package");
                if (pmBinder != null) {
                    Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
                    Object iPm = stub.getMethod("asInterface", IBinder.class).invoke(null, pmBinder);
                    if (iPm != null) {
                        for (Method m : iPm.getClass().getMethods()) {
                            if (!"getApplicationInfo".equals(m.getName())) continue;
                            Class<?>[] p = m.getParameterTypes();
                            if (p.length == 3 && p[0] == String.class && p[1] == long.class && p[2] == int.class) {
                                Object r = m.invoke(iPm, ownerPackageName, 0L, ownerUserId);
                                if (r instanceof ApplicationInfo) {
                                    appInfo = (ApplicationInfo) r;
                                    break;
                                }
                            } else if (p.length == 3 && p[0] == String.class && p[1] == int.class && p[2] == int.class) {
                                Object r = m.invoke(iPm, ownerPackageName, 0, ownerUserId);
                                if (r instanceof ApplicationInfo) {
                                    appInfo = (ApplicationInfo) r;
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (appInfo != null) {
            if (appInfo.dataDir != null && !appInfo.dataDir.trim().isEmpty()) {
                dirs.add(appInfo.dataDir);
            }
            if (appInfo.deviceProtectedDataDir != null && !appInfo.deviceProtectedDataDir.trim().isEmpty()) {
                dirs.add(appInfo.deviceProtectedDataDir);
            }
        }
        return dirs;
    }

    /** Direct unit-test factory exercising the real broker security checks without {@code Os} stubs. */
    public static PrivilegedBroker createForTest(
            int ownerUid,
            String ownerPackageName,
            TruncateSyscalls<?> truncateSyscalls,
            Collection<String> extraProtectedDirs
    ) {
        if (truncateSyscalls == null) {
            throw new IllegalArgumentException("truncateSyscalls is required");
        }
        return new PrivilegedBroker(
                ownerUid,
                ownerPackageName,
                null,
                truncateSyscalls,
                extraProtectedDirs != null ? extraProtectedDirs : Collections.emptyList(),
                false
        );
    }

    private PrivilegedBroker(
            int ownerUid,
            String ownerPackageName,
            Context shellContext,
            TruncateSyscalls<?> truncateSyscalls,
            Collection<String> extraProtectedDirs,
            boolean initAudioBroker
    ) {
        if (ownerUid <= 0 || ownerPackageName == null || ownerPackageName.trim().isEmpty()) {
            throw new IllegalArgumentException("Valid ownerUid and ownerPackageName are required");
        }
        this.ownerUid = ownerUid;
        this.ownerUserId = ownerUid / PER_USER_RANGE;
        this.ownerPackageName = ownerPackageName;
        this.shell = shellContext;
        this.audioBroker = initAudioBroker ? new AudioBroker(ownerUid, shellContext, false) : null;
        this.scrcpyLauncher = new ScrcpyLauncher(ownerUid, ownerUserId, ownerPackageName, shellContext);
        this.clipboardBridge = new ShellClipboardBridge(shellContext, ownerUserId);
        this.packageInstaller = new PrivilegedPackageInstaller(ownerUid, ownerUserId, ownerPackageName, shellContext);
        this.truncateSyscalls = truncateSyscalls;

        String quotedPkg = Pattern.quote(ownerPackageName);
        this.ownerUserDataPattern = Pattern.compile("^/data/user/[^/]+/" + quotedPkg + "(?:/.*)?$");
        this.ownerUserDeDataPattern = Pattern.compile("^/data/user_de/[^/]+/" + quotedPkg + "(?:/.*)?$");
        this.ownerProfilePattern = Pattern.compile("^/data/misc/profiles/(?:cur/[^/]+|ref)/" + quotedPkg + "(?:/.*)?$");

        Set<String> prefixes = new LinkedHashSet<>();
        prefixes.add("/data/data/" + ownerPackageName);
        if (extraProtectedDirs != null) {
            for (String raw : extraProtectedDirs) {
                if (raw != null && !raw.trim().isEmpty() && raw.startsWith("/")) {
                    String norm = normalizePosixPath(raw);
                    if (!"/".equals(norm)) {
                        prefixes.add(norm);
                    }
                    try {
                        String canon = normalizePosixPath(new File(raw).getCanonicalPath());
                        if (!"/".equals(canon)) {
                            prefixes.add(canon);
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        this.exactOwnerProtectedPrefixes = Collections.unmodifiableSet(prefixes);
    }

    private void checkCaller() {
        if (truncateSyscalls.callingUid() != ownerUid) {
            throw new SecurityException("PrivilegedBroker is private to its owning app");
        }
    }

    @Override
    public int getUid() {
        checkCaller();
        return Process.myUid();
    }

    @Override
    public String getStatusJson() {
        checkCaller();
        long identity = Binder.clearCallingIdentity();
        try {
            JsonObject out = new JsonObject();
            out.addProperty("uid", Process.myUid());
            out.addProperty("pid", Process.myPid());
            out.addProperty("apiLevel", Build.VERSION.SDK_INT);
            out.addProperty("ownerPackage", ownerPackageName);
            out.addProperty("ownerUid", ownerUid);
            out.addProperty("ownerUserId", ownerUserId);
            out.addProperty("writeSecureSettings", isWriteSecureSettingsGranted());
            return out.toString();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public IAudioBroker getAudioBroker() {
        checkCaller();
        return audioBroker;
    }

    @Override
    public boolean wakeScreen() {
        checkCaller();
        long identity = Binder.clearCallingIdentity();
        try {
            PowerManager pm = (PowerManager) shell.getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isInteractive()) {
                return true;
            }

            boolean invoked = invokeIPowerManagerWakeUp();
            if (pm != null && waitUntilInteractive(pm, 120)) {
                return true;
            }

            invoked |= injectWakeKeyEvent();
            if (pm != null && waitUntilInteractive(pm, 250)) {
                return true;
            }

            ShellExecResult cmdWake = execShellCommand(new String[]{"cmd", "input", "keyevent", "224"}, 2000);
            if (cmdWake.exitCode == 0) {
                invoked = true;
                if (pm != null && waitUntilInteractive(pm, 250)) {
                    return true;
                }
            }
            if (cmdWake.exitCode != 0 || (pm != null && !pm.isInteractive())) {
                // API 30 fallback where `cmd input` may be absent or fail while `/system/bin/input` succeeds.
                ShellExecResult binWake = execShellCommand(
                        new String[]{"/system/bin/input", "keyevent", "224"},
                        2500
                );
                invoked |= (binWake.exitCode == 0);
            }
            if (pm != null) {
                return waitUntilInteractive(pm, 300);
            }
            return invoked;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public String grantSelfPermissions() {
        checkCaller();
        long identity = Binder.clearCallingIdentity();
        try {
            String grantError = null;
            boolean wssGranted = isWriteSecureSettingsGranted();

            if (!wssGranted) {
                grantError = tryGrantWriteSecureSettingsReflection();
                wssGranted = isWriteSecureSettingsGranted();
            }
            if (!wssGranted) {
                ShellExecResult res = execShellCommand(
                        new String[]{
                                "cmd", "package", "grant",
                                "--user", String.valueOf(ownerUserId),
                                ownerPackageName,
                                Manifest.permission.WRITE_SECURE_SETTINGS
                        },
                        5000
                );
                wssGranted = isWriteSecureSettingsGranted();
                if (!wssGranted && res.output != null && !res.output.trim().isEmpty()) {
                    grantError = res.output.trim();
                }
            }
            if (!wssGranted) {
                ShellExecResult pmRes = execShellCommand(
                        new String[]{
                                "pm", "grant",
                                "--user", String.valueOf(ownerUserId),
                                ownerPackageName,
                                Manifest.permission.WRITE_SECURE_SETTINGS
                        },
                        5000
                );
                wssGranted = isWriteSecureSettingsGranted();
                if (!wssGranted && pmRes.output != null && !pmRes.output.trim().isEmpty()) {
                    grantError = pmRes.output.trim();
                }
            }

            boolean restrictedAllowed = Build.VERSION.SDK_INT < 33;
            if (Build.VERSION.SDK_INT >= 33) {
                ShellExecResult appops = execShellCommand(
                        new String[]{
                                "cmd", "appops", "set",
                                "--user", String.valueOf(ownerUserId),
                                ownerPackageName,
                                "ACCESS_RESTRICTED_SETTINGS",
                                "allow"
                        },
                        4000
                );
                restrictedAllowed = (appops.exitCode == 0);
            }

            boolean timeoutDisabled = false;
            try {
                timeoutDisabled = Settings.Global.putLong(
                        shell.getContentResolver(),
                        "adb_allowed_connection_time",
                        0L
                );
            } catch (Throwable t) {
                ShellExecResult putRes = execShellCommand(
                        new String[]{"cmd", "settings", "put", "global", "adb_allowed_connection_time", "0"},
                        3000
                );
                timeoutDisabled = (putRes.exitCode == 0);
            }

            // Keep adb_enabled = 1 while SimpBrokerMain runs so turning off Wireless debugging
            // (adb_wifi_enabled = 0) never triggers Android init's `stop adbd` (which SIGKILLs
            // every PID in adbd's cgroup, including SimpBrokerMain).
            boolean adbEnabled = false;
            try {
                Settings.Global.putInt(
                        shell.getContentResolver(),
                        Settings.Global.ADB_ENABLED,
                        1
                );
                adbEnabled = Settings.Global.getInt(
                        shell.getContentResolver(),
                        Settings.Global.ADB_ENABLED,
                        0
                ) == 1;
            } catch (Throwable ignored) {
            }
            if (!adbEnabled) {
                ShellExecResult adbRes = execShellCommand(
                        new String[]{"cmd", "settings", "put", "global", "adb_enabled", "1"},
                        3000
                );
                try {
                    adbEnabled = Settings.Global.getInt(
                            shell.getContentResolver(),
                            Settings.Global.ADB_ENABLED,
                            0
                    ) == 1 || adbRes.exitCode == 0;
                } catch (Throwable ignored) {
                    adbEnabled = (adbRes.exitCode == 0);
                }
            }

            boolean xiaomiHint = !wssGranted && isXiaomiBrand() && hasMiuiSecurityCenter();

            JsonObject result = new JsonObject();
            result.addProperty("writeSecureSettings", wssGranted);
            result.addProperty("restrictedSettingsAllowed", restrictedAllowed);
            result.addProperty("adbTimeoutDisabled", timeoutDisabled);
            result.addProperty("adbEnabled", adbEnabled);
            result.addProperty("xiaomiSecurityHint", xiaomiHint);
            if (grantError != null && !wssGranted) {
                result.addProperty("error", grantError);
            } else {
                result.add("error", JsonNull.INSTANCE);
            }
            return result.toString();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public boolean setAccessibilityComponentEnabled(String componentClassName, boolean enabled) {
        checkCaller();
        if (componentClassName == null || componentClassName.trim().isEmpty()) {
            throw new IllegalArgumentException("componentClassName is required");
        }
        String normalizedClass = AccessibilityServicesSetting.normalizeComponentClass(
                ownerPackageName,
                componentClassName
        );
        ComponentName target = new ComponentName(ownerPackageName, normalizedClass);
        if (!ownerPackageName.equals(target.getPackageName())) {
            throw new SecurityException("Cannot modify accessibility services outside " + ownerPackageName);
        }

        long identity = Binder.clearCallingIdentity();
        try {
            String current = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            AccessibilityServicesSetting.UpdatedServices updated =
                    AccessibilityServicesSetting.updateServicesList(
                            current,
                            ownerPackageName,
                            normalizedClass,
                            enabled
                    );

            boolean wroteServices = writeSecureSetting(
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    updated.getEnabledServices()
            );
            boolean wroteMaster = writeSecureSetting(
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    String.valueOf(updated.getAccessibilityEnabled())
            );
            if (!wroteServices || !wroteMaster) {
                return false;
            }

            String readBack = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            boolean listed = AccessibilityServicesSetting.isServiceListed(
                    readBack,
                    ownerPackageName,
                    normalizedClass
            );
            return listed == enabled;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public Bundle startScrcpy(ParcelFileDescriptor serverJarFd, Bundle options, IBinder clientDeathToken) {
        try {
            checkCaller();
        } catch (RuntimeException unauthorized) {
            if (serverJarFd != null) {
                try {
                    serverJarFd.close();
                } catch (Throwable ignored) {
                }
            }
            throw unauthorized;
        }
        long identity = Binder.clearCallingIdentity();
        try {
            return scrcpyLauncher.startScrcpy(serverJarFd, options, clientDeathToken);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public synchronized IBinder getFileSystemService() {
        checkCaller();
        if (ownerScopedFsBinder != null) {
            return ownerScopedFsBinder;
        }
        long identity = Binder.clearCallingIdentity();
        final Binder rawFs;
        final String descriptor;
        try {
            rawFs = FileSystemManager.getService();
            descriptor = rawFs.getInterfaceDescriptor();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        Binder guard = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code != INTERFACE_TRANSACTION && Binder.getCallingUid() != ownerUid) {
                    throw new SecurityException("Privileged FileSystemService is private to its owning app");
                }
                return rawFs.transact(code, data, reply, flags);
            }
        };
        if (descriptor != null) {
            guard.attachInterface(null, descriptor);
        }
        ownerScopedFsBinder = guard;
        return guard;
    }

    @Override
    public void truncateFile(String path, long size) {
        checkCaller();
        if (size < 0L) {
            throw new IllegalArgumentException("Negative truncate size: " + size);
        }
        if (path == null || path.trim().isEmpty() || path.indexOf('\0') >= 0 || !path.startsWith("/")) {
            throw new IllegalArgumentException("Invalid absolute file path for truncateFile");
        }
        String normalized = normalizePosixPath(path);
        if ("/".equals(normalized)) {
            throw new IllegalArgumentException("Cannot truncate root directory /");
        }
        assertNotOwnerPrivatePath(path, normalized);

        long identity = Binder.clearCallingIdentity();
        try {
            truncateWithSyscalls(truncateSyscalls, normalized, path, size);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static final int MAX_SYMLINK_HOPS = 40;

    private void assertNotOwnerPrivatePath(String rawPath, String normalizedPath) {
        if (isOwnerPrivatePath(normalizedPath)) {
            throw new SecurityException("Access to SIMP private app data directory is forbidden");
        }
        try {
            String canonRaw = normalizePosixPath(new File(rawPath).getCanonicalPath());
            if (isOwnerPrivatePath(canonRaw)) {
                throw new SecurityException("Access to SIMP private app data directory is forbidden");
            }
            String canonNorm = normalizePosixPath(new File(normalizedPath).getCanonicalPath());
            if (isOwnerPrivatePath(canonNorm)) {
                throw new SecurityException("Access to SIMP private app data directory is forbidden");
            }
        } catch (IOException ioe) {
            throw new SecurityException("Unable to verify canonical path for truncateFile: " + rawPath, ioe);
        }

        // Iteratively resolve intermediate symlinks (including chained or dangling symlinks pointing
        // into /data/data/<ownerPkg> or /data/user/<id>/<ownerPkg> where trailing components do not
        // yet exist) while preserving final-component symlink rejection in openWriteNoFollow().
        String current = normalizedPath;
        int hops = 0;
        while (hops <= MAX_SYMLINK_HOPS) {
            String[] rawParts = current.split("/");
            List<String> segments = new ArrayList<>(rawParts.length);
            for (String part : rawParts) {
                if (!part.isEmpty()) {
                    segments.add(part);
                }
            }
            boolean replaced = false;
            String parentPrefix = "";
            StringBuilder prefixBuilder = new StringBuilder();
            for (int i = 0; i < segments.size(); i++) {
                prefixBuilder.append('/').append(segments.get(i));
                String prefixPath = prefixBuilder.toString();
                if (isOwnerPrivatePath(prefixPath)) {
                    throw new SecurityException("Access to SIMP private app data directory is forbidden");
                }
                String linkTarget;
                try {
                    linkTarget = truncateSyscalls.readSymlinkTargetOrNull(prefixPath);
                } catch (Exception e) {
                    throw new SecurityException("Unable to inspect symlink ancestor: " + prefixPath, e);
                }
                if (linkTarget != null) {
                    hops++;
                    if (hops > MAX_SYMLINK_HOPS) {
                        throw new SecurityException("Too many levels of symbolic links: " + rawPath);
                    }
                    String resolvedTarget = linkTarget.startsWith("/")
                            ? linkTarget
                            : (parentPrefix + "/" + linkTarget);
                    StringBuilder rebuilt = new StringBuilder(resolvedTarget);
                    for (int j = i + 1; j < segments.size(); j++) {
                        rebuilt.append('/').append(segments.get(j));
                    }
                    current = normalizePosixPath(rebuilt.toString());
                    if (isOwnerPrivatePath(current)) {
                        throw new SecurityException("Access to SIMP private app data directory is forbidden");
                    }
                    try {
                        String canonCurrent = normalizePosixPath(new File(current).getCanonicalPath());
                        if (isOwnerPrivatePath(canonCurrent)) {
                            throw new SecurityException("Access to SIMP private app data directory is forbidden");
                        }
                    } catch (IOException ioe) {
                        throw new SecurityException("Unable to verify canonical target: " + rawPath, ioe);
                    }
                    replaced = true;
                    break;
                }
                parentPrefix = prefixPath;
            }
            if (!replaced) {
                break;
            }
        }
    }

    boolean isOwnerPrivatePath(String rawOrNormalizedPath) {
        if (rawOrNormalizedPath == null || rawOrNormalizedPath.isEmpty() || !rawOrNormalizedPath.startsWith("/")) {
            return false;
        }
        String norm = normalizePosixPath(rawOrNormalizedPath);
        for (String prefix : exactOwnerProtectedPrefixes) {
            if (norm.equals(prefix) || norm.startsWith(prefix + "/")) {
                return true;
            }
        }
        return ownerUserDataPattern.matcher(norm).matches()
                || ownerUserDeDataPattern.matcher(norm).matches()
                || ownerProfilePattern.matcher(norm).matches();
    }

    static String normalizePosixPath(String rawPath) {
        String[] parts = rawPath.split("/");
        List<String> segments = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
            } else {
                segments.add(part);
            }
        }
        if (segments.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : segments) {
            sb.append('/').append(seg);
        }
        return sb.toString();
    }

    private <H> void truncateWithSyscalls(
            TruncateSyscalls<H> syscalls,
            String normalizedPath,
            String displayPath,
            long size
    ) {
        H handle = null;
        try {
            handle = syscalls.openWriteNoFollow(normalizedPath);
            if (handle == null) {
                throw new IllegalStateException("Os.open returned null descriptor for: " + displayPath);
            }
            if (!syscalls.isRegularFile(handle)) {
                throw new IllegalArgumentException("Path is not a regular file: " + displayPath);
            }
            // Post-open TOCTOU defense: verify the kernel-resolved path of the opened fd (via
            // /proc/self/fd/<fd>) BEFORE calling ftruncate, closing the window where an
            // intermediate directory was swapped to a symlink pointing into SIMP's private data.
            String resolvedHandlePath;
            try {
                resolvedHandlePath = syscalls.resolveOpenHandlePath(handle);
            } catch (SecurityException se) {
                throw se;
            } catch (Throwable t) {
                throw new SecurityException("Unable to verify opened file descriptor path for: " + displayPath, t);
            }
            if (resolvedHandlePath == null
                    || resolvedHandlePath.trim().isEmpty()
                    || !resolvedHandlePath.startsWith("/")) {
                throw new SecurityException("Unable to verify opened file descriptor path for: " + displayPath);
            }
            String strippedDeleted = resolvedHandlePath.endsWith(" (deleted)")
                    ? resolvedHandlePath.substring(0, resolvedHandlePath.length() - " (deleted)".length())
                    : resolvedHandlePath;
            if (isOwnerPrivatePath(resolvedHandlePath) || isOwnerPrivatePath(strippedDeleted)) {
                throw new SecurityException("Access to SIMP private app data directory is forbidden");
            }
            syscalls.ftruncate(handle, size);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException binderSafe) {
            throw binderSafe;
        } catch (Exception e) {
            if (e instanceof ErrnoException) {
                ErrnoException ee = (ErrnoException) e;
                if (ee.errno != 0 && ee.errno == OsConstants.ELOOP) {
                    throw new SecurityException("Refusing to truncate symbolic link: " + displayPath, ee);
                }
                if (ee.errno != 0 && ee.errno == OsConstants.EISDIR) {
                    throw new IllegalArgumentException("Cannot truncate a directory: " + displayPath, ee);
                }
            }
            String msg = e.getMessage();
            throw new IllegalStateException(
                    (msg == null || msg.isEmpty())
                            ? ("truncateFile failed (" + e.getClass().getSimpleName() + "): " + displayPath)
                            : msg,
                    e
            );
        } finally {
            if (handle != null) {
                try {
                    syscalls.close(handle);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    public String getClipboardText() {
        checkCaller();
        long identity = Binder.clearCallingIdentity();
        try {
            return clipboardBridge.getText();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public String[] getClipboardMimeTypes() {
        checkCaller();
        long identity = Binder.clearCallingIdentity();
        try {
            return clipboardBridge.getMimeTypes();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public boolean setClipboardText(String text) {
        checkCaller();
        if (text == null) {
            throw new IllegalArgumentException("Clipboard text must not be null");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            return clipboardBridge.setText(text);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public String installPackageStream(
            ParcelFileDescriptor apkPipeFd,
            boolean allowDowngrade,
            boolean grantRuntimePermissions
    ) {
        try {
            checkCaller();
        } catch (RuntimeException unauthorized) {
            if (apkPipeFd != null) {
                try {
                    apkPipeFd.close();
                } catch (Throwable ignored) {
                }
            }
            throw unauthorized;
        }
        long identity = Binder.clearCallingIdentity();
        try {
            return packageInstaller.installPackageStream(apkPipeFd, allowDowngrade, grantRuntimePermissions);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static final Pattern SAFE_PACKAGE_NAME =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+$");
    private static final Pattern SAFE_CLASS_NAME =
            Pattern.compile("^[A-Za-z0-9._$]{1,256}$");

    static String validateLaunchComponentArgs(String packageName, String className) {
        if (packageName == null || !SAFE_PACKAGE_NAME.matcher(packageName).matches()) {
            throw new IllegalArgumentException("Invalid packageName: " + packageName);
        }
        if (className == null || !SAFE_CLASS_NAME.matcher(className).matches() || className.startsWith("-")) {
            throw new IllegalArgumentException("Invalid activity className: " + className);
        }
        String resolvedClass = className.startsWith(".") ? (packageName + className) : className;
        return packageName + "/" + resolvedClass;
    }

    static boolean containsAmStartError(String output) {
        if (output == null || output.isEmpty()) return false;
        String lower = output.toLowerCase(Locale.ROOT);
        return lower.contains("error:")
                || lower.contains("securityexception")
                || lower.contains("permission denial")
                || lower.contains("unable to resolve intent")
                || lower.contains("activity class {") && lower.contains("does not exist");
    }

    @Override
    public String uninstallPackage(String packageName, boolean keepData) {
        checkCaller();
        long identity = Binder.clearCallingIdentity();
        try {
            return packageInstaller.uninstallPackage(packageName, keepData);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public String launchComponent(String packageName, String className) {
        checkCaller();
        String flattened = validateLaunchComponentArgs(packageName, className);
        long identity = Binder.clearCallingIdentity();
        try {
            String[] cmdArgs = new String[]{
                    "cmd", "activity", "start-activity",
                    "--user", String.valueOf(ownerUserId),
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER",
                    "-f", "0x10200000",
                    "-n", flattened
            };
            ShellExecResult res = execShellCommand(cmdArgs, 5_000L);
            if (res.exitCode != 0 || containsAmStartError(res.output)) {
                ShellExecResult fallback = execShellCommand(
                        new String[]{
                                "am", "start",
                                "--user", String.valueOf(ownerUserId),
                                "-a", "android.intent.action.MAIN",
                                "-c", "android.intent.category.LAUNCHER",
                                "-f", "0x10200000",
                                "-n", flattened
                        },
                        5_000L
                );
                if (fallback.exitCode == 0 && !containsAmStartError(fallback.output)) {
                    res = fallback;
                }
            }
            JsonObject out = new JsonObject();
            if (res.exitCode == 0 && !containsAmStartError(res.output)) {
                out.addProperty("status", "launched");
                out.addProperty("packageName", packageName);
                out.addProperty("activity", className);
            } else {
                out.addProperty("status", "failed");
                String err = res.output == null ? "" : res.output.trim();
                out.addProperty("error", err.isEmpty() ? "Failed to launch activity: " + flattened : err);
            }
            return out.toString();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public String configureSmsRateLimit(
            boolean enabled,
            int maxCount,
            int intervalMs,
            boolean scheduleReboot
    ) {
        checkCaller();
        if (enabled) {
            if (maxCount < 1) {
                throw new IllegalArgumentException("Invalid maxCount: " + maxCount);
            }
            if (intervalMs < 1 || intervalMs > MAX_SMS_CHECK_INTERVAL_MS) {
                throw new IllegalArgumentException("Invalid intervalMs: " + intervalMs);
            }
        }
        if (shell == null) {
            throw new IllegalStateException("Shell context unavailable");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            boolean persisted;
            Integer readMax;
            Integer readInterval;
            if (enabled) {
                boolean okMax = writeGlobalSetting(GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT, String.valueOf(maxCount));
                boolean okInt = writeGlobalSetting(GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS, String.valueOf(intervalMs));
                readMax = readGlobalInt(GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT);
                readInterval = readGlobalInt(GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS);
                persisted = okMax && okInt
                        && Integer.valueOf(maxCount).equals(readMax)
                        && Integer.valueOf(intervalMs).equals(readInterval);
            } else {
                boolean delMax = deleteGlobalSetting(GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT);
                boolean delInt = deleteGlobalSetting(GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS);
                readMax = readGlobalInt(GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT);
                readInterval = readGlobalInt(GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS);
                persisted = (delMax || readMax == null) && (delInt || readInterval == null)
                        && readMax == null && readInterval == null;
            }

            JsonObject out = new JsonObject();
            if (!persisted) {
                out.addProperty("ok", false);
                out.addProperty("error", "Failed to persist Settings.Global SMS rate-limit overrides");
                return out.toString();
            }

            if (scheduleReboot) {
                scheduleRebootDaemonThread();
            }

            out.addProperty("ok", true);
            if (readMax != null) {
                out.addProperty("maxCount", readMax);
            } else {
                out.add("maxCount", JsonNull.INSTANCE);
            }
            if (readInterval != null) {
                out.addProperty("intervalMs", readInterval);
            } else {
                out.add("intervalMs", JsonNull.INSTANCE);
            }
            out.addProperty("rebootScheduled", scheduleReboot);
            return out.toString();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public boolean scheduleReboot() {
        checkCaller();
        if (shell == null) {
            throw new IllegalStateException("Shell context unavailable");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            scheduleRebootDaemonThread();
            return true;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void scheduleRebootDaemonThread() {
        if (!rebootThreadScheduled.compareAndSet(false, true)) {
            return;
        }
        Thread rebootThread = new Thread(() -> {
            try {
                Thread.sleep(1_800L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            triggerDeviceReboot();
        }, "simp-sms-unseal-reboot");
        rebootThread.setDaemon(true);
        rebootThread.start();
    }

    private Integer readGlobalInt(String key) {
        ContentResolver cr = shell.getContentResolver();
        try {
            String raw = Settings.Global.getString(cr, key);
            if (raw == null) {
                return null;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
                return null;
            }
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException ignored) {
                return null;
            }
        } catch (Throwable ignored) {
        }
        ShellExecResult res = execShellCommand(
                new String[]{"cmd", "settings", "get", "global", key},
                3_000L
        );
        if (res.exitCode == 0 && res.output != null) {
            String trimmed = res.output.trim();
            if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
                return null;
            }
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private boolean writeGlobalSetting(String key, String value) {
        ContentResolver cr = shell.getContentResolver();
        try {
            if (Settings.Global.putString(cr, key, value)) {
                Integer verify = readGlobalInt(key);
                if (verify != null && String.valueOf(verify).equals(value)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        ShellExecResult cmdRes = execShellCommand(
                new String[]{"cmd", "settings", "put", "global", key, value},
                3_000L
        );
        if (cmdRes.exitCode == 0) {
            return true;
        }
        return execShellCommand(
                new String[]{"/system/bin/settings", "put", "global", key, value},
                3_000L
        ).exitCode == 0;
    }

    private boolean deleteGlobalSetting(String key) {
        ContentResolver cr = shell.getContentResolver();
        boolean called = false;
        try {
            cr.call(Settings.Global.CONTENT_URI, "DELETE_global", key, new Bundle());
            called = (readGlobalInt(key) == null);
        } catch (Throwable ignored) {
        }
        if (called) {
            return true;
        }
        ShellExecResult cmdRes = execShellCommand(
                new String[]{"cmd", "settings", "delete", "global", key},
                3_000L
        );
        if (cmdRes.exitCode == 0 && readGlobalInt(key) == null) {
            return true;
        }
        ShellExecResult binRes = execShellCommand(
                new String[]{"/system/bin/settings", "delete", "global", key},
                3_000L
        );
        if (binRes.exitCode == 0 && readGlobalInt(key) == null) {
            return true;
        }
        try {
            Settings.Global.putString(cr, key, null);
        } catch (Throwable ignored) {
        }
        return readGlobalInt(key) == null;
    }

    private void triggerDeviceReboot() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, Context.POWER_SERVICE);
            if (binder != null) {
                Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
                Object ipm = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
                if (ipm != null) {
                    Method reboot = ipm.getClass().getMethod("reboot", boolean.class, String.class, boolean.class);
                    reboot.invoke(ipm, false, "simp_sms_unseal", false);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        ShellExecResult svcRes = execShellCommand(new String[]{"svc", "power", "reboot"}, 5_000L);
        if (svcRes.exitCode == 0) {
            return;
        }
        ShellExecResult binSvcRes = execShellCommand(new String[]{"/system/bin/svc", "power", "reboot"}, 5_000L);
        if (binSvcRes.exitCode == 0) {
            return;
        }
        execShellCommand(new String[]{"/system/bin/reboot"}, 5_000L);
    }

    @Override
    public void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != ownerUid && caller != 0 && caller != 2000) {
            throw new SecurityException("Not authorized to destroy broker");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            try {
                scrcpyLauncher.stopAll();
            } catch (Throwable ignored) {
            }
            try {
                if (audioBroker != null) {
                    audioBroker.stopAudio();
                }
            } catch (Throwable ignored) {
            }
            new Handler(Looper.getMainLooper()).postDelayed(() -> System.exit(0), 50);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private boolean isWriteSecureSettingsGranted() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder pmBinder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "package");
            if (pmBinder != null) {
                Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
                Object pkgMgr = stub.getMethod("asInterface", IBinder.class).invoke(null, pmBinder);
                if (pkgMgr != null) {
                    Method check = pkgMgr.getClass().getMethod(
                            "checkPermission",
                            String.class,
                            String.class,
                            int.class
                    );
                    Object code = check.invoke(
                            pkgMgr,
                            Manifest.permission.WRITE_SECURE_SETTINGS,
                            ownerPackageName,
                            ownerUserId
                    );
                    if (code instanceof Integer) {
                        return ((Integer) code) == PackageManager.PERMISSION_GRANTED;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (ownerUserId == 0) {
            try {
                return shell.getPackageManager().checkPermission(
                        Manifest.permission.WRITE_SECURE_SETTINGS,
                        ownerPackageName
                ) == PackageManager.PERMISSION_GRANTED;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private String tryGrantWriteSecureSettingsReflection() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);

            if (Build.VERSION.SDK_INT >= 30) {
                IBinder permBinder = (IBinder) getService.invoke(null, "permissionmgr");
                if (permBinder != null) {
                    Class<?> stub = Class.forName("android.permission.IPermissionManager$Stub");
                    Object permMgr = stub.getMethod("asInterface", IBinder.class).invoke(null, permBinder);
                    if (invokeGrantRuntimePermissionOnManager(
                            permMgr,
                            ownerPackageName,
                            Manifest.permission.WRITE_SECURE_SETTINGS,
                            ownerUserId
                    )) {
                        return null;
                    }
                }
            }

            IBinder pmBinder = (IBinder) getService.invoke(null, "package");
            if (pmBinder != null) {
                Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
                Object pkgMgr = stub.getMethod("asInterface", IBinder.class).invoke(null, pmBinder);
                Method grant = pkgMgr.getClass().getMethod(
                        "grantRuntimePermission",
                        String.class,
                        String.class,
                        int.class
                );
                grant.invoke(pkgMgr, ownerPackageName, Manifest.permission.WRITE_SECURE_SETTINGS, ownerUserId);
            }
            return null;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
    }

    static boolean invokeGrantRuntimePermissionOnManager(
            Object permMgr,
            String packageName,
            String permissionName,
            int userId
    ) throws Exception {
        if (permMgr == null) {
            return false;
        }
        for (Method m : permMgr.getClass().getMethods()) {
            if (!"grantRuntimePermission".equals(m.getName())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 3
                    && params[0] == String.class
                    && params[1] == String.class
                    && params[2] == int.class) {
                m.invoke(permMgr, packageName, permissionName, userId);
                return true;
            } else if (params.length == 4
                    && params[0] == String.class
                    && params[1] == String.class
                    && params[2] == String.class
                    && params[3] == int.class) {
                // Android 14 QPR2 / 15+ overload with persistentDeviceId ("default:0")
                m.invoke(permMgr, packageName, permissionName, "default:0", userId);
                return true;
            }
        }
        return false;
    }

    private String readSecureSetting(String key) {
        ContentResolver cr = shell.getContentResolver();
        if (ownerUserId == 0) {
            try {
                return Settings.Secure.getString(cr, key);
            } catch (Throwable ignored) {
            }
        }
        try {
            Method m = Settings.Secure.class.getMethod("getStringForUser", ContentResolver.class, String.class, int.class);
            Object val = m.invoke(null, cr, key, ownerUserId);
            return val instanceof String ? (String) val : null;
        } catch (Throwable ignored) {
        }
        ShellExecResult res = execShellCommand(
                new String[]{"cmd", "settings", "get", "--user", String.valueOf(ownerUserId), "secure", key},
                3000
        );
        if (res.exitCode == 0 && res.output != null) {
            String trimmed = res.output.trim();
            return "null".equals(trimmed) ? "" : trimmed;
        }
        return null;
    }

    private boolean writeSecureSetting(String key, String value) {
        ContentResolver cr = shell.getContentResolver();
        if (ownerUserId == 0) {
            try {
                if (Settings.Secure.putString(cr, key, value)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Method m = Settings.Secure.class.getMethod(
                    "putStringForUser",
                    ContentResolver.class,
                    String.class,
                    String.class,
                    int.class
            );
            Object ok = m.invoke(null, cr, key, value, ownerUserId);
            if (Boolean.TRUE.equals(ok)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        String[] cmd = value.isEmpty()
                ? new String[]{"cmd", "settings", "delete", "--user", String.valueOf(ownerUserId), "secure", key}
                : new String[]{"cmd", "settings", "put", "--user", String.valueOf(ownerUserId), "secure", key, value};
        return execShellCommand(cmd, 3000).exitCode == 0;
    }

    private boolean invokeIPowerManagerWakeUp() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, Context.POWER_SERVICE);
            if (binder == null) return false;
            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
            Object ipm = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (ipm == null) return false;

            long now = SystemClock.uptimeMillis();
            for (Method m : ipm.getClass().getMethods()) {
                if (!"wakeUp".equals(m.getName())) continue;
                Class<?>[] params = m.getParameterTypes();
                try {
                    if (params.length == 4
                            && params[0] == long.class
                            && params[1] == int.class
                            && params[2] == String.class
                            && params[3] == String.class) {
                        m.invoke(ipm, now, WAKE_REASON_APPLICATION, "simp:wake", "com.android.shell");
                        return true;
                    } else if (params.length == 5
                            && params[0] == long.class
                            && params[1] == int.class
                            && params[2] == String.class
                            && params[3] == String.class
                            && params[4] == int.class) {
                        m.invoke(ipm, now, WAKE_REASON_APPLICATION, "simp:wake", "com.android.shell", 0);
                        return true;
                    } else if (params.length == 3
                            && params[0] == long.class
                            && params[1] == String.class
                            && params[2] == String.class) {
                        m.invoke(ipm, now, "simp:wake", "com.android.shell");
                        return true;
                    } else if (params.length == 1 && params[0] == long.class) {
                        m.invoke(ipm, now);
                        return true;
                    }
                } catch (Throwable inner) {
                    Log.v(TAG, "IPowerManager.wakeUp overload failed: " + inner.getMessage());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "IPowerManager.wakeUp reflection unavailable", t);
        }
        return false;
    }

    private boolean injectWakeKeyEvent() {
        try {
            InputManager im = (InputManager) shell.getSystemService(Context.INPUT_SERVICE);
            if (im == null) return false;
            Method inject = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
            long now = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(
                    now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_WAKEUP, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            );
            KeyEvent up = new KeyEvent(
                    now, now + 10, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_WAKEUP, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            );
            boolean okDown = Boolean.TRUE.equals(inject.invoke(im, down, 0));
            boolean okUp = Boolean.TRUE.equals(inject.invoke(im, up, 0));
            return okDown || okUp;
        } catch (Throwable t) {
            Log.v(TAG, "InputManager KEYCODE_WAKEUP injection failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean waitUntilInteractive(PowerManager pm, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            if (pm.isInteractive()) return true;
            SystemClock.sleep(25);
        }
        return pm.isInteractive();
    }

    private static boolean isXiaomiBrand() {
        String brand = Build.BRAND == null ? "" : Build.BRAND.toLowerCase(Locale.ROOT);
        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.ROOT);
        return brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")
                || brand.contains("blackshark") || manufacturer.contains("xiaomi");
    }

    @SuppressWarnings("deprecation")
    private boolean hasMiuiSecurityCenter() {
        if (shell == null) return false;
        try {
            return shell.getPackageManager().getPackageInfo("com.miui.securitycenter", 0) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static final class ShellExecResult {
        final int exitCode;
        final String output;

        ShellExecResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    static ShellExecResult execShellCommand(String[] cmd, long timeoutMs) {
        java.lang.Process proc = null;
        Thread readerThread = null;
        try {
            final java.lang.Process started = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            proc = started;
            try {
                started.getOutputStream().close();
            } catch (Throwable ignored) {
            }

            final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            final InputStream stdout = started.getInputStream();
            readerThread = new Thread(() -> {
                byte[] chunk = new byte[1024];
                try (InputStream in = stdout) {
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        synchronized (buffer) {
                            int remaining = MAX_SHELL_OUTPUT_BYTES - buffer.size();
                            if (remaining > 0) {
                                buffer.write(chunk, 0, Math.min(n, remaining));
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "simp-shell-drain");
            readerThread.setDaemon(true);
            readerThread.start();

            boolean finished = waitForProcess(started, timeoutMs);
            if (!finished) {
                destroyProcessForcibly(started);
                closeStreamsQuietly(started);
                readerThread.interrupt();
                try {
                    readerThread.join(30L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return new ShellExecResult(-1, "Command timed out");
            }

            try {
                readerThread.join(500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            byte[] captured;
            synchronized (buffer) {
                captured = buffer.toByteArray();
            }
            return new ShellExecResult(started.exitValue(), new String(captured, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            if (proc != null) {
                destroyProcessForcibly(proc);
                closeStreamsQuietly(proc);
            }
            if (readerThread != null) {
                readerThread.interrupt();
            }
            return new ShellExecResult(-1, t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void closeStreamsQuietly(java.lang.Process proc) {
        try {
            proc.getInputStream().close();
        } catch (Throwable ignored) {
        }
        try {
            proc.getErrorStream().close();
        } catch (Throwable ignored) {
        }
        try {
            proc.getOutputStream().close();
        } catch (Throwable ignored) {
        }
    }

    private static boolean waitForProcess(java.lang.Process proc, long timeoutMs) throws InterruptedException {
        long boundedMs = Math.max(1L, timeoutMs);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return proc.waitFor(boundedMs, TimeUnit.MILLISECONDS);
        }
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedMs);
        while (true) {
            try {
                proc.exitValue();
                return true;
            } catch (IllegalThreadStateException running) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    return false;
                }
                Thread.sleep(Math.min(15L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs))));
            }
        }
    }

    private static void destroyProcessForcibly(java.lang.Process proc) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            proc.destroyForcibly();
            return;
        }
        if (Build.VERSION.SDK_INT == 0) {
            // Host JVM unit tests (where android.os.Build.VERSION.SDK_INT stub is 0).
            try {
                Method m = java.lang.Process.class.getMethod("destroyForcibly");
                m.invoke(proc);
                return;
            } catch (Throwable ignored) {
            }
        }
        proc.destroy();
    }
}
