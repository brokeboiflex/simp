package com.anytech.simp.privileged;

import android.content.Context;
import android.media.*;
import android.os.*;
import android.os.Process;
import android.util.Log;
import com.google.gson.JsonObject;
import java.io.*;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs ONLY inside a Shizuku UserService (shell identity), never the app process. */
public final class AudioBroker extends IAudioBroker.Stub {
    private final int ownerUid;
    private final Context shell;
    private final AudioManager audio;
    private AudioRecord record;
    private AudioTrack track;
    private ParcelFileDescriptor pipe;
    private ParcelFileDescriptor capturePipe, playbackPipe;
    private final AtomicBoolean running = new AtomicBoolean();
    private boolean previousMute, muteApplied;
    // Route that last started; tried first so a vendor's failing route costs one attempt per broker.
    private boolean preferDirect;
    private volatile long generation;
    private Thread capture, playback;
    public AudioBroker(Context context) throws Exception {
        ownerUid = context.getApplicationInfo().uid;
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
        if (thread == null) thread = activityThread.getMethod("systemMain").invoke(null);
        Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        Context packageContext = system.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
        // createPackageContext inherits the caller's operation package ("android"
        // for the system context), even when getPackageName() says shell. Create
        // an independent app context so Android resolves both attribution fields.
        Class<?> contextImpl = Class.forName("android.app.ContextImpl");
        java.lang.reflect.Field packageInfo = contextImpl.getDeclaredField("mPackageInfo");
        packageInfo.setAccessible(true);
        Method createAppContext = contextImpl.getDeclaredMethod("createAppContext", activityThread, Class.forName("android.app.LoadedApk"));
        createAppContext.setAccessible(true);
        shell = (Context) createAppContext.invoke(null, thread, packageInfo.get(packageContext));
        // Shizuku creates our Application under UID 2000. AudioRecord on older
        // Android versions reads ActivityThread.currentOpPackageName(), so its
        // attribution must match shell rather than the unprivileged app package.
        android.app.Application attribution = new android.app.Application();
        Method attach = android.app.Application.class.getDeclaredMethod("attach", Context.class);
        attach.setAccessible(true); attach.invoke(attribution, shell);
        java.lang.reflect.Field initial = activityThread.getDeclaredField("mInitialApplication");
        initial.setAccessible(true); initial.set(thread, attribution);
        if (!"com.android.shell".equals(activityThread.getMethod("currentOpPackageName").invoke(null)))
            throw new IllegalStateException("Audio operation package does not match shell");
        if (Build.VERSION.SDK_INT >= 31) {
            Class<?> sourceClass = Class.forName("android.content.AttributionSource");
            Object source = sourceClass.getMethod("myAttributionSource").invoke(null);
            if (!"com.android.shell".equals(sourceClass.getMethod("getPackageName").invoke(source))
                || ((Integer) sourceClass.getMethod("getUid").invoke(source)) != Process.myUid())
                throw new IllegalStateException("Audio attribution does not match the broker process");
        }
        Log.i("SIMP-AudioBroker", "Audio attribution verified for com.android.shell, uid " + Process.myUid());
        audio = (AudioManager) shell.getSystemService(Context.AUDIO_SERVICE);
    }
    private void checkCaller() {
        if (Binder.getCallingUid() != ownerUid) throw new SecurityException("Broker is private to its owning app");
    }
    private AudioDeviceInfo telephony(boolean input) {
        for (AudioDeviceInfo d : audio.getDevices(input ? AudioManager.GET_DEVICES_INPUTS : AudioManager.GET_DEVICES_OUTPUTS))
            if (d.getType() == AudioDeviceInfo.TYPE_TELEPHONY) return d;
        return null;
    }
    @Override public String preflight() {
        checkCaller(); long identity = Binder.clearCallingIdentity();
        try {
            JsonObject result = new JsonObject();
            boolean rx = telephony(true) != null, tx = telephony(false) != null;
            boolean redirect = false;
            if (Build.VERSION.SDK_INT >= 33) try { redirect = (boolean) AudioManager.class.getMethod("isPstnCallAudioInterceptable").invoke(audio); } catch (Exception ignored) {}
            result.addProperty("android", Build.VERSION.SDK_INT); result.addProperty("uid", Process.myUid());
            result.addProperty("telephonyRx", rx); result.addProperty("telephonyTx", tx); result.addProperty("callRedirection", redirect);
            result.addProperty("supported", Build.VERSION.SDK_INT >= 30 && ((rx && tx) || redirect));
            result.addProperty("audioVerified", false);
            result.addProperty("requirement", "An active SIM call is required to verify two-way audio");
            return result.toString();
        } finally { Binder.restoreCallingIdentity(identity); }
    }
    private void releaseAudio() {
        if (record != null) { try { record.stop(); } catch (Exception ignored) {} record.release(); record = null; }
        if (track != null) {
            try {
                AudioDeviceInfo route = track.getRoutedDevice();
                Log.i("SIMP-AudioBroker", "Playback diagnostics: underruns=" + track.getUnderrunCount()
                    + ", playedFrames=" + Integer.toUnsignedLong(track.getPlaybackHeadPosition())
                    + ", bufferFrames=" + track.getBufferSizeInFrames()
                    + ", rate=" + track.getSampleRate() + ", route=" + (route == null ? "none" : route.getType()));
                track.stop();
            } catch (Exception ignored) {}
            track.release(); track = null;
        }
    }
    private void redirected(int sampleRate) throws Exception {
        AudioFormat input = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
        AudioFormat output = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();
        record = (AudioRecord) AudioManager.class.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat.class).invoke(audio, input);
        track = (AudioTrack) AudioManager.class.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class).invoke(audio, output);
    }
    private void direct(int sampleRate) throws Exception {
        AudioDeviceInfo rx = telephony(true), tx = telephony(false);
        if (rx == null || tx == null) throw new IllegalStateException("Vendor image does not expose TELEPHONY_RX and TELEPHONY_TX");
        int frame = sampleRate / 50 * 2;
        AudioRecord.Builder rb = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
            .setBufferSizeInBytes(Math.max(frame * 8, AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)));
        AudioTrack.Builder tb = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(Math.max(frame * 8, AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)));
        // Supply shell attribution directly where the builder exposes setContext.
        for (Object builder : new Object[]{rb, tb}) try { builder.getClass().getMethod("setContext", Context.class).invoke(builder, shell); } catch (NoSuchMethodException ignored) {}
        record = rb.build(); track = tb.build();
        if (!record.setPreferredDevice(rx) || !track.setPreferredDevice(tx)) throw new IllegalStateException("Vendor rejected telephony audio routing");
    }
    private void startDevices(int sampleRate) {
        if (record.getState() != AudioRecord.STATE_INITIALIZED || track.getState() != AudioTrack.STATE_INITIALIZED)
            throw new IllegalStateException("Audio could not initialize");
        // AudioRecord.startRecording() can return normally after native_start
        // fails. Check its state before exposing a working pipe to the app.
        record.startRecording();
        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
            throw new IllegalStateException("Android rejected call audio capture startup");
        track.play();
        if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING)
            throw new IllegalStateException("Android rejected call audio playback startup");
        // Some vendor policies invalidate the redirection track during play().
        // Its Java play state still says PLAYING; the first write reveals the
        // dead native track. Exercise it before committing to this audio route.
        byte[] silence = new byte[sampleRate / 50 * 2];
        int written = track.write(silence, 0, silence.length, AudioTrack.WRITE_NON_BLOCKING);
        if (written != silence.length)
            throw new IllegalStateException("Call audio playback startup write failed: " + written);
    }
    private void startRoute(boolean direct, int sampleRate) throws Exception {
        if (direct) direct(sampleRate); else redirected(sampleRate);
        startDevices(sampleRate);
        preferDirect = direct;
        Log.i("SIMP-AudioBroker", "Started " + (direct ? "direct telephony" : "redirected") + " call audio at " + sampleRate + " Hz");
    }
    @Override public synchronized ParcelFileDescriptor startAudio(int sampleRate) {
        checkCaller();
        if (running.get()) throw new IllegalStateException("Audio is already in use");
        long identity = Binder.clearCallingIdentity();
        ParcelFileDescriptor peer = null;
        try {
            if (sampleRate != 8000 && sampleRate != 16000) throw new IllegalArgumentException("Supported rates: 8000 and 16000");
            if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("Voice requires Android 11 or newer");
            previousMute = audio.isMicrophoneMute();
            muteApplied = true; audio.setMicrophoneMute(true);
            if (Build.VERSION.SDK_INT >= 33) {
                boolean directFirst = preferDirect;
                try { startRoute(directFirst, sampleRate); }
                catch (Exception firstFailure) {
                    Log.w("SIMP-AudioBroker", (directFirst ? "Direct telephony audio failed; trying call redirection" : "Call redirection failed; trying direct telephony audio"), firstFailure);
                    releaseAudio();
                    try { startRoute(!directFirst, sampleRate); }
                    catch (Exception secondFailure) { secondFailure.addSuppressed(firstFailure); throw secondFailure; }
                }
            } else { direct(sampleRate); startDevices(sampleRate); }
            ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair(); pipe = pair[0]; peer = pair[1];
            capturePipe = ParcelFileDescriptor.dup(pipe.getFileDescriptor());
            playbackPipe = ParcelFileDescriptor.dup(pipe.getFileDescriptor());
            running.set(true);
            final long active = ++generation;
            final AudioRecord input = record; final AudioTrack output = track;
            final ParcelFileDescriptor captureEndpoint = capturePipe, playbackEndpoint = playbackPipe;
            capture = new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                try (OutputStream stream = new ParcelFileDescriptor.AutoCloseOutputStream(captureEndpoint)) {
                    byte[] frame = new byte[sampleRate / 50 * 2];
                    while (running.get() && generation == active) {
                        int offset = 0;
                        while (offset < frame.length && running.get() && generation == active) { int read = input.read(frame, offset, frame.length - offset); if (read <= 0) throw new IOException("Call capture stopped: " + read); offset += read; }
                        if (running.get() && generation == active) stream.write(frame);
                    }
                } catch (Exception e) { if (running.get() && generation == active) Log.w("SIMP-AudioBroker", "Call capture stopped", e); }
                finally { closeGeneration(active); }
            }, "SIMP-call-capture");
            playback = new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                try (DataInputStream stream = new DataInputStream(new ParcelFileDescriptor.AutoCloseInputStream(playbackEndpoint))) {
                    byte[] frame = new byte[sampleRate / 50 * 2];
                    while (running.get() && generation == active) { stream.readFully(frame); int offset = 0; while (offset < frame.length && running.get() && generation == active) { int written = output.write(frame, offset, frame.length - offset); if (written <= 0) throw new IOException("Call playback stopped: " + written); offset += written; } }
                } catch (Exception e) { if (running.get() && generation == active) Log.w("SIMP-AudioBroker", "Call playback stopped", e); }
                finally { closeGeneration(active); }
            }, "SIMP-call-playback");
            capture.start(); playback.start(); return peer;
        } catch (Exception e) {
            if (peer != null) try { peer.close(); } catch (IOException ignored) {}
            closeInternal(); throw new IllegalStateException("Call audio unavailable: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        finally { Binder.restoreCallingIdentity(identity); }
    }
    private synchronized void closeGeneration(long active) { if (generation == active) closeInternal(); }
    private synchronized void closeInternal() {
        generation++; running.set(false);
        if (pipe != null) try { android.system.Os.shutdown(pipe.getFileDescriptor(), android.system.OsConstants.SHUT_RDWR); } catch (Exception ignored) {}
        for (ParcelFileDescriptor fd : new ParcelFileDescriptor[]{pipe, capturePipe, playbackPipe}) if (fd != null) try { fd.close(); } catch (IOException ignored) {}
        pipe = capturePipe = playbackPipe = null;
        releaseAudio();
        if (muteApplied) { muteApplied = false; try { audio.setMicrophoneMute(previousMute); } catch (Exception ignored) {} }
    }
    @Override public void stopAudio() { checkCaller(); long identity = Binder.clearCallingIdentity(); try { closeInternal(); } finally { Binder.restoreCallingIdentity(identity); } }
    @Override public void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != ownerUid && caller != 0 && caller != 2000) throw new SecurityException("Not the service owner");
        Binder.clearCallingIdentity(); closeInternal(); System.exit(0);
    }
}
