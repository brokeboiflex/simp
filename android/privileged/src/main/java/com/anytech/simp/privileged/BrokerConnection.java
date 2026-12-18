package com.anytech.simp.privileged;

import android.content.*;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import rikka.shizuku.Shizuku;

public final class BrokerConnection implements ServiceConnection {
    private final Context context;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Shizuku.UserServiceArgs args;
    private boolean binding;
    private long retryAfter;
    private String error;
    private volatile IAudioBroker broker;
    // Shizuku removes a failed startup after 30 seconds without necessarily
    // delivering onServiceDisconnected. Bound our own pending connection too.
    private final Runnable bindTimeout = this::onBindTimeout;
    private void onBindTimeout() {
        if (!binding) return;
        binding = false;
        unbind();
        retryAfter = SystemClock.elapsedRealtime() + 15000;
        error = "Audio service did not start. Restart Shizuku and check device setup requirements";
        changed.run();
    }
    public BrokerConnection(Context context, Runnable changed) { this.context = context; this.changed = changed; }
    public IAudioBroker get() { return broker; }
    public String getStatus() { return error != null ? error : "Connecting privileged audio broker"; }
    /** True after a startup attempt failed, until a later attempt succeeds. */
    public boolean failed() { return error != null; }
    public void bind() {
        if (binding || broker != null || SystemClock.elapsedRealtime() < retryAfter || !Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) return;
        args = new Shizuku.UserServiceArgs(new ComponentName(context.getPackageName(), AudioBroker.class.getName())).daemon(false).processNameSuffix("simp_audio").debuggable(false).version(4);
        binding = true;
        main.postDelayed(bindTimeout, 35000);
        try { Shizuku.bindUserService(args, this); }
        catch (RuntimeException e) {
            main.removeCallbacks(bindTimeout); binding = false; unbind();
            retryAfter = SystemClock.elapsedRealtime() + 15000;
            error = "Unable to start the audio service. Check Shizuku";
            Log.w("SIMP-AudioBroker", error, e); changed.run();
        }
    }
    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
        main.removeCallbacks(bindTimeout);
        binding = false; retryAfter = 0; error = null; broker = IAudioBroker.Stub.asInterface(binder);
        try { binder.linkToDeath(() -> main.post(() -> {
            if (broker != null && broker.asBinder() == binder) { broker = null; binding = false; changed.run(); }
        }), 0); } catch (Exception ignored) { broker = null; }
        changed.run();
    }
    @Override public void onServiceDisconnected(ComponentName name) { main.removeCallbacks(bindTimeout); binding = false; broker = null; changed.run(); }
    private void unbind() {
        if (args != null && Shizuku.pingBinder()) try { Shizuku.unbindUserService(args, this, true); } catch (Exception ignored) {}
        args = null;
    }
    public void close() {
        main.removeCallbacks(bindTimeout);
        try { if (broker != null) broker.stopAudio(); } catch (Exception ignored) {}
        unbind();
        broker = null; binding = false; retryAfter = 0; error = null;
    }
}
