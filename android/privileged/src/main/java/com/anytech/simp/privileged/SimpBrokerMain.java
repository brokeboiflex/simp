package com.anytech.simp.privileged;

import android.app.ActivityManager;
import android.content.ContentProviderClient;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.system.Os;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Detached `uid 2000` `app_process` entry point spawned over local Wireless-ADB.
 *
 * Authenticates to `${ownerPackage}.privileged` ([PrivilegedBinderProvider]) using a
 * single-generation 256-bit launch token AND exact APK fingerprint, supports primary and
 * work/secondary user profiles (`ownerUserId = ownerUid / 100000`), re-registers
 * non-intrusively if the owning app process restarts after LMK eviction, and terminates
 * immediately if superseded (new token or APK update) or if the owning package is uninstalled.
 */
public final class SimpBrokerMain {
    private static final String TAG = "SIMP-BrokerMain";
    private static final long WATCHDOG_INTERVAL_MS = 4_000L;
    private static final int PER_USER_RANGE = 100_000;

    private final String ownerPackage;
    private final int ownerUid;
    private final int ownerUserId;
    private final String launchToken;
    private final String apkFingerprint;
    private final Context shellContext;
    private final PrivilegedBroker broker;
    private final Handler mainHandler;
    private volatile IBinder linkedAppBinder;

