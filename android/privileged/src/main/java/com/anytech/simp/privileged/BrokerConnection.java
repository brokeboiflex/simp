package com.anytech.simp.privileged;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * Call-audio broker adapter backed by SIMP's unified [PrivilegedRuntime]
 * (both SIMP's built-in Wireless-ADB [PrivilegedBroker] and external Shizuku's single
 * [PrivilegedBroker] `UserService` fallback, never spawning a duplicate `UserService` process).
 */
public final class BrokerConnection {
    private final Context context;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable runtimeListener = this::onRuntimeChanged;
    private boolean listening;
    private boolean wantBound;
    private volatile String error;
    private volatile IAudioBroker broker;

    public BrokerConnection(Context context, Runnable changed) {
        this.context = context.getApplicationContext();
        this.changed = changed;
    }

    public IAudioBroker get() {
        IAudioBroker current = broker;
        if (current != null && !current.asBinder().pingBinder()) {
            broker = null;
            return null;
        }
        return current;
    }

    public String getStatus() {
        String currentError = error;
        return currentError != null ? currentError : "Connecting privileged audio broker";
    }

    /** True after a startup attempt failed, until a later attempt succeeds. */
    public boolean failed() {
        return error != null;
    }

    public void bind() {
        wantBound = true;
        ensureListening();
        if (get() != null) return;
        tryAttachFromRuntime(false);
    }

    private void onRuntimeChanged() {
        if (!wantBound) return;
        if (get() != null) return;
        boolean stateChanged = tryAttachFromRuntime(true);
        if (stateChanged) {
            changed.run();
        }
    }

    private boolean tryAttachFromRuntime(boolean fromCallback) {
        PrivilegedRuntime runtime = PrivilegedRuntime.get(context);
        IAudioBroker candidate = runtime.getAudioBroker();
        if (candidate != null) {
            IBinder binder = candidate.asBinder();
            if (binder != null && binder.pingBinder()) {
                error = null;
                broker = candidate;
                try {
                    binder.linkToDeath(() -> main.post(() -> {
                        if (broker != null && broker.asBinder() == binder) {
                            broker = null;
                            changed.run();
                        }
                    }), 0);
                    return true;
                } catch (Exception ignored) {
                    broker = null;
                }
            }
        }
        String bindErr = runtime.shizukuBindError();
        boolean errChanged = (bindErr != null && !bindErr.equals(error))
                || (bindErr == null && error != null);
        error = bindErr;
        return fromCallback && errChanged;
    }

    private void ensureListening() {
        if (listening) return;
        listening = true;
        PrivilegedRuntime.get(context).addListener(runtimeListener);
    }

    public void close() {
        wantBound = false;
        if (listening) {
            listening = false;
            PrivilegedRuntime.get(context).removeListener(runtimeListener);
        }
        IAudioBroker current = broker;
        broker = null;
        error = null;
        if (current != null) {
            try {
                current.stopAudio();
            } catch (Exception ignored) {
            }
        }
    }
}
