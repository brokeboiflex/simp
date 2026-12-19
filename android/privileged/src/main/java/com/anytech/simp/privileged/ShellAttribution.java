package com.anytech.simp.privileged;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Shared `uid 2000` (`com.android.shell`) `ActivityThread` + `ContextImpl` + `AttributionSource`
 * bootstrap used by both standalone `SimpBrokerMain` (`app_process`) and Shizuku `UserService`.
 */
final class ShellAttribution {
    private static final String TAG = "SIMP-ShellAttr";
    private static Context cachedShellContext;

    private ShellAttribution() {}

    static synchronized Context ensureShellContext() throws Exception {
        if (cachedShellContext != null) {
            return cachedShellContext;
        }
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
        if (thread == null) {
            thread = activityThread.getMethod("systemMain").invoke(null);
        }
        Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        Context packageContext = system.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
        // createPackageContext inherits the caller's operation package ("android"
        // for the system context), even when getPackageName() says shell. Create
        // an independent app context so Android resolves both attribution fields.
        Class<?> contextImpl = Class.forName("android.app.ContextImpl");
        Field packageInfo = contextImpl.getDeclaredField("mPackageInfo");
        packageInfo.setAccessible(true);
        Method createAppContext = contextImpl.getDeclaredMethod(
                "createAppContext",
                activityThread,
                Class.forName("android.app.LoadedApk")
        );
        createAppContext.setAccessible(true);
        Context shell = (Context) createAppContext.invoke(null, thread, packageInfo.get(packageContext));

        // AudioRecord and shell-attributed binder calls read ActivityThread.currentOpPackageName().
        Application attribution = new Application();
        Method attach = Application.class.getDeclaredMethod("attach", Context.class);
        attach.setAccessible(true);
        attach.invoke(attribution, shell);
        Field initial = activityThread.getDeclaredField("mInitialApplication");
        initial.setAccessible(true);
        initial.set(thread, attribution);

        if (!"com.android.shell".equals(activityThread.getMethod("currentOpPackageName").invoke(null))) {
            throw new IllegalStateException("Operation package does not match com.android.shell");
        }
        if (Build.VERSION.SDK_INT >= 31) {
            Class<?> sourceClass = Class.forName("android.content.AttributionSource");
            Object source = sourceClass.getMethod("myAttributionSource").invoke(null);
            if (!"com.android.shell".equals(sourceClass.getMethod("getPackageName").invoke(source))
                    || ((Integer) sourceClass.getMethod("getUid").invoke(source)) != Process.myUid()) {
                throw new IllegalStateException("AttributionSource does not match the broker process");
            }
        }
        Log.i(TAG, "Attribution verified for com.android.shell, uid=" + Process.myUid());
        cachedShellContext = shell;
        return shell;
    }
}