    private SimpBrokerMain(
            String ownerPackage,
            int ownerUid,
            String launchToken,
            String apkFingerprint,
            Context shellContext
    ) {
        this.ownerPackage = ownerPackage;
        this.ownerUid = ownerUid;
        this.ownerUserId = ownerUid / PER_USER_RANGE;
        this.launchToken = launchToken;
        this.apkFingerprint = apkFingerprint;
        this.shellContext = shellContext;
        this.broker = new PrivilegedBroker(ownerUid, ownerPackage, shellContext);
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    private static void detachProcessSessionAndCwd() {
        try {
            Os.setsid();
        } catch (Throwable ignored) {
        }
        try {
            Os.class.getMethod("chdir", String.class).invoke(null, "/");
            return;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> libcore = Class.forName("libcore.io.Libcore");
            Object os = libcore.getField("os").get(null);
            if (os != null) {
                os.getClass().getMethod("chdir", String.class).invoke(os, "/");
            }
        } catch (Throwable ignored) {
        }
    }

    public static void main(String[] args) {
        detachProcessSessionAndCwd();

        String pkg = null;
        int uid = -1;
        String token = null;
        String apkFp = null;

        if (args != null) {
            for (String arg : args) {
                if (arg == null) continue;
                if (arg.startsWith("--package=")) {
                    pkg = arg.substring("--package=".length()).trim();
                } else if (arg.startsWith("--uid=")) {
                    try {
                        uid = Integer.parseInt(arg.substring("--uid=".length()).trim());
                    } catch (NumberFormatException ignored) {
                    }
                } else if (arg.startsWith("--token=")) {
                    token = arg.substring("--token=".length()).trim();
                } else if (arg.startsWith("--apk-fingerprint=")) {
                    apkFp = arg.substring("--apk-fingerprint=".length()).trim();
                }
            }
        }

        int myUid = Process.myUid();
        if ((myUid != 2000 && myUid != 0)
                || pkg == null || pkg.isEmpty()
                || uid <= 0
                || token == null || token.length() < 32
                || apkFp == null || apkFp.isEmpty()) {
            Log.e(TAG, "Invalid broker arguments or uid=" + myUid);
            System.exit(1);
            return;
        }

        try {
            if (Looper.getMainLooper() == null) {
                Looper.prepareMainLooper();
            }
            Context shell = ShellAttribution.ensureShellContext();
            SimpBrokerMain daemon = new SimpBrokerMain(pkg, uid, token, apkFp, shell);
            if (!daemon.deliverBinderWithInitialRetry()) {
                Log.e(TAG, "Initial binder handshake with " + pkg + " (user " + daemon.ownerUserId + ") failed; exiting");
                System.exit(1);
                return;
            }
            daemon.scheduleWatchdog();
            Looper.loop();
            System.exit(0);
        } catch (Throwable t) {
            Log.e(TAG, "Fatal error in SimpBrokerMain", t);
            System.exit(1);
        }
    }

    private boolean deliverBinderWithInitialRetry() {
        for (int attempt = 1; attempt <= 6; attempt++) {
            DeliveryOutcome outcome = sendBinderToOwner();
            if (outcome == DeliveryOutcome.ACCEPTED) {
                return true;
            }
            if (outcome == DeliveryOutcome.SUPERSEDED) {
                return false;
            }
            try {
                Thread.sleep(250L * attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private enum DeliveryOutcome {
        ACCEPTED,
        SUPERSEDED,
        TRANSIENT_FAILURE
    }

    private DeliveryOutcome sendBinderToOwner() {
        try {
            Bundle extras = new Bundle();
            extras.putBinder(PrivilegedBinderProvider.EXTRA_BROKER_BINDER, broker.asBinder());
            extras.putString(PrivilegedBinderProvider.EXTRA_LAUNCH_TOKEN, launchToken);
            extras.putString(PrivilegedBinderProvider.EXTRA_APK_FINGERPRINT, apkFingerprint);

            Bundle reply = callOwnerProvider(extras);
            if (reply == null) {
                return DeliveryOutcome.TRANSIENT_FAILURE;
            }
            if (reply.getBoolean(PrivilegedBinderProvider.EXTRA_SUPERSEDED, false)) {
                Log.i(TAG, "Superseded by newer broker token or APK upgrade; exiting");
                return DeliveryOutcome.SUPERSEDED;
            }
            IBinder appBinder = reply.getBinder(PrivilegedBinderProvider.EXTRA_APP_BINDER);
            if (appBinder != null && appBinder.pingBinder()) {
                linkedAppBinder = appBinder;
                try {
                    appBinder.linkToDeath(() -> {
                        if (linkedAppBinder == appBinder) {
                            linkedAppBinder = null;
                        }
                    }, 0);
                } catch (Throwable ignored) {
                    linkedAppBinder = null;
                }
                Log.i(TAG, "Registered uid " + Process.myUid() + " broker with "
                        + ownerPackage + " (user " + ownerUserId + ")");
                return DeliveryOutcome.ACCEPTED;
            }
            return DeliveryOutcome.TRANSIENT_FAILURE;
        } catch (Throwable t) {
            Log.w(TAG, "sendBinderToOwner failed: " + t.getMessage());
            return DeliveryOutcome.TRANSIENT_FAILURE;
        }
    }

    interface ProviderClientOps<C> {
        C acquire() throws Throwable;

        Bundle call(C client) throws Throwable;

        void close(C client) throws Throwable;
    }

    interface ExternalProviderFallback {
        Bundle callExternal() throws Exception;
    }

    static <C> Bundle callProviderWithFallback(
            ProviderClientOps<C> clientOps,
            ExternalProviderFallback fallback
    ) throws Exception {
        C client = null;
        try {
            client = clientOps.acquire();
            if (client != null) {
                return clientOps.call(client);
            }
        } catch (Throwable ignored) {
        } finally {
            if (client != null) {
                try {
                    clientOps.close(client);
                } catch (Throwable ignored) {
                }
            }
        }
        return fallback.callExternal();
    }

    private Bundle callOwnerProvider(Bundle extras) throws Exception {
        String baseAuthority = ownerPackage + ".privileged";
        String qualifiedAuthority = (ownerUserId > 0 ? (ownerUserId + "@") : "") + baseAuthority;
        Uri uri = Uri.parse("content://" + qualifiedAuthority);

        // Use an unstable ContentProviderClient first so ActivityManager never kills SimpBrokerMain
        // if the owning app process dies or restarts. If acquireUnstableContentProviderClient or
        // call throws (e.g. stricter OEM or work-profile ContentResolver checks) instead of
        // returning null, cleanly fall through to callProviderExternalForUser.
        return callProviderWithFallback(
                new ProviderClientOps<ContentProviderClient>() {
                    @Override
                    public ContentProviderClient acquire() {
                        return shellContext.getContentResolver().acquireUnstableContentProviderClient(uri);
                    }

                    @Override
                    public Bundle call(ContentProviderClient client) throws Exception {
                        return client.call(PrivilegedBinderProvider.METHOD_REGISTER_BROKER, null, extras);
                    }

                    @Override
                    public void close(ContentProviderClient client) {
                        client.close();
                    }
                },
                () -> callProviderExternalForUser(baseAuthority, ownerUserId, extras)
        );
    }

    private Bundle callProviderExternalForUser(String baseAuthority, int userId, Bundle extras) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder amBinder = (IBinder) sm.getMethod("getService", String.class).invoke(null, Context.ACTIVITY_SERVICE);
        if (amBinder == null) return null;
        Class<?> amStub = Class.forName("android.app.IActivityManager$Stub");
        Object iam = amStub.getMethod("asInterface", IBinder.class).invoke(null, amBinder);
        if (iam == null) return null;

        Object holder = null;
        for (Method m : iam.getClass().getMethods()) {
            if (!"getContentProviderExternal".equals(m.getName())) continue;
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 4
                    && params[0] == String.class
                    && params[1] == int.class
                    && params[2] == IBinder.class
                    && params[3] == String.class) {
                holder = m.invoke(iam, baseAuthority, userId, null, baseAuthority);
                break;
            } else if (params.length == 3
                    && params[0] == String.class
                    && params[1] == int.class
                    && params[2] == IBinder.class) {
                holder = m.invoke(iam, baseAuthority, userId, null);
                break;
            }
        }
        if (holder == null) return null;

        try {
            Field providerField = holder.getClass().getField("provider");
            Object provider = providerField.get(holder);
            if (provider == null) return null;

            if (Build.VERSION.SDK_INT >= 31) {
                Class<?> attrClass = Class.forName("android.content.AttributionSource");
                Object attr = shellContext.getClass().getMethod("getAttributionSource").invoke(shellContext);
                Method call = provider.getClass().getMethod(
                        "call",
                        attrClass,
                        String.class,
                        String.class,
                        String.class,
                        Bundle.class
                );
                return (Bundle) call.invoke(
                        provider,
                        attr,
                        baseAuthority,
                        PrivilegedBinderProvider.METHOD_REGISTER_BROKER,
                        null,
                        extras
                );
            }
            for (Method m : provider.getClass().getMethods()) {
                if (!"call".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 6 && p[0] == String.class && p[1] == String.class && p[2] == String.class) {
                    return (Bundle) m.invoke(
                            provider,
                            "com.android.shell",
                            null,
                            baseAuthority,
                            PrivilegedBinderProvider.METHOD_REGISTER_BROKER,
                            null,
                            extras
                    );
                } else if (p.length == 5 && p[0] == String.class && p[1] == String.class && p[2] == String.class) {
                    return (Bundle) m.invoke(
                            provider,
                            "com.android.shell",
                            baseAuthority,
                            PrivilegedBinderProvider.METHOD_REGISTER_BROKER,
                            null,
                            extras
                    );
                } else if (p.length == 4 && p[0] == String.class && p[1] == String.class) {
                    return (Bundle) m.invoke(
                            provider,
                            "com.android.shell",
                            PrivilegedBinderProvider.METHOD_REGISTER_BROKER,
                            null,
                            extras
                    );
                }
            }
            return null;
        } finally {
            removeProviderExternalQuietly(iam, baseAuthority, userId);
        }
    }

    private static void removeProviderExternalQuietly(Object iam, String authority, int userId) {
        try {
            Method removeAsUser = iam.getClass().getMethod(
                    "removeContentProviderExternalAsUser",
                    String.class,
                    IBinder.class,
                    int.class
            );
            removeAsUser.invoke(iam, authority, null, userId);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Method remove = iam.getClass().getMethod(
                    "removeContentProviderExternal",
                    String.class,
                    IBinder.class
            );
            remove.invoke(iam, authority, (IBinder) null);
        } catch (Throwable ignored) {
        }
    }

    private void scheduleWatchdog() {
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isOwnerPackageStillInstalled()) {
                    Log.i(TAG, "Owning package " + ownerPackage + " (user " + ownerUserId
                            + ") uninstalled or UID changed; exiting");
                    System.exit(0);
                    return;
                }
                IBinder app = linkedAppBinder;
                if ((app == null || !app.pingBinder()) && isOwnerProcessRunning()) {
                    DeliveryOutcome outcome = sendBinderToOwner();
                    if (outcome == DeliveryOutcome.SUPERSEDED) {
                        System.exit(0);
                        return;
                    }
                }
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
            }
        }, WATCHDOG_INTERVAL_MS);
    }

    private boolean isOwnerPackageStillInstalled() {
        Integer resolvedUid = queryPackageUidViaBinder(ownerPackage, ownerUserId);
        if (resolvedUid != null) {
            return resolvedUid > 0 && resolvedUid == ownerUid;
        }
        try {
            PackageManager pm = shellContext.getPackageManager();
            if (ownerUserId == 0) {
                int currentUid = pm.getPackageUid(ownerPackage, 0);
                return currentUid == ownerUid;
            }
            Method getUidAsUser = PackageManager.class.getMethod("getPackageUidAsUser", String.class, int.class);
            Object uidObj = getUidAsUser.invoke(pm, ownerPackage, ownerUserId);
            return (uidObj instanceof Integer) && ((Integer) uidObj) == ownerUid;
        } catch (PackageManager.NameNotFoundException notFound) {
            return false;
        } catch (InvocationTargetException ite) {
            if (ite.getCause() instanceof PackageManager.NameNotFoundException) {
                return false;
            }
            return true;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static Integer queryPackageUidViaBinder(String packageName, int userId) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder pmBinder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "package");
            if (pmBinder == null) return null;
            Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
            Object ipm = stub.getMethod("asInterface", IBinder.class).invoke(null, pmBinder);
            if (ipm == null) return null;

            if (Build.VERSION.SDK_INT >= 33) {
                Method m = ipm.getClass().getMethod("getPackageUid", String.class, long.class, int.class);
                return (Integer) m.invoke(ipm, packageName, 0L, userId);
            }
            Method m = ipm.getClass().getMethod("getPackageUid", String.class, int.class, int.class);
            return (Integer) m.invoke(ipm, packageName, 0, userId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Checks if the owning app process is currently alive without waking a stopped app. */
    private boolean isOwnerProcessRunning() {
        try {
            ActivityManager am = (ActivityManager) shellContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return false;
            for (ActivityManager.RunningAppProcessInfo info : procs) {
                if (info != null && info.uid == ownerUid) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
