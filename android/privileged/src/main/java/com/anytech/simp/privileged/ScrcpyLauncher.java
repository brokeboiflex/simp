package com.anytech.simp.privileged;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Hardened {@code uid 2000} launcher and lifecycle manager for {@code scrcpy-server-v3.3.3.jar}.
 *
 * <ul>
 *   <li>Verifies exact SHA-256 ({@link #SCRCPY_JAR_EXPECTED_SHA256}) and length ({@link #SCRCPY_JAR_EXPECTED_BYTES})
 *       in memory before staging into {@code /data/local/tmp/simp-scrcpy-<ownerUid>} ({@code 0700} dir,
 *       symlink-rejected via {@link Os#lstat}, {@code O_CREAT | O_EXCL | O_NOFOLLOW} temp write, {@code 0400},
 *       atomic {@link Os#rename}, and post-rename {@code O_NOFOLLOW} re-verification).</li>
 *   <li>Binds abstract {@link LocalServerSocket} {@code "scrcpy_" + scidHex} BEFORE spawning {@code app_process},
 *       accepts 1 socket ({@code control=false}) or 2 sockets ({@code control=true}) within a bounded timeout,
 *       and closes {@link LocalServerSocket} immediately after accepting.</li>
 *   <li>Links {@code clientDeathToken.linkToDeath(...)}, drains stdout/stderr on a bounded background thread,
 *       bridges streams onto {@link ParcelFileDescriptor#createSocketPair()}, and enforces {@code <= 2}
 *       concurrent sessions by rejecting excess calls without evicting healthy live sessions.</li>
 * </ul>
 */
public final class ScrcpyLauncher {
    private static final String TAG = "SIMP-ScrcpyBroker";

    public static final String SCRCPY_SERVER_VERSION = "3.3.3";
    public static final String SCRCPY_ASSET_NAME = "scrcpy-server-v3.3.3.jar";
    public static final int SCRCPY_JAR_EXPECTED_BYTES = 90_164;
    public static final String SCRCPY_JAR_EXPECTED_SHA256 =
            "7e70323ba7f259649dd4acce97ac4fefbae8102b2c6d91e2e7be613fd5354be0";
    public static final int MAX_CONCURRENT_SESSIONS = 2;

    public static final String OPT_CODEC = "codec";
    public static final String OPT_MAX_SIZE = "maxSize";
    public static final String OPT_MAX_FPS = "maxFps";
    public static final String OPT_BIT_RATE = "bitRate";
    public static final String OPT_CONTROL = "control";
    public static final String OPT_WAKE = "wake";

    public static final String KEY_SESSION = "session";
    public static final String KEY_SCID = "scid";
    public static final String KEY_ERROR = "error";

    private static final long DEFAULT_ACCEPT_TIMEOUT_MS = 5_000L;
    private static final int MAX_DIAGNOSTIC_CHARS = 8_192;
    private static final Pattern SCID_HEX_PATTERN = Pattern.compile("\\A[0-9a-f]{8}\\z");
    private static final Object STAGE_LOCK = new Object();

    private final int ownerUid;
    private final int ownerUserId;
    private final String ownerPackageName;
    private final Context shellContext;
    private final LauncherEnvironment env;
    private final long acceptTimeoutMs;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Object sessionsLock = new Object();
    private final List<ScrcpySessionImpl> activeSessions = new ArrayList<>(MAX_CONCURRENT_SESSIONS);

    ScrcpyLauncher(int ownerUid, int ownerUserId, String ownerPackageName, Context shellContext) {
        this.ownerUid = ownerUid;
        this.ownerUserId = ownerUserId;
        this.ownerPackageName = ownerPackageName;
        this.shellContext = shellContext;
        this.acceptTimeoutMs = DEFAULT_ACCEPT_TIMEOUT_MS;
        this.env = new AndroidLauncherEnvironment();
    }

    ScrcpyLauncher(int ownerUid, LauncherEnvironment env, long acceptTimeoutMs) {
        this.ownerUid = ownerUid;
        this.ownerUserId = ownerUid / 100_000;
        this.ownerPackageName = "com.anytech.simp.test";
        this.shellContext = null;
        this.env = env;
        this.acceptTimeoutMs = Math.max(50L, acceptTimeoutMs);
    }

    /** Generates a positive 31-bit SCID in {@code 1..0x7fffffff}. */
    public static int nextPositiveScid(SecureRandom rng) {
        int value;
        do {
            value = rng.nextInt() & 0x7fffffff;
        } while (value == 0);
        return value;
    }

    /** Formats a positive 31-bit SCID as 8 lowercase hexadecimal digits matching {@code DesktopConnection.java}. */
    public static String formatScidHex(int scid) {
        if (scid <= 0) {
            throw new IllegalArgumentException("scid must be in 1..0x7fffffff: " + scid);
        }
        return String.format(Locale.US, "%08x", scid);
    }

    /** Returns the exact abstract UNIX domain socket name opened by {@code scrcpy-server-v3.3.3}. */
    public static String socketNameForScidHex(String scidHex) {
        if (scidHex == null || !SCID_HEX_PATTERN.matcher(scidHex).matches() || "00000000".equals(scidHex)) {
            throw new IllegalArgumentException("Invalid 8-digit lowercase hex scid: " + scidHex);
        }
        return "scrcpy_" + scidHex;
    }

    /** Computes lowercase hexadecimal SHA-256 over {@code bytes}. */
    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                int v = b & 0xff;
                sb.append(Character.forDigit(v >>> 4, 16));
                sb.append(Character.forDigit(v & 0x0f, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 unavailable", e);
        }
    }

    /**
     * Reads at most {@link #SCRCPY_JAR_EXPECTED_BYTES} + 1 bytes into memory and verifies both
     * exact byte length and SHA-256 digest before returning the verified payload.
     */
    public static byte[] readAndVerifyServerJar(InputStream in) throws IOException {
        if (in == null) {
            throw new SecurityException("Missing scrcpy-server JAR stream");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(SCRCPY_JAR_EXPECTED_BYTES);
        byte[] chunk = new byte[8_192];
        int total = 0;
        int n;
        while ((n = in.read(chunk)) != -1) {
            total += n;
            if (total > SCRCPY_JAR_EXPECTED_BYTES) {
                throw new SecurityException(
                        "Rejected scrcpy-server JAR exceeding expected size (" + SCRCPY_JAR_EXPECTED_BYTES + " bytes)"
                );
            }
            out.write(chunk, 0, n);
        }
        if (total != SCRCPY_JAR_EXPECTED_BYTES) {
            throw new SecurityException(
                    "Rejected scrcpy-server JAR with unexpected size: " + total + " (expected " + SCRCPY_JAR_EXPECTED_BYTES + ")"
            );
        }
        byte[] bytes = out.toByteArray();
        String actualSha = sha256Hex(bytes);
        if (!SCRCPY_JAR_EXPECTED_SHA256.equals(actualSha)) {
            throw new SecurityException("Rejected scrcpy-server JAR with mismatched SHA-256: " + actualSha);
        }
        return bytes;
    }

    /**
     * Builds the validated {@code app_process} command line matching {@code Genymobile/scrcpy} {@code v3.3.3}
     * {@code Options.java} and {@code spec/modules/screen/README.md}.
     */
    public static List<String> buildAppProcessCommand(
            String scidHex,
            String codec,
            int maxSize,
            int maxFps,
            int bitRate,
            boolean control,
            boolean wake
    ) {
        socketNameForScidHex(scidHex);
        if (!"h264".equals(codec) && !"h265".equals(codec)) {
            throw new IllegalArgumentException("Unsupported video codec: " + codec);
        }
        if (maxSize < 240 || maxSize > 4096) {
            throw new IllegalArgumentException("maxSize out of range: " + maxSize);
        }
        if (maxFps < 1 || maxFps > 120) {
            throw new IllegalArgumentException("maxFps out of range: " + maxFps);
        }
        if (bitRate < 100_000 || bitRate > 50_000_000) {
            throw new IllegalArgumentException("bitRate out of range: " + bitRate);
        }
        return Collections.unmodifiableList(Arrays.asList(
                "/system/bin/app_process",
                "/",
                "com.genymobile.scrcpy.Server",
                SCRCPY_SERVER_VERSION,
                "scid=" + scidHex,
                "log_level=info",
                "tunnel_forward=false",
                "video=true",
                "audio=false",
                "control=" + control,
                "video_codec=" + codec,
                "max_size=" + maxSize,
                "max_fps=" + maxFps,
                "video_bit_rate=" + bitRate,
                "power_on=" + wake,
                "send_device_meta=true",
                "send_codec_meta=true",
                "send_frame_meta=true",
                "send_dummy_byte=false",
                "cleanup=false"
        ));
    }

    static final class StartOptions {
        final String codec;
        final int maxSize;
        final int maxFps;
        final int bitRate;
        final boolean control;
        final boolean wake;

        StartOptions(String codec, int maxSize, int maxFps, int bitRate, boolean control, boolean wake) {
            this.codec = codec;
            this.maxSize = maxSize;
            this.maxFps = maxFps;
            this.bitRate = bitRate;
            this.control = control;
            this.wake = wake;
        }
    }

    static final class StartOutcome {
        final ScrcpySessionImpl session;
        final String scidHex;
        final String error;

        private StartOutcome(ScrcpySessionImpl session, String scidHex, String error) {
            this.session = session;
            this.scidHex = scidHex;
            this.error = error;
        }

        static StartOutcome ok(ScrcpySessionImpl session, String scidHex) {
            return new StartOutcome(session, scidHex, null);
        }

        static StartOutcome error(String error) {
            return new StartOutcome(null, null, error);
        }
    }

    interface JarByteSource extends Closeable {
        InputStream openStream() throws Exception;
    }

    interface ClientDeathHandle {
        boolean isAlive();

        boolean linkToDeath(Runnable onDeath);

        void unlinkToDeath(Runnable onDeath);
    }

    interface DupHandle extends Closeable {
        InputStream openInputStream() throws IOException;

        OutputStream openOutputStream() throws IOException;

        void shutdownRdWr();
    }

    interface BrokerSocketEndpoint extends Closeable {
        DupHandle dup() throws IOException;

        void shutdownRdWr();
    }

    interface SocketPairResources {
        BrokerSocketEndpoint brokerEndpoint();

        Closeable clientCloseable();

        ParcelFileDescriptor clientPfdOrNull();
    }

    interface LocalStreamSocket extends Closeable {
        InputStream openInputStream() throws IOException;

        OutputStream openOutputStream() throws IOException;

        void shutdownAndClose();
    }

    interface ListeningChannel extends Closeable {
        LocalStreamSocket accept() throws IOException;

        void shutdownAndClose();
    }

    interface ChildProcessHandle {
        InputStream getCombinedOutput();

        boolean isAlive();

        void destroyForcibly();

        void closeStreamsQuietly();
    }

    interface LauncherEnvironment {
        String stageVerifiedJar(byte[] verifiedJarBytes) throws IOException;

        ListeningChannel bindServerSocket(String abstractSocketName) throws IOException;

        ChildProcessHandle spawnProcess(List<String> cmd, String stagedJarPath) throws IOException;

        SocketPairResources createSocketPair() throws IOException;

        long monotonicMillis();
    }

    Bundle startScrcpy(final ParcelFileDescriptor serverJarFd, Bundle options, final IBinder clientDeathToken) {
        try {
            if (options == null) {
                throw new IllegalArgumentException("Scrcpy options bundle is required");
            }
            if (clientDeathToken == null || !clientDeathToken.pingBinder()) {
                throw new IllegalArgumentException("Live clientDeathToken binder is required");
            }

            StartOptions parsed = new StartOptions(
                    options.getString(OPT_CODEC, "h264"),
                    options.getInt(OPT_MAX_SIZE, 1280),
                    options.getInt(OPT_MAX_FPS, 30),
                    options.getInt(OPT_BIT_RATE, 4_000_000),
                    options.getBoolean(OPT_CONTROL, true),
                    options.getBoolean(OPT_WAKE, true)
            );

            StartOutcome outcome = startScrcpyInternal(
                    createAndroidJarSource(serverJarFd),
                    parsed,
                    new BinderClientDeathHandle(clientDeathToken)
            );

            Bundle reply = new Bundle();
            if (outcome.error != null) {
                reply.putString(KEY_ERROR, outcome.error);
            } else {
                reply.putBinder(KEY_SESSION, outcome.session.asBinder());
                reply.putString(KEY_SCID, outcome.scidHex);
            }
            return reply;
        } finally {
            closeQuietly(serverJarFd);
        }
    }

    StartOutcome startScrcpyInternal(JarByteSource jarSource, StartOptions options, ClientDeathHandle deathHandle) {
        try {
            if (options == null) {
                throw new IllegalArgumentException("Scrcpy options bundle is required");
            }
            if (deathHandle == null || !deathHandle.isAlive()) {
                throw new IllegalArgumentException("Live clientDeathToken binder is required");
            }

            // Validate option bounds before touching filesystem or spawning processes.
            buildAppProcessCommand(
                    "00000001",
                    options.codec,
                    options.maxSize,
                    options.maxFps,
                    options.bitRate,
                    options.control,
                    options.wake
            );

            if (jarSource == null) {
                throw new SecurityException("Missing scrcpy-server JAR stream");
            }
            byte[] verifiedJarBytes;
            try (InputStream in = jarSource.openStream()) {
                verifiedJarBytes = readAndVerifyServerJar(in);
            }

            if (!hasAvailableSessionSlot()) {
                return StartOutcome.error(
                        "Maximum concurrent scrcpy sessions (" + MAX_CONCURRENT_SESSIONS + ") reached"
                );
            }

            String stagedJarPath = env.stageVerifiedJar(verifiedJarBytes);
            return launchSession(stagedJarPath, options, deathHandle);
        } catch (SecurityException | IllegalArgumentException e) {
            throw e;
        } catch (Throwable t) {
            Log.w(TAG, "startScrcpy failed", t);
            String msg = t.getMessage();
            return StartOutcome.error((msg == null || msg.trim().isEmpty()) ? t.getClass().getSimpleName() : msg);
        } finally {
            closeQuietly(jarSource);
        }
    }

    int activeSessionCount() {
        List<ScrcpySessionImpl> dead = new ArrayList<>(1);
        int count;
        synchronized (sessionsLock) {
            collectDeadLocked(dead);
            count = activeSessions.size();
        }
        for (ScrcpySessionImpl d : dead) {
            d.stopInternal(true);
        }
        return count;
    }

    void stopAll() {
        List<ScrcpySessionImpl> snapshot;
        synchronized (sessionsLock) {
            snapshot = new ArrayList<>(activeSessions);
            activeSessions.clear();
        }
        for (ScrcpySessionImpl session : snapshot) {
            session.stopInternal(true);
        }
    }

    private JarByteSource createAndroidJarSource(final ParcelFileDescriptor serverJarFd) {
        return new JarByteSource() {
            private final AtomicBoolean closed = new AtomicBoolean(false);

            @Override
            public InputStream openStream() throws Exception {
                if (serverJarFd != null) {
                    return new ParcelFileDescriptor.AutoCloseInputStream(serverJarFd);
                }
                Context pkgCtx = resolveOwnerPackageContext();
                return pkgCtx.getAssets().open(SCRCPY_ASSET_NAME);
            }

            @Override
            public void close() {
                if (closed.compareAndSet(false, true)) {
                    closeQuietly(serverJarFd);
                }
            }
        };
    }

    private Context resolveOwnerPackageContext() throws Exception {
        if (ownerUserId > 0) {
            try {
                Method of = UserHandle.class.getMethod("of", int.class);
                Object userHandle = of.invoke(null, ownerUserId);
                Method createAsUser = Context.class.getMethod(
                        "createPackageContextAsUser",
                        String.class,
                        int.class,
                        UserHandle.class
                );
                Object ctx = createAsUser.invoke(shellContext, ownerPackageName, 0, userHandle);
                if (ctx instanceof Context) {
                    return (Context) ctx;
                }
            } catch (Throwable ignored) {
            }
        }
        return shellContext.createPackageContext(ownerPackageName, 0);
    }

    private String stageVerifiedJarOnAndroid(byte[] verifiedJarBytes) throws IOException {
        synchronized (STAGE_LOCK) {
            int myUid = Process.myUid();
            String dirPath = "/data/local/tmp/simp-scrcpy-" + ownerUid;
            ensurePrivateStagingDirectory(dirPath, myUid);

            String finalPath = dirPath + "/" + SCRCPY_ASSET_NAME;
            if (isExistingStagedJarValid(finalPath, myUid)) {
                return finalPath;
            }

            String tmpPath = dirPath + "/.scrcpy-" + formatScidHex(nextPositiveScid(secureRandom)) + ".tmp";
            FileDescriptor tmpFd = null;
            boolean renamed = false;
            try {
                tmpFd = Os.open(
                        tmpPath,
                        OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW | cloexecFlag(),
                        0400
                );
                writeAll(tmpFd, verifiedJarBytes);
                Os.fsync(tmpFd);
                Os.fchmod(tmpFd, 0400);
                Os.close(tmpFd);
                tmpFd = null;

                Os.rename(tmpPath, finalPath);
                renamed = true;
            } catch (ErrnoException e) {
                throw new IOException("Failed to stage verified scrcpy-server JAR: " + e.getMessage(), e);
            } finally {
                if (tmpFd != null) {
                    try {
                        Os.close(tmpFd);
                    } catch (ErrnoException ignored) {
                    }
                }
                if (!renamed) {
                    try {
                        Os.remove(tmpPath);
                    } catch (ErrnoException ignored) {
                    }
                }
            }

            if (!isExistingStagedJarValid(finalPath, myUid)) {
                try {
                    Os.remove(finalPath);
                } catch (ErrnoException ignored) {
                }
                throw new SecurityException("Post-stage verification failed for " + finalPath);
            }
            return finalPath;
        }
    }

    private static void ensurePrivateStagingDirectory(String dirPath, int expectedUid) throws IOException {
        try {
            StructStat st = lstatOrNull(dirPath);
            if (st != null) {
                if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                    if (st.st_uid != expectedUid) {
                        throw new SecurityException("Refusing untrusted non-directory at " + dirPath);
                    }
                    Os.remove(dirPath);
                    st = null;
                } else if (st.st_uid != expectedUid) {
                    throw new SecurityException("Refusing directory owned by uid " + st.st_uid + " at " + dirPath);
                }
            }
            if (st == null) {
                Os.mkdir(dirPath, 0700);
            }
            Os.chmod(dirPath, 0700);
            StructStat verified = Os.lstat(dirPath);
            if (OsConstants.S_ISLNK(verified.st_mode)
                    || !OsConstants.S_ISDIR(verified.st_mode)
                    || verified.st_uid != expectedUid
                    || (verified.st_mode & 0777) != 0700) {
                throw new SecurityException("Staging directory failed security check: " + dirPath);
            }
        } catch (ErrnoException e) {
            throw new IOException("Unable to prepare private scrcpy staging directory: " + e.getMessage(), e);
        }
    }

    private static boolean isExistingStagedJarValid(String finalPath, int expectedUid) throws IOException {
        StructStat st = lstatOrNull(finalPath);
        if (st == null) {
            return false;
        }
        if (OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISREG(st.st_mode)) {
            if (st.st_uid == expectedUid) {
                try {
                    Os.remove(finalPath);
                } catch (ErrnoException ignored) {
                }
            }
            throw new SecurityException("Refusing symlink or non-regular file at " + finalPath);
        }
        if (st.st_uid != expectedUid || (st.st_mode & 0777) != 0400 || st.st_size != SCRCPY_JAR_EXPECTED_BYTES) {
            try {
                Os.remove(finalPath);
            } catch (ErrnoException ignored) {
            }
            return false;
        }
        FileDescriptor fd = null;
        try {
            fd = Os.open(finalPath, OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | cloexecFlag(), 0);
            StructStat fst = Os.fstat(fd);
            if (!OsConstants.S_ISREG(fst.st_mode)
                    || fst.st_uid != expectedUid
                    || (fst.st_mode & 0777) != 0400
                    || fst.st_size != SCRCPY_JAR_EXPECTED_BYTES) {
                return false;
            }
            byte[] buf = readExact(fd, SCRCPY_JAR_EXPECTED_BYTES);
            return SCRCPY_JAR_EXPECTED_SHA256.equals(sha256Hex(buf));
        } catch (Throwable t) {
            return false;
        } finally {
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (ErrnoException ignored) {
                }
            }
        }
    }

    private static int cloexecFlag() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 ? OsConstants.O_CLOEXEC : 0;
    }

    private static StructStat lstatOrNull(String path) throws IOException {
        try {
            return Os.lstat(path);
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) {
                return null;
            }
            throw new IOException("lstat failed on " + path + ": " + e.getMessage(), e);
        }
    }

    private static void writeAll(FileDescriptor fd, byte[] data) throws ErrnoException, IOException {
        int offset = 0;
        while (offset < data.length) {
            int written = Os.write(fd, data, offset, data.length - offset);
            if (written <= 0) {
                throw new IOException("Short write while staging scrcpy-server JAR");
            }
            offset += written;
        }
    }

    private static byte[] readExact(FileDescriptor fd, int expectedLen) throws ErrnoException, IOException {
        byte[] out = new byte[expectedLen];
        int offset = 0;
        while (offset < expectedLen) {
            int n = Os.read(fd, out, offset, expectedLen - offset);
            if (n <= 0) {
                throw new IOException("Unexpected EOF verifying staged JAR");
            }
            offset += n;
        }
        byte[] extra = new byte[1];
        int tail = Os.read(fd, extra, 0, 1);
        if (tail > 0) {
            throw new IOException("Staged JAR exceeded expected length");
        }
        return out;
    }

    private boolean hasAvailableSessionSlot() {
        List<ScrcpySessionImpl> dead = new ArrayList<>(1);
        boolean hasSlot;
        synchronized (sessionsLock) {
            collectDeadLocked(dead);
            hasSlot = activeSessions.size() < MAX_CONCURRENT_SESSIONS;
        }
        for (ScrcpySessionImpl d : dead) {
            d.stopInternal(true);
        }
        return hasSlot;
    }

    private void collectDeadLocked(List<ScrcpySessionImpl> outDead) {
        for (int i = activeSessions.size() - 1; i >= 0; i--) {
            ScrcpySessionImpl s = activeSessions.get(i);
            if (!s.isAliveInternal()) {
                activeSessions.remove(i);
                outDead.add(s);
            }
        }
    }

    private void unregisterSession(ScrcpySessionImpl session) {
        synchronized (sessionsLock) {
            activeSessions.remove(session);
        }
    }

    private StartOutcome launchSession(
            String stagedJarPath,
            StartOptions options,
            ClientDeathHandle clientDeathHandle
    ) throws IOException {
        String scidHex = null;
        ListeningChannel serverSocket = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            scidHex = formatScidHex(nextPositiveScid(secureRandom));
            try {
                serverSocket = env.bindServerSocket(socketNameForScidHex(scidHex));
                break;
            } catch (IOException bindErr) {
                if (attempt == 2) {
                    throw bindErr;
                }
            }
        }

        final String activeScid = scidHex;
        final ListeningChannel listeningSocket = serverSocket;
        final boolean control = options.control;
        List<String> cmd = buildAppProcessCommand(
                activeScid,
                options.codec,
                options.maxSize,
                options.maxFps,
                options.bitRate,
                control,
                options.wake
        );

        ChildProcessHandle child = null;
        LocalStreamSocket videoLocal = null;
        LocalStreamSocket controlLocal = null;
        SocketPairResources videoPair = null;
        SocketPairResources controlPair = null;
        boolean handedOff = false;

        try {
            child = env.spawnProcess(cmd, stagedJarPath);

            final DiagnosticBuffer diagnostics = new DiagnosticBuffer(MAX_DIAGNOSTIC_CHARS);
            final ChildProcessHandle startedChild = child;
            Thread logThread = new Thread(() -> drainProcessOutput(startedChild, activeScid, diagnostics),
                    "scrcpy-log-" + activeScid);
            logThread.setDaemon(true);
            logThread.start();

            final AtomicReference<LocalStreamSocket> acceptedVideo = new AtomicReference<>();
            final AtomicReference<LocalStreamSocket> acceptedControl = new AtomicReference<>();
            final AtomicReference<Throwable> acceptError = new AtomicReference<>();
            final CountDownLatch acceptLatch = new CountDownLatch(1);

            Thread acceptThread = new Thread(() -> {
                LocalStreamSocket v = null;
                LocalStreamSocket c = null;
                try {
                    v = listeningSocket.accept();
                    if (control) {
                        c = listeningSocket.accept();
                    }
                    acceptedVideo.set(v);
                    acceptedControl.set(c);
                } catch (Throwable t) {
                    if (v != null) v.shutdownAndClose();
                    if (c != null) c.shutdownAndClose();
                    acceptError.set(t);
                } finally {
                    listeningSocket.shutdownAndClose();
                    acceptLatch.countDown();
                }
            }, "scrcpy-accept-" + activeScid);
            acceptThread.setDaemon(true);
            acceptThread.start();

            long deadline = env.monotonicMillis() + acceptTimeoutMs;
            boolean accepted = false;
            while (env.monotonicMillis() < deadline) {
                if (acceptLatch.await(20L, TimeUnit.MILLISECONDS)) {
                    accepted = true;
                    break;
                }
                if (!child.isAlive()) {
                    accepted = acceptLatch.await(120L, TimeUnit.MILLISECONDS);
                    break;
                }
            }

            if (!accepted || acceptError.get() != null || acceptedVideo.get() == null
                    || (control && acceptedControl.get() == null)) {
                listeningSocket.shutdownAndClose();
                child.destroyForcibly();
                child.closeStreamsQuietly();
                try {
                    logThread.join(250L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                LocalStreamSocket staleVideo = acceptedVideo.getAndSet(null);
                if (staleVideo != null) staleVideo.shutdownAndClose();
                LocalStreamSocket staleControl = acceptedControl.getAndSet(null);
                if (staleControl != null) staleControl.shutdownAndClose();
                String diag = diagnostics.summary();
                return StartOutcome.error(
                        diag.isEmpty()
                                ? "scrcpy-server did not connect local sockets within " + acceptTimeoutMs + " ms"
                                : "scrcpy-server startup failed: " + diag
                );
            }

            // Ensure listening socket is closed immediately so no local process can inject extra connections.
            listeningSocket.shutdownAndClose();

            videoLocal = acceptedVideo.get();
            controlLocal = acceptedControl.get();
            videoPair = env.createSocketPair();
            if (control) {
                controlPair = env.createSocketPair();
            }

            ScrcpySessionImpl session = new ScrcpySessionImpl(
                    ownerUid,
                    this,
                    activeScid,
                    child,
                    diagnostics,
                    videoLocal,
                    controlLocal,
                    videoPair.brokerEndpoint(),
                    videoPair.clientCloseable(),
                    videoPair.clientPfdOrNull(),
                    controlPair != null ? controlPair.brokerEndpoint() : null,
                    controlPair != null ? controlPair.clientCloseable() : null,
                    controlPair != null ? controlPair.clientPfdOrNull() : null,
                    clientDeathHandle
            );

            if (!session.linkClientDeath()) {
                session.stopInternal(true);
                handedOff = true;
                return StartOutcome.error("Client process died during scrcpy session startup");
            }

            List<ScrcpySessionImpl> prunedDead = new ArrayList<>(1);
            boolean slotReserved = false;
            synchronized (sessionsLock) {
                collectDeadLocked(prunedDead);
                if (activeSessions.size() < MAX_CONCURRENT_SESSIONS) {
                    activeSessions.add(session);
                    slotReserved = true;
                }
            }
            for (ScrcpySessionImpl dead : prunedDead) {
                dead.stopInternal(true);
            }
            if (!slotReserved) {
                // Concurrent startScrcpy call already filled capacity 2: stop ONLY this newly created
                // overflow session rather than evicting any healthy established session.
                session.stopInternal(true);
                handedOff = true;
                return StartOutcome.error(
                        "Maximum concurrent scrcpy sessions (" + MAX_CONCURRENT_SESSIONS + ") reached"
                );
            }

            try {
                session.startPumps();
            } catch (Throwable pumpErr) {
                session.stopInternal(true);
                handedOff = true;
                String msg = pumpErr.getMessage();
                return StartOutcome.error(
                        (msg == null || msg.trim().isEmpty())
                                ? "Failed to start scrcpy stream pumps (" + pumpErr.getClass().getSimpleName() + ")"
                                : msg
                );
            }

            handedOff = true;
            return StartOutcome.ok(session, activeScid);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for scrcpy-server connection", ie);
        } finally {
            listeningSocket.shutdownAndClose();
            if (!handedOff) {
                if (videoLocal != null) {
                    videoLocal.shutdownAndClose();
                }
                if (controlLocal != null) {
                    controlLocal.shutdownAndClose();
                }
                if (videoPair != null) {
                    closeQuietly(videoPair.brokerEndpoint());
                    closeQuietly(videoPair.clientCloseable());
                }
                if (controlPair != null) {
                    closeQuietly(controlPair.brokerEndpoint());
                    closeQuietly(controlPair.clientCloseable());
                }
                if (child != null) {
                    child.destroyForcibly();
                    child.closeStreamsQuietly();
                }
            }
        }
    }

    private static void drainProcessOutput(ChildProcessHandle child, String scidHex, DiagnosticBuffer diagnostics) {
        InputStream stream = child.getCombinedOutput();
        if (stream == null) return;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                diagnostics.appendLine(line);
                if (line.contains("ERROR:") || line.contains("Exception")) {
                    Log.w(TAG, "[" + scidHex + "] " + line);
                } else {
                    Log.d(TAG, "[" + scidHex + "] " + line);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    static final class DiagnosticBuffer {
        private final int maxChars;
        private final StringBuilder all = new StringBuilder();
        private String lastErrorLine;

        DiagnosticBuffer(int maxChars) {
            this.maxChars = Math.max(256, maxChars);
        }

        synchronized void appendLine(String line) {
            if (line == null) return;
            String trimmed = line.trim();
            if (trimmed.isEmpty()) return;
            if (trimmed.contains("ERROR:")) {
                int idx = trimmed.indexOf("ERROR:");
                lastErrorLine = trimmed.substring(idx + "ERROR:".length()).trim();
            } else if (lastErrorLine == null && (trimmed.contains("Exception") || trimmed.contains("Error"))) {
                lastErrorLine = trimmed;
            }
            if (all.length() > 0) {
                all.append(" | ");
            }
            all.append(trimmed);
            if (all.length() > maxChars) {
                all.delete(0, all.length() - maxChars);
            }
        }

        synchronized String summary() {
            if (lastErrorLine != null && !lastErrorLine.isEmpty()) {
                return lastErrorLine;
            }
            return all.toString();
        }
    }

    static final class ScrcpySessionImpl extends IScrcpySession.Stub {
        private final int ownerUid;
        private final ScrcpyLauncher parent;
        private final String scidHex;
        private final ChildProcessHandle child;
        private final DiagnosticBuffer diagnostics;
        private final LocalStreamSocket videoLocal;
        private final LocalStreamSocket controlLocal;
        private final BrokerSocketEndpoint brokerVideoEndpoint;
        private final BrokerSocketEndpoint brokerControlEndpoint;
        private final AtomicReference<Closeable> pendingClientVideoCloseable;
        private final AtomicReference<Closeable> pendingClientControlCloseable;
        private final AtomicReference<ParcelFileDescriptor> pendingClientVideoPfd;
        private final AtomicReference<ParcelFileDescriptor> pendingClientControlPfd;
        private final ClientDeathHandle clientDeathHandle;
        private final Runnable deathCallback;
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private final AtomicBoolean deathLinked = new AtomicBoolean(false);
        private final List<Thread> pumpThreads = new ArrayList<>(4);
        private volatile DupHandle videoEofDupRef;
        private volatile DupHandle ctrlInDupRef;

        ScrcpySessionImpl(
                int ownerUid,
                ScrcpyLauncher parent,
                String scidHex,
                ChildProcessHandle child,
                DiagnosticBuffer diagnostics,
                LocalStreamSocket videoLocal,
                LocalStreamSocket controlLocal,
                BrokerSocketEndpoint brokerVideoEndpoint,
                Closeable clientVideoCloseable,
                ParcelFileDescriptor clientVideoPfd,
                BrokerSocketEndpoint brokerControlEndpoint,
                Closeable clientControlCloseable,
                ParcelFileDescriptor clientControlPfd,
                ClientDeathHandle clientDeathHandle
        ) {
            this.ownerUid = ownerUid;
            this.parent = parent;
            this.scidHex = scidHex;
            this.child = child;
            this.diagnostics = diagnostics;
            this.videoLocal = videoLocal;
            this.controlLocal = controlLocal;
            this.brokerVideoEndpoint = brokerVideoEndpoint;
            this.brokerControlEndpoint = brokerControlEndpoint;
            this.pendingClientVideoCloseable = new AtomicReference<>(clientVideoCloseable);
            this.pendingClientControlCloseable = new AtomicReference<>(clientControlCloseable);
            this.pendingClientVideoPfd = new AtomicReference<>(clientVideoPfd);
            this.pendingClientControlPfd = new AtomicReference<>(clientControlPfd);
            this.clientDeathHandle = clientDeathHandle;
            this.deathCallback = () -> {
                Log.i(TAG, "Owning app binder died; destroying scrcpy session " + scidHex);
                stopInternal(true);
            };
        }

        private void checkCaller() {
            int caller = Binder.getCallingUid();
            if (caller != ownerUid) {
                throw new SecurityException("IScrcpySession is private to its owning app");
            }
        }

        boolean linkClientDeath() {
            if (clientDeathHandle.linkToDeath(deathCallback)) {
                deathLinked.set(true);
                if (clientDeathHandle.isAlive()) {
                    return true;
                }
                unlinkDeathQuietly();
            }
            return false;
        }

        private void unlinkDeathQuietly() {
            if (deathLinked.compareAndSet(true, false)) {
                try {
                    clientDeathHandle.unlinkToDeath(deathCallback);
                } catch (Throwable ignored) {
                }
            }
        }

        private void closePendingClientEndpoints() {
            pendingClientVideoPfd.set(null);
            pendingClientControlPfd.set(null);
            closeQuietly(pendingClientVideoCloseable.getAndSet(null));
            closeQuietly(pendingClientControlCloseable.getAndSet(null));
        }

        private void maybeUnlinkDeathAfterTake() {
            if (stopped.get()
                    && pendingClientVideoCloseable.get() == null
                    && pendingClientControlCloseable.get() == null) {
                unlinkDeathQuietly();
            }
        }

        void startPumps() throws IOException {
            final boolean hasControl = controlLocal != null && brokerControlEndpoint != null;
            DupHandle vOut = null;
            DupHandle vEof = null;
            DupHandle cIn = null;
            DupHandle cOut = null;
            try {
                vOut = brokerVideoEndpoint.dup();
                vEof = brokerVideoEndpoint.dup();
                if (hasControl) {
                    cIn = brokerControlEndpoint.dup();
                    cOut = brokerControlEndpoint.dup();
                }
            } catch (Throwable dupFailed) {
                closeQuietly(vOut);
                closeQuietly(vEof);
                closeQuietly(cIn);
                closeQuietly(cOut);
                if (dupFailed instanceof IOException) {
                    throw (IOException) dupFailed;
                }
                throw new IOException("Failed to dup scrcpy session socket descriptors", dupFailed);
            }

            final DupHandle videoOutDup = vOut;
            final DupHandle videoEofDup = vEof;
            final DupHandle ctrlInDup = cIn;
            final DupHandle ctrlOutDup = cOut;

            Thread videoPump = new Thread(() -> {
                boolean cleanVideoEof = false;
                try (OutputStream out = videoOutDup.openOutputStream();
                     InputStream in = videoLocal.openInputStream()) {
                    byte[] buf = new byte[32_768];
                    int n;
                    while (!stopped.get() && (n = in.read(buf)) != -1) {
                        if (n > 0) {
                            out.write(buf, 0, n);
                            out.flush();
                        }
                    }
                    out.flush();
                    cleanVideoEof = !stopped.get();
                    if (cleanVideoEof) {
                        brokerVideoEndpoint.shutdownRdWr();
                        videoEofDup.shutdownRdWr();
                    }
                } catch (IOException ignored) {
                } finally {
                    stopInternal(!cleanVideoEof);
                }
            }, "scrcpy-video-" + scidHex);
            videoPump.setDaemon(true);

            Thread videoEofWatcher = new Thread(() -> {
                try (InputStream in = videoEofDup.openInputStream()) {
                    byte[] sink = new byte[64];
                    while (!stopped.get() && in.read(sink) != -1) {
                        // Video PFD is simplex scrcpy -> app; EOF signals app closed its video FD or clean video EOF.
                    }
                } catch (IOException ignored) {
                } finally {
                    stopInternal(true);
                }
            }, "scrcpy-eof-" + scidHex);
            videoEofWatcher.setDaemon(true);

            Thread ctrlInPump = null;
            Thread ctrlOutPump = null;
            if (hasControl) {
                ctrlInPump = new Thread(() -> {
                    try (InputStream in = ctrlInDup.openInputStream();
                         OutputStream out = controlLocal.openOutputStream()) {
                        byte[] buf = new byte[8_192];
                        int n;
                        while (!stopped.get() && (n = in.read(buf)) != -1) {
                            if (n > 0) {
                                out.write(buf, 0, n);
                                out.flush();
                            }
                        }
                    } catch (IOException ignored) {
                    } finally {
                        stopInternal(true);
                    }
                }, "scrcpy-ctrl-in-" + scidHex);
                ctrlInPump.setDaemon(true);

                ctrlOutPump = new Thread(() -> {
                    try (OutputStream out = ctrlOutDup.openOutputStream();
                         InputStream in = controlLocal.openInputStream()) {
                        byte[] buf = new byte[8_192];
                        int n;
                        while (!stopped.get() && (n = in.read(buf)) != -1) {
                            if (n > 0) {
                                out.write(buf, 0, n);
                                out.flush();
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }, "scrcpy-ctrl-out-" + scidHex);
                ctrlOutPump.setDaemon(true);
            }

            List<Thread> toStart;
            synchronized (pumpThreads) {
                if (stopped.get()) {
                    closeQuietly(videoOutDup);
                    closeQuietly(videoEofDup);
                    closeQuietly(ctrlInDup);
                    closeQuietly(ctrlOutDup);
                    throw new IOException("Scrcpy session stopped before stream pumps started");
                }
                this.videoEofDupRef = videoEofDup;
                this.ctrlInDupRef = ctrlInDup;
                pumpThreads.add(videoPump);
                pumpThreads.add(videoEofWatcher);
                if (ctrlInPump != null) {
                    pumpThreads.add(ctrlInPump);
                }
                if (ctrlOutPump != null) {
                    pumpThreads.add(ctrlOutPump);
                }
                toStart = new ArrayList<>(pumpThreads);
            }

            DupHandle[] ownedDups = hasControl
                    ? new DupHandle[]{videoOutDup, videoEofDup, ctrlInDup, ctrlOutDup}
                    : new DupHandle[]{videoOutDup, videoEofDup};
            int startedCount = 0;
            try {
                for (int i = 0; i < toStart.size(); i++) {
                    toStart.get(i).start();
                    startedCount = i + 1;
                }
            } catch (Throwable startErr) {
                for (int j = startedCount; j < ownedDups.length; j++) {
                    closeQuietly(ownedDups[j]);
                }
                if (startErr instanceof Error) {
                    throw (Error) startErr;
                }
                throw new IOException("Failed to start scrcpy stream pump threads", startErr);
            }
        }

        boolean isAliveInternal() {
            return !stopped.get() && child.isAlive();
        }

        Closeable takeClientVideoCloseableForTest() {
            pendingClientVideoPfd.set(null);
            Closeable taken = pendingClientVideoCloseable.getAndSet(null);
            maybeUnlinkDeathAfterTake();
            return taken;
        }

        Closeable takeClientControlCloseableForTest() {
            pendingClientControlPfd.set(null);
            Closeable taken = pendingClientControlCloseable.getAndSet(null);
            maybeUnlinkDeathAfterTake();
            return taken;
        }

        List<Thread> snapshotPumpThreadsForTest() {
            synchronized (pumpThreads) {
                return new ArrayList<>(pumpThreads);
            }
        }

        @Override
        public ParcelFileDescriptor takeVideoFd() {
            checkCaller();
            pendingClientVideoCloseable.set(null);
            ParcelFileDescriptor taken = pendingClientVideoPfd.getAndSet(null);
            maybeUnlinkDeathAfterTake();
            return taken;
        }

        @Override
        public ParcelFileDescriptor takeControlFd() {
            checkCaller();
            pendingClientControlCloseable.set(null);
            ParcelFileDescriptor taken = pendingClientControlPfd.getAndSet(null);
            maybeUnlinkDeathAfterTake();
            return taken;
        }

        @Override
        public boolean isAlive() {
            checkCaller();
            return isAliveInternal();
        }

        @Override
        public String getDiagnosticOutput() {
            checkCaller();
            return diagnostics.summary();
        }

        @Override
        public void stop() {
            int caller = Binder.getCallingUid();
            if (caller != ownerUid && caller != 0 && caller != 2000) {
                throw new SecurityException("Not authorized to stop scrcpy session");
            }
            long identity = Binder.clearCallingIdentity();
            try {
                stopInternal(true);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }

        void stopInternal(boolean abrupt) {
            if (abrupt) {
                closePendingClientEndpoints();
            }
            if (!stopped.compareAndSet(false, true)) {
                if (abrupt) {
                    unlinkDeathQuietly();
                }
                return;
            }
            parent.unregisterSession(this);

            if (abrupt
                    || (pendingClientVideoCloseable.get() == null
                    && pendingClientControlCloseable.get() == null)) {
                unlinkDeathQuietly();
            }

            if (brokerVideoEndpoint != null) {
                brokerVideoEndpoint.shutdownRdWr();
            }
            DupHandle vEof = this.videoEofDupRef;
            if (vEof != null) {
                vEof.shutdownRdWr();
            }
            if (brokerControlEndpoint != null) {
                brokerControlEndpoint.shutdownRdWr();
            }
            DupHandle cIn = this.ctrlInDupRef;
            if (cIn != null) {
                cIn.shutdownRdWr();
            }

            if (videoLocal != null) {
                videoLocal.shutdownAndClose();
            }
            if (controlLocal != null) {
                controlLocal.shutdownAndClose();
            }
            closeQuietly(brokerVideoEndpoint);
            closeQuietly(brokerControlEndpoint);

            child.destroyForcibly();
            child.closeStreamsQuietly();

            List<Thread> threads;
            synchronized (pumpThreads) {
                threads = new ArrayList<>(pumpThreads);
                pumpThreads.clear();
            }
            Thread current = Thread.currentThread();
            for (Thread t : threads) {
                if (t != current) {
                    t.interrupt();
                }
            }
        }
    }

    private static final class BinderClientDeathHandle implements ClientDeathHandle {
        private final IBinder binder;
        private IBinder.DeathRecipient recipient;

        BinderClientDeathHandle(IBinder binder) {
            this.binder = binder;
        }

        @Override
        public boolean isAlive() {
            return binder != null && binder.pingBinder();
        }

        @Override
        public synchronized boolean linkToDeath(final Runnable onDeath) {
            try {
                IBinder.DeathRecipient dr = onDeath::run;
                binder.linkToDeath(dr, 0);
                this.recipient = dr;
                return true;
            } catch (RemoteException dead) {
                return false;
            }
        }

        @Override
        public synchronized void unlinkToDeath(Runnable onDeath) {
            IBinder.DeathRecipient dr = this.recipient;
            this.recipient = null;
            if (dr != null) {
                try {
                    binder.unlinkToDeath(dr, 0);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static final class PfdDupHandle implements DupHandle {
        private final ParcelFileDescriptor duped;

        PfdDupHandle(ParcelFileDescriptor duped) {
            this.duped = duped;
        }

        @Override
        public InputStream openInputStream() {
            return new ParcelFileDescriptor.AutoCloseInputStream(duped);
        }

        @Override
        public OutputStream openOutputStream() {
            return new ParcelFileDescriptor.AutoCloseOutputStream(duped);
        }

        @Override
        public void shutdownRdWr() {
            shutdownRdWrQuietly(duped);
        }

        @Override
        public void close() throws IOException {
            duped.close();
        }
    }

    private static final class PfdBrokerEndpoint implements BrokerSocketEndpoint {
        private final ParcelFileDescriptor brokerPfd;

        PfdBrokerEndpoint(ParcelFileDescriptor brokerPfd) {
            this.brokerPfd = brokerPfd;
        }

        @Override
        public DupHandle dup() throws IOException {
            return new PfdDupHandle(ParcelFileDescriptor.dup(brokerPfd.getFileDescriptor()));
        }

        @Override
        public void shutdownRdWr() {
            shutdownRdWrQuietly(brokerPfd);
        }

        @Override
        public void close() throws IOException {
            brokerPfd.close();
        }
    }

    private static final class AndroidLocalStreamSocket implements LocalStreamSocket {
        private final LocalSocket socket;

        AndroidLocalStreamSocket(LocalSocket socket) {
            this.socket = socket;
        }

        @Override
        public InputStream openInputStream() throws IOException {
            return socket.getInputStream();
        }

        @Override
        public OutputStream openOutputStream() throws IOException {
            return socket.getOutputStream();
        }

        @Override
        public void shutdownAndClose() {
            closeLocalSocketQuietly(socket);
        }

        @Override
        public void close() {
            closeLocalSocketQuietly(socket);
        }
    }

    private final class AndroidLauncherEnvironment implements LauncherEnvironment {
        @Override
        public String stageVerifiedJar(byte[] verifiedJarBytes) throws IOException {
            return stageVerifiedJarOnAndroid(verifiedJarBytes);
        }

        @Override
        public ListeningChannel bindServerSocket(String abstractSocketName) throws IOException {
            final LocalServerSocket serverSocket = new LocalServerSocket(abstractSocketName);
            return new ListeningChannel() {
                @Override
                public LocalStreamSocket accept() throws IOException {
                    return new AndroidLocalStreamSocket(serverSocket.accept());
                }

                @Override
                public void shutdownAndClose() {
                    shutdownAndCloseServerSocket(serverSocket);
                }

                @Override
                public void close() {
                    shutdownAndCloseServerSocket(serverSocket);
                }
            };
        }

        @Override
        public ChildProcessHandle spawnProcess(List<String> cmd, String stagedJarPath) throws IOException {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().put("CLASSPATH", stagedJarPath);
            pb.redirectErrorStream(true);
            final java.lang.Process proc = pb.start();
            try {
                proc.getOutputStream().close();
            } catch (Throwable ignored) {
            }
            return new ChildProcessHandle() {
                @Override
                public InputStream getCombinedOutput() {
                    return proc.getInputStream();
                }

                @Override
                public boolean isAlive() {
                    return isProcessAlive(proc);
                }

                @Override
                public void destroyForcibly() {
                    ScrcpyLauncher.destroyProcessForcibly(proc);
                }

                @Override
                public void closeStreamsQuietly() {
                    closeProcessStreamsQuietly(proc);
                }
            };
        }

        @Override
        public SocketPairResources createSocketPair() throws IOException {
            final ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
            final BrokerSocketEndpoint brokerEnd = new PfdBrokerEndpoint(pair[0]);
            final ParcelFileDescriptor clientPfd = pair[1];
            return new SocketPairResources() {
                @Override
                public BrokerSocketEndpoint brokerEndpoint() {
                    return brokerEnd;
                }

                @Override
                public Closeable clientCloseable() {
                    return clientPfd;
                }

                @Override
                public ParcelFileDescriptor clientPfdOrNull() {
                    return clientPfd;
                }
            };
        }

        @Override
        public long monotonicMillis() {
            return SystemClock.elapsedRealtime();
        }
    }

    private static void shutdownAndCloseServerSocket(LocalServerSocket serverSocket) {
        if (serverSocket == null) return;
        try {
            FileDescriptor fd = serverSocket.getFileDescriptor();
            if (fd != null && fd.valid()) {
                shutdownFdRdWrQuietly(fd);
            }
        } catch (Throwable ignored) {
        }
        try {
            serverSocket.close();
        } catch (Throwable ignored) {
        }
    }

    private static void closeLocalSocketQuietly(LocalSocket socket) {
        if (socket == null) return;
        try {
            socket.shutdownInput();
        } catch (Throwable ignored) {
        }
        try {
            socket.shutdownOutput();
        } catch (Throwable ignored) {
        }
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
    }

    private static void shutdownRdWrQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            FileDescriptor fd = pfd.getFileDescriptor();
            if (fd != null && fd.valid()) {
                shutdownFdRdWrQuietly(fd);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void shutdownFdRdWrQuietly(FileDescriptor fd) {
        try {
            Os.shutdown(fd, OsConstants.SHUT_RDWR);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Os.shutdown(fd, OsConstants.SHUT_RD);
        } catch (Throwable ignored) {
        }
        try {
            Os.shutdown(fd, OsConstants.SHUT_WR);
        } catch (Throwable ignored) {
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }

    private static void closeProcessStreamsQuietly(java.lang.Process proc) {
        if (proc == null) return;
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

    private static boolean isProcessAlive(java.lang.Process proc) {
        if (proc == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return proc.isAlive();
        }
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    private static void destroyProcessForcibly(java.lang.Process proc) {
        if (proc == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            proc.destroyForcibly();
            return;
        }
        if (Build.VERSION.SDK_INT == 0) {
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
