package com.anytech.simp.privileged;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.VersionedPackage;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Streaming {@code uid 2000} APK installer and package uninstaller for {@link PrivilegedBroker}.
 *
 * <p>{@code PackageInstaller} / {@code PackageInstaller.Session} reflection and synchronous
 * {@code IIntentSender} status delivery are adapted from {@code RikkaApps/Shizuku-API}
 * ({@code PackageInstallerUtils.java}, {@code IIntentSenderAdaptor.java},
 * {@code IntentSenderUtils.java}, MIT), hardened with version-agnostic {@code Binder} + dynamic
 * {@code IIntentSender} proxy dispatch, reliable-pipe {@code checkError()} verification after EOF,
 * authoritative ZIP Central-Directory {@code AndroidManifest.xml} inspection via seekable
 * {@link FileChannel} enforcing SIMP self-package protection prior to commit, and guaranteed
 * {@code session.abandon()} cleanup on failure.
 */
final class PrivilegedPackageInstaller {
    private static final String TAG = "SIMP-PkgInstaller";
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final String IINTENT_SENDER_DESCRIPTOR = "android.content.IIntentSender";
    private static final String STAGED_APK_NAME = "base.apk";
    private static final File DEFAULT_PRIVILEGED_TMP_DIR = new File("/data/local/tmp");
    private static final long COMMIT_TIMEOUT_MS = 90_000L;
    private static final long UNINSTALL_TIMEOUT_MS = 60_000L;

    static final int INSTALL_REPLACE_EXISTING = 0x00000002;
    static final int INSTALL_ALLOW_TEST = 0x00000004;
    static final int INSTALL_REQUEST_DOWNGRADE = 0x00000080;
    static final int INSTALL_GRANT_RUNTIME_PERMISSIONS = 0x00000100;
    static final int INSTALL_ALLOW_DOWNGRADE = 0x00100000;
    static final int INSTALL_ALL_WHITELIST_RESTRICTED_PERMISSIONS = 0x00400000;

    static final int DELETE_KEEP_DATA = 0x00000001;
    static final int DELETE_SYSTEM_APP = 0x00000004;

    interface PipeSource extends Closeable {
        InputStream inputStream();
        void checkError() throws IOException;
    }

    interface ApkStagingTarget {
        OutputStream openWrite(long sizeBytes) throws IOException;
        void fsync(OutputStream out) throws IOException;
        InputStream openRead() throws IOException;
    }

    private final int ownerUid;
    private final int ownerUserId;
    private final String ownerPackageName;
    private final Context shellContext;

    PrivilegedPackageInstaller(int ownerUid, int ownerUserId, String ownerPackageName, Context shellContext) {
        this.ownerUid = ownerUid;
        this.ownerUserId = ownerUserId;
        this.ownerPackageName = ownerPackageName;
        this.shellContext = shellContext;
    }

    static int computeInstallFlags(
            int baseFlags,
            boolean allowDowngrade,
            boolean grantRuntimePermissions,
            int sdkInt
    ) {
        int flags = baseFlags | INSTALL_REPLACE_EXISTING | INSTALL_ALLOW_TEST;
        if (sdkInt >= Build.VERSION_CODES.Q) {
            flags |= INSTALL_ALL_WHITELIST_RESTRICTED_PERMISSIONS;
        }
        if (allowDowngrade) {
            flags |= INSTALL_REQUEST_DOWNGRADE | INSTALL_ALLOW_DOWNGRADE;
        }
        if (grantRuntimePermissions) {
            flags |= INSTALL_GRANT_RUNTIME_PERMISSIONS;
        }
        return flags;
    }

    /**
     * Stages the incoming APK stream from {@code pipeSource} into {@code target}, verifies
     * {@link PipeSource#checkError()} immediately after EOF and before {@code fsync}/{@code commit},
     * and performs authoritative ZIP Central-Directory {@code AndroidManifest.xml} inspection via a
     * seekable {@link FileChannel} prior to commit.
     *
     * <p>On API 27+, streams directly into {@code session.openWrite("base.apk", 0, -1)} and reads
     * back the seekable {@link FileChannel} from {@code session.openRead("base.apk")}
     * ({@code ParcelFileDescriptor.AutoCloseInputStream extends FileInputStream}) with zero extra
     * disk copy. On API 24–26 fallback, stages to a private {@code 0700} non-symlink temp file under
     * {@code /data/local/tmp/simp-pkg-<ownerUid>} (deleted in {@code finally}), inspects its
     * {@link FileChannel}, and copies to {@code session.openWrite}.
     */
    static ApkManifestInspector.ApkMetadata stageAndInspectApk(
            PipeSource pipeSource,
            ApkStagingTarget target,
            boolean useSessionOpenRead,
            File fallbackTmpBaseDir,
            int ownerUid,
            String ownerPackageName
    ) throws IOException {
        if (pipeSource == null || target == null) {
            throw new IllegalArgumentException("pipeSource and target are required");
        }
        File tmpBase = fallbackTmpBaseDir != null ? fallbackTmpBaseDir : DEFAULT_PRIVILEGED_TMP_DIR;

        if (useSessionOpenRead) {
            OutputStream sessionOut = null;
            long totalBytes;
            try {
                sessionOut = target.openWrite(-1L);
                totalBytes = ApkManifestInspector.copyBoundedStream(
                        pipeSource.inputStream(),
                        sessionOut,
                        ApkManifestInspector.MAX_APK_STREAM_BYTES
                );
                // Detect writer-side closeWithError(...) (HTTP truncation, scope revocation, abort)
                // AFTER EOF and BEFORE fsyncing or committing the staged APK.
                pipeSource.checkError();
                sessionOut.flush();
                target.fsync(sessionOut);
                sessionOut.close();
                sessionOut = null;
            } finally {
                if (sessionOut != null) {
                    try {
                        sessionOut.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            try (InputStream stagedIn = target.openRead()) {
                if (stagedIn instanceof FileInputStream) {
                    FileChannel channel = ((FileInputStream) stagedIn).getChannel();
                    long actualSize = channel.size();
                    if (actualSize != totalBytes) {
                        throw new IOException(
                                "Staged APK size mismatch: expected " + totalBytes + " bytes, got " + actualSize
                        );
                    }
                    return ApkManifestInspector.inspectCentralDirectory(channel, ownerPackageName);
                }
                if (stagedIn == null) {
                    throw new IOException("PackageInstaller.Session.openRead returned null");
                }
                try (PrivateTempApk fallbackTemp = createPrivateTempApk(tmpBase, ownerUid)) {
                    long copied = ApkManifestInspector.copyBoundedStream(
                            stagedIn,
                            fallbackTemp.outputStream(),
                            ApkManifestInspector.MAX_APK_STREAM_BYTES
                    );
                    fallbackTemp.outputStream().flush();
                    if (copied != totalBytes) {
                        throw new IOException(
                                "Staged APK fallback copy mismatch: expected " + totalBytes + ", got " + copied
                        );
                    }
                    return ApkManifestInspector.inspectCentralDirectory(fallbackTemp.channel(), ownerPackageName);
                }
            }
        }

        // API 24–26 fallback: stage to private 0700 non-symlink temp file, checkError(), inspect
        // Central Directory via FileChannel, then copy to session.openWrite("base.apk", 0, totalBytes).
        try (PrivateTempApk tempApk = createPrivateTempApk(tmpBase, ownerUid)) {
            OutputStream tempOut = tempApk.outputStream();
            long totalBytes = ApkManifestInspector.copyBoundedStream(
                    pipeSource.inputStream(),
                    tempOut,
                    ApkManifestInspector.MAX_APK_STREAM_BYTES
            );
            pipeSource.checkError();
            tempOut.flush();

            FileChannel channel = tempApk.channel();
            if (channel.size() != totalBytes) {
                throw new IOException(
                        "Temp staged APK size mismatch: expected " + totalBytes + ", got " + channel.size()
                );
            }
            ApkManifestInspector.ApkMetadata meta =
                    ApkManifestInspector.inspectCentralDirectory(channel, ownerPackageName);

            OutputStream sessionOut = null;
            try {
                sessionOut = target.openWrite(totalBytes);
                channel.position(0L);
                InputStream tempIn = Channels.newInputStream(channel);
                long written = ApkManifestInspector.copyBoundedStream(tempIn, sessionOut, totalBytes);
                if (written != totalBytes) {
                    throw new IOException("Incomplete copy to PackageInstaller session");
                }
                sessionOut.flush();
                target.fsync(sessionOut);
                sessionOut.close();
                sessionOut = null;
            } finally {
                if (sessionOut != null) {
                    try {
                        sessionOut.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            return meta;
        }
    }

    String installPackageStream(
            ParcelFileDescriptor apkPipeFd,
            boolean allowDowngrade,
            boolean grantRuntimePermissions
    ) {
        if (apkPipeFd == null) {
            throw new IllegalArgumentException("apkPipeFd is required");
        }

        Object ipi = null;
        PackageInstaller packageInstaller;
        int sessionId = -1;
        PackageInstaller.Session session = null;
        boolean committed = false;

        try {
            Object ipm = getIPackageManager();
            ipi = ipm.getClass().getMethod("getPackageInstaller").invoke(ipm);
            if (ipi == null) {
                return failureJson("IPackageInstaller service unavailable");
            }

            String installerPkg = (Process.myUid() == 0) ? ownerPackageName : SHELL_PACKAGE;
            packageInstaller = createPackageInstaller(ipi, installerPkg, ownerUserId);

            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            int baseFlags = getSessionInstallFlags(params);
            setSessionInstallFlags(
                    params,
                    computeInstallFlags(baseFlags, allowDowngrade, grantRuntimePermissions, Build.VERSION.SDK_INT)
            );

            sessionId = createInstallerSession(ipi, packageInstaller, params, installerPkg, ownerUserId);
            session = openInstallerSession(ipi, packageInstaller, sessionId);
            final PackageInstaller.Session activeSession = session;

            ApkStagingTarget stagingTarget = new ApkStagingTarget() {
                @Override
                public OutputStream openWrite(long sizeBytes) throws IOException {
                    return activeSession.openWrite(STAGED_APK_NAME, 0, sizeBytes);
                }

                @Override
                public void fsync(OutputStream out) throws IOException {
                    activeSession.fsync(out);
                }

                @Override
                public InputStream openRead() throws IOException {
                    return activeSession.openRead(STAGED_APK_NAME);
                }
            };

            // Under uid 2000 (u:r:shell:s0), AOSP SELinux policy (shell.te) grants { write getattr }
            // on apk_tmp_file (/data/app/vmdl*.tmp/base.apk) for session.openWrite, but forbids { read },
            // causing kernel binder_transfer_file to reject session.openRead("base.apk") with
            // FAILED BINDER TRANSACTION / DeadSystemException. Stage through PrivateTempApk (0700,
            // O_NOFOLLOW under /data/local/tmp/simp-pkg-<ownerUid>, shell_data_file) when not uid 0.
            boolean canReadSessionTmpFile =
                    Process.myUid() == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1;
            ApkManifestInspector.ApkMetadata meta;
            try (PipeSource pipeSource = new ParcelFileDescriptorPipeSource(apkPipeFd)) {
                meta = stageAndInspectApk(
                        pipeSource,
                        stagingTarget,
                        canReadSessionTmpFile,
                        DEFAULT_PRIVILEGED_TMP_DIR,
                        ownerUid,
                        ownerPackageName
                );
            }

            // Double-check self-protection invariant prior to commit.
            if (ownerPackageName.equals(meta.packageName)) {
                throw new SecurityException("Refusing to install SIMP's own package: " + meta.packageName);
            }

            SynchronousIntentReceiver receiver = new SynchronousIntentReceiver();
            IntentSender statusSender = receiver.createIntentSender();
            session.commit(statusSender);
            committed = true;

            Intent outcome = receiver.await(COMMIT_TIMEOUT_MS);
            if (outcome == null) {
                return failureJson("Timed out waiting for PackageInstaller commit result after 90 s");
            }

            int status = outcome.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String statusMessage = outcome.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status != PackageInstaller.STATUS_SUCCESS) {
                return failureJson(formatInstallerFailure("Package install failed", status, statusMessage));
            }

            String versionName = meta.versionName;
            Long versionCode = meta.versionCode;
            PackageInfo installedInfo = queryPackageInfoQuietly(ipm, meta.packageName, ownerUserId);
            if (installedInfo != null) {
                if (installedInfo.versionName != null) {
                    versionName = installedInfo.versionName;
                }
                versionCode = extractLongVersionCode(installedInfo);
            }

            JsonObject ok = new JsonObject();
            ok.addProperty("status", "installed");
            ok.addProperty("packageName", meta.packageName);
            if (versionName != null) {
                ok.addProperty("versionName", versionName);
            } else {
                ok.add("versionName", JsonNull.INSTANCE);
            }
            if (versionCode != null) {
                ok.addProperty("versionCode", versionCode);
            }
            ok.addProperty("bytes", meta.totalBytes);
            return ok.toString();
        } catch (SecurityException se) {
            throw se;
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            if (cause instanceof SecurityException && cause.getMessage() != null
                    && cause.getMessage().contains(ownerPackageName)) {
                throw (SecurityException) cause;
            }
            String msg = cause.getMessage();
            if (msg == null || msg.trim().isEmpty()) {
                msg = cause.getClass().getSimpleName();
            }
            return failureJson(msg);
        } finally {
            closeQuietly(apkPipeFd);
            if (!committed) {
                if (session != null) {
                    try {
                        session.abandon();
                    } catch (Throwable t) {
                        abandonSessionByIdQuietly(ipi, sessionId);
                    }
                } else if (sessionId >= 0) {
                    abandonSessionByIdQuietly(ipi, sessionId);
                }
            } else if (session != null) {
                try {
                    session.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static final class ParcelFileDescriptorPipeSource implements PipeSource {
        private final ParcelFileDescriptor pfd;
        private final InputStream in;

        ParcelFileDescriptorPipeSource(ParcelFileDescriptor pfd) {
            this.pfd = pfd;
            this.in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
        }

        @Override
        public InputStream inputStream() {
            return in;
        }

        @Override
        public void checkError() throws IOException {
            pfd.checkError();
        }

        @Override
        public void close() {
            try {
                in.close();
            } catch (IOException ignored) {
            }
            closeQuietly(pfd);
        }
    }

    static final class PrivateTempApk implements Closeable {
        private final File file;
        private final FileDescriptor osFd;
        private final RandomAccessFile raf;
        private final FileOutputStream outStream;
        private final FileInputStream inStream;
        private final FileChannel channel;
        private final boolean alreadyUnlinked;

        PrivateTempApk(File file, FileDescriptor osFd) {
            this(file, osFd, null, false);
        }

        PrivateTempApk(File file, FileDescriptor osFd, boolean alreadyUnlinked) {
            this(file, osFd, null, alreadyUnlinked);
        }

        PrivateTempApk(File file, RandomAccessFile raf) throws IOException {
            this(file, raf.getFD(), raf, false);
        }

        private PrivateTempApk(File file, FileDescriptor fd, RandomAccessFile rafOwner, boolean alreadyUnlinked) {
            if (file == null || fd == null) {
                throw new IllegalArgumentException("file and fd are required");
            }
            this.file = file;
            this.osFd = (rafOwner == null) ? fd : null;
            this.raf = rafOwner;
            this.alreadyUnlinked = alreadyUnlinked;
            // FileOutputStream(fd).getChannel() is always write-only (readable=false) and throws
            // NonReadableChannelException on read; obtain a readable FileChannel via
            // FileInputStream(fd).getChannel() while keeping both streams open until close().
            this.outStream = new FileOutputStream(fd);
            this.inStream = new FileInputStream(fd);
            this.channel = this.inStream.getChannel();
        }

        boolean isAlreadyUnlinked() {
            return alreadyUnlinked;
        }

        OutputStream outputStream() {
            return outStream;
        }

        FileChannel channel() {
            return channel;
        }

        @Override
        public void close() {
            try {
                channel.close();
            } catch (Throwable ignored) {
            }
            try {
                inStream.close();
            } catch (Throwable ignored) {
            }
            try {
                outStream.close();
            } catch (Throwable ignored) {
            }
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
            if (osFd != null && osFd.valid()) {
                try {
                    Os.close(osFd);
                } catch (Throwable ignored) {
                }
            }
            if (!alreadyUnlinked) {
                try {
                    Os.remove(file.getAbsolutePath());
                } catch (Throwable ignored) {
                }
                if (file.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        }
    }

    interface StagingOs {
        StructStat lstat(String path) throws ErrnoException;
        boolean isSymlink(StructStat st);
        boolean isDirectory(StructStat st);
        void mkdir(String path, int mode) throws ErrnoException;
        void chmod(String path, int mode) throws ErrnoException;
        FileDescriptor open(String path, int flags, int mode) throws ErrnoException;
        void remove(String path) throws ErrnoException;
        void close(FileDescriptor fd) throws ErrnoException;
        int myUid();
        int myPid();
        int cloexecFlag();
    }

    private static final StagingOs ANDROID_STAGING_OS = new StagingOs() {
        @Override
        public StructStat lstat(String path) throws ErrnoException {
            return Os.lstat(path);
        }

        @Override
        public boolean isSymlink(StructStat st) {
            return st != null && OsConstants.S_ISLNK(st.st_mode);
        }

        @Override
        public boolean isDirectory(StructStat st) {
            return st != null && OsConstants.S_ISDIR(st.st_mode);
        }

        @Override
        public void mkdir(String path, int mode) throws ErrnoException {
            Os.mkdir(path, mode);
        }

        @Override
        public void chmod(String path, int mode) throws ErrnoException {
            Os.chmod(path, mode);
        }

        @Override
        public FileDescriptor open(String path, int flags, int mode) throws ErrnoException {
            return Os.open(path, flags, mode);
        }

        @Override
        public void remove(String path) throws ErrnoException {
            Os.remove(path);
        }

        @Override
        public void close(FileDescriptor fd) throws ErrnoException {
            Os.close(fd);
        }

        @Override
        public int myUid() {
            return Process.myUid();
        }

        @Override
        public int myPid() {
            return Process.myPid();
        }

        @Override
        public int cloexecFlag() {
            return PrivilegedPackageInstaller.cloexecFlag(Build.VERSION.SDK_INT);
        }
    };

    static int cloexecFlag(int sdkInt) {
        if (sdkInt < Build.VERSION_CODES.O_MR1) {
            return 0;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            return OsConstants.O_CLOEXEC;
        }
        try {
            return OsConstants.class.getField("O_CLOEXEC").getInt(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isStaleStagingApkName(String name) {
        return name != null && name.startsWith("stage-") && name.endsWith(".apk");
    }

    static int sweepStaleStagingFiles(File dir, StagingOs os) {
        if (dir == null) {
            return 0;
        }
        File[] children = dir.listFiles();
        if (children == null || children.length == 0) {
            return 0;
        }
        int removed = 0;
        for (File child : children) {
            if (child == null || !isStaleStagingApkName(child.getName())) {
                continue;
            }
            String childPath = child.getAbsolutePath();
            try {
                StructStat st = os != null ? os.lstat(childPath) : null;
                if (st != null) {
                    if (os.isDirectory(st)) {
                        continue;
                    }
                    os.remove(childPath);
                    removed++;
                } else {
                    if (child.isDirectory()) {
                        continue;
                    }
                    if (child.delete()) {
                        removed++;
                    }
                }
            } catch (Throwable ignored) {
                // Best-effort sweep of orphaned staging files; never fail a new install.
            }
        }
        return removed;
    }

    private static PrivateTempApk createPrivateTempApk(File baseTmpDir, int ownerUid) throws IOException {
        return createPrivateTempApk(baseTmpDir, ownerUid, ANDROID_STAGING_OS);
    }

    static PrivateTempApk createPrivateTempApk(
            File baseTmpDir,
            int ownerUid,
            StagingOs os
    ) throws IOException {
        File dir = new File(baseTmpDir, "simp-pkg-" + ownerUid);
        String dirPath = dir.getAbsolutePath();
        StructStat initialStat = null;
        try {
            initialStat = os.lstat(dirPath);
            if (initialStat == null) {
                // Host JVM unit-test environment (unitTests.returnDefaultValues = true)
                return createJvmFallbackTempApk(dir);
            }
        } catch (ErrnoException ee) {
            if (ee.errno == OsConstants.ENOENT) {
                try {
                    os.mkdir(dirPath, 0700);
                } catch (ErrnoException mkErr) {
                    if (mkErr.errno != OsConstants.EEXIST) {
                        throw new IOException("Unable to create private staging directory: " + dirPath, mkErr);
                    }
                }
            } else {
                throw new IOException("Unable to lstat private staging directory: " + dirPath, ee);
            }
        }

        try {
            StructStat st = initialStat != null ? initialStat : os.lstat(dirPath);
            if (st == null) {
                return createJvmFallbackTempApk(dir);
            }
            if (os.isSymlink(st) || !os.isDirectory(st)) {
                throw new SecurityException("Refusing symlink or non-directory APK staging path: " + dirPath);
            }
            int myUid = os.myUid();
            if (st.st_uid != myUid) {
                throw new SecurityException(
                        "APK staging directory UID mismatch (expected " + myUid + ", got " + st.st_uid + "): " + dirPath
                );
            }
            os.chmod(dirPath, 0700);

            sweepStaleStagingFiles(dir, os);

            String fileName = "stage-" + os.myPid() + "-" + System.nanoTime() + "-"
                    + UUID.randomUUID().toString().replace("-", "") + ".apk";
            File tempFile = new File(dir, fileName);
            int openFlags = OsConstants.O_CREAT
                    | OsConstants.O_EXCL
                    | OsConstants.O_RDWR
                    | OsConstants.O_NOFOLLOW
                    | os.cloexecFlag();
            FileDescriptor fd = os.open(tempFile.getAbsolutePath(), openFlags, 0600);
            boolean unlinked = false;
            try {
                // Immediately unlink after open so even SIGKILL leaves zero staged APK on disk;
                // all subsequent writes, seeks, and reads operate solely on the open fd.
                os.remove(tempFile.getAbsolutePath());
                unlinked = true;
            } catch (ErrnoException ignored) {
            }
            try {
                return new PrivateTempApk(tempFile, fd, unlinked);
            } catch (Throwable t) {
                try {
                    os.close(fd);
                } catch (Throwable ignored) {
                }
                if (!unlinked) {
                    try {
                        os.remove(tempFile.getAbsolutePath());
                    } catch (Throwable ignored) {
                    }
                }
                throw t;
            }
        } catch (ErrnoException ee) {
            throw new IOException("Failed to open secure staging temp APK in " + dirPath, ee);
        }
    }

    private static PrivateTempApk createJvmFallbackTempApk(File dir) throws IOException {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Unable to create fallback staging directory: " + dir);
        }
        //noinspection ResultOfMethodCallIgnored
        dir.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        dir.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        dir.setExecutable(false, false);
        //noinspection ResultOfMethodCallIgnored
        dir.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        dir.setWritable(true, true);
        //noinspection ResultOfMethodCallIgnored
        dir.setExecutable(true, true);

        sweepStaleStagingFiles(dir, null);

        File tempFile = new File(
                dir,
                "stage-" + System.nanoTime() + "-" + UUID.randomUUID().toString().replace("-", "") + ".apk"
        );
        if (!tempFile.createNewFile()) {
            throw new IOException("Fallback staging file already exists: " + tempFile);
        }
        RandomAccessFile raf = new RandomAccessFile(tempFile, "rw");
        return new PrivateTempApk(tempFile, raf);
    }

    String uninstallPackage(String packageName, boolean keepData) {
        if (!ApkManifestInspector.isValidPackageName(packageName)) {
            throw new IllegalArgumentException("Invalid packageName: " + packageName);
        }
        if (ownerPackageName.equals(packageName)) {
            throw new SecurityException("Refusing to uninstall SIMP's own package: " + packageName);
        }

        try {
            Object ipm = getIPackageManager();
            PackageInfo existing = queryPackageInfoQuietly(ipm, packageName, ownerUserId);
            if (existing == null) {
                return failureJson("Package is not installed for user " + ownerUserId + ": " + packageName);
            }

            boolean isSystem = existing.applicationInfo != null
                    && (existing.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                String binderErr = tryUninstallViaBinder(ipm, packageName, keepData, isSystem);
                if (binderErr == null) {
                    return uninstalledJson(packageName, keepData);
                }
                Log.v(TAG, "IPackageInstaller.uninstall fallback to cmd package: " + binderErr);
            }

            List<String> cmd = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cmd.add("cmd");
                cmd.add("package");
            } else {
                cmd.add("pm");
            }
            cmd.add("uninstall");
            if (keepData) {
                cmd.add("-k");
            }
            cmd.add("--user");
            cmd.add(String.valueOf(ownerUserId));
            cmd.add(packageName);

            PrivilegedBroker.ShellExecResult res = PrivilegedBroker.execShellCommand(
                    cmd.toArray(new String[0]),
                    UNINSTALL_TIMEOUT_MS
            );
            String output = res.output == null ? "" : res.output.trim();
            if (res.exitCode == 0 && output.toLowerCase(Locale.ROOT).contains("success")) {
                return uninstalledJson(packageName, keepData);
            }
            return failureJson(output.isEmpty()
                    ? ("Package uninstall failed (exit " + res.exitCode + ")")
                    : output);
        } catch (SecurityException se) {
            throw se;
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            String msg = cause.getMessage();
            return failureJson(msg == null || msg.isEmpty() ? cause.getClass().getSimpleName() : msg);
        }
    }

    private String tryUninstallViaBinder(
            Object ipm,
            String packageName,
            boolean keepData,
            boolean isSystem
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return "API < 26";
        }
        try {
            Object ipi = ipm.getClass().getMethod("getPackageInstaller").invoke(ipm);
            if (ipi == null) {
                return "IPackageInstaller unavailable";
            }
            int flags = 0;
            if (keepData) {
                flags |= DELETE_KEEP_DATA;
            }
            if (isSystem) {
                flags |= DELETE_SYSTEM_APP;
            }

            SynchronousIntentReceiver receiver = new SynchronousIntentReceiver();
            IntentSender sender = receiver.createIntentSender();
            VersionedPackage versioned = new VersionedPackage(
                    packageName,
                    PackageManager.VERSION_CODE_HIGHEST
            );

            Method uninstallMethod = null;
            for (Method m : ipi.getClass().getMethods()) {
                if (!"uninstall".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 5
                        && p[0] == VersionedPackage.class
                        && p[1] == String.class
                        && p[2] == int.class
                        && p[3] == IntentSender.class
                        && p[4] == int.class) {
                    uninstallMethod = m;
                    break;
                }
            }
            if (uninstallMethod == null) {
                return "IPackageInstaller.uninstall overload not found";
            }

            String callerPkg = (Process.myUid() == 0) ? ownerPackageName : SHELL_PACKAGE;
            uninstallMethod.invoke(ipi, versioned, callerPkg, flags, sender, ownerUserId);

            Intent result = receiver.await(UNINSTALL_TIMEOUT_MS);
            if (result == null) {
                return "Timed out waiting for PackageInstaller uninstall result";
            }
            int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_SUCCESS) {
                return null;
            }
            String message = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            return formatInstallerFailure("Package uninstall failed", status, message);
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            return cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
    }

    private static String uninstalledJson(String packageName, boolean keepData) {
        JsonObject ok = new JsonObject();
        ok.addProperty("status", "uninstalled");
        ok.addProperty("packageName", packageName);
        ok.addProperty("keepData", keepData);
        return ok.toString();
    }

    private static String failureJson(String errorMessage) {
        JsonObject err = new JsonObject();
        err.addProperty("status", "failed");
        err.addProperty("error", errorMessage == null || errorMessage.isEmpty() ? "Package operation failed" : errorMessage);
        return err.toString();
    }

    private static String formatInstallerFailure(String prefix, int status, String extraMessage) {
        String label;
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                label = "STATUS_FAILURE_ABORTED";
                break;
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                label = "STATUS_FAILURE_BLOCKED";
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                label = "STATUS_FAILURE_CONFLICT";
                break;
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                label = "STATUS_FAILURE_INCOMPATIBLE";
                break;
            case PackageInstaller.STATUS_FAILURE_INVALID:
                label = "STATUS_FAILURE_INVALID";
                break;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                label = "STATUS_FAILURE_STORAGE";
                break;
            case PackageInstaller.STATUS_PENDING_USER_ACTION:
                label = "STATUS_PENDING_USER_ACTION";
                break;
            default:
                label = "STATUS_FAILURE(" + status + ")";
                break;
        }
        if (extraMessage != null && !extraMessage.trim().isEmpty()) {
            return prefix + " [" + label + "]: " + extraMessage.trim();
        }
        return prefix + " [" + label + "]";
    }

    @SuppressLint("PrivateApi")
    private static Object getIPackageManager() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder pmBinder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "package");
        if (pmBinder == null) {
            throw new IllegalStateException("System package service unavailable");
        }
        Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
        Object ipm = stub.getMethod("asInterface", IBinder.class).invoke(null, pmBinder);
        if (ipm == null) {
            throw new IllegalStateException("IPackageManager interface unavailable");
        }
        return ipm;
    }

    @SuppressLint("PrivateApi")
    private PackageInstaller createPackageInstaller(Object ipi, String installerPackageName, int userId) throws Exception {
        Class<?> ipiClass = Class.forName("android.content.pm.IPackageInstaller");
        String attributionTag = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && shellContext != null) {
            attributionTag = shellContext.getAttributionTag();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Constructor<PackageInstaller> ctor = PackageInstaller.class.getConstructor(
                    ipiClass, String.class, String.class, int.class
            );
            return ctor.newInstance(ipi, installerPackageName, attributionTag, userId);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Constructor<PackageInstaller> ctor = PackageInstaller.class.getConstructor(
                    ipiClass, String.class, int.class
            );
            return ctor.newInstance(ipi, installerPackageName, userId);
        } else {
            Constructor<PackageInstaller> ctor = PackageInstaller.class.getConstructor(
                    Context.class, PackageManager.class, ipiClass, String.class, int.class
            );
            return ctor.newInstance(
                    shellContext,
                    shellContext != null ? shellContext.getPackageManager() : null,
                    ipi,
                    installerPackageName,
                    userId
            );
        }
    }

    private static int createInstallerSession(
            Object ipi,
            PackageInstaller packageInstaller,
            PackageInstaller.SessionParams params,
            String installerPackageName,
            int userId
    ) throws Exception {
        try {
            return packageInstaller.createSession(params);
        } catch (SecurityException se) {
            // Secondary-user fallback: match AOSP PackageManagerShellCommand.doCreateSession(..., null, userId)
            for (Method m : ipi.getClass().getMethods()) {
                if (!"createSession".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 4
                        && p[0] == PackageInstaller.SessionParams.class
                        && p[1] == String.class
                        && p[2] == String.class
                        && p[3] == int.class) {
                    return (Integer) m.invoke(ipi, params, null, null, userId);
                } else if (p.length == 3
                        && p[0] == PackageInstaller.SessionParams.class
                        && p[1] == String.class
                        && p[2] == int.class) {
                    return (Integer) m.invoke(ipi, params, null, userId);
                }
            }
            throw se;
        }
    }

    @SuppressLint("PrivateApi")
    private static PackageInstaller.Session openInstallerSession(
            Object ipi,
            PackageInstaller packageInstaller,
            int sessionId
    ) throws Exception {
        try {
            return packageInstaller.openSession(sessionId);
        } catch (Throwable ignored) {
            Object rawSession = ipi.getClass().getMethod("openSession", int.class).invoke(ipi, sessionId);
            Class<?> sessionIface = Class.forName("android.content.pm.IPackageInstallerSession");
            Constructor<PackageInstaller.Session> ctor = PackageInstaller.Session.class.getConstructor(sessionIface);
            return ctor.newInstance(rawSession);
        }
    }

    private static void abandonSessionByIdQuietly(Object ipi, int sessionId) {
        if (ipi == null || sessionId < 0) return;
        try {
            ipi.getClass().getMethod("abandonSession", int.class).invoke(ipi, sessionId);
        } catch (Throwable ignored) {
        }
    }

    private static int getSessionInstallFlags(PackageInstaller.SessionParams params) throws Exception {
        Field f = PackageInstaller.SessionParams.class.getDeclaredField("installFlags");
        f.setAccessible(true);
        return f.getInt(params);
    }

    private static void setSessionInstallFlags(PackageInstaller.SessionParams params, int flags) throws Exception {
        Field f = PackageInstaller.SessionParams.class.getDeclaredField("installFlags");
        f.setAccessible(true);
        f.setInt(params, flags);
    }

    private static PackageInfo queryPackageInfoQuietly(Object ipm, String packageName, int userId) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Method m = ipm.getClass().getMethod("getPackageInfo", String.class, long.class, int.class);
                return (PackageInfo) m.invoke(ipm, packageName, 0L, userId);
            }
            Method m = ipm.getClass().getMethod("getPackageInfo", String.class, int.class, int.class);
            return (PackageInfo) m.invoke(ipm, packageName, 0, userId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static long extractLongVersionCode(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.getLongVersionCode();
        }
        return info.versionCode;
    }

    private static Throwable unwrapCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur
                && (cur instanceof java.lang.reflect.InvocationTargetException
                || cur instanceof RuntimeException && cur.getMessage() == null)) {
            cur = cur.getCause();
        }
        return cur;
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Synchronous {@code IIntentSender} status receiver adapted from {@code RikkaApps/Shizuku-API}
     * ({@code IIntentSenderAdaptor} / {@code IntentSenderUtils}, MIT) and AOSP
     * {@code PackageManagerShellCommand.LocalIntentReceiver}, implemented via raw {@link Binder}
     * transaction decoding + dynamic {@code IIntentSender} proxy so it works across Android 7–16
     * and custom OEM {@code IIntentSender.send(...)} overloads without hidden-API stub JARs.
     */
    static final class SynchronousIntentReceiver {
        private final LinkedBlockingQueue<Intent> queue = new LinkedBlockingQueue<>(1);

        @SuppressLint("PrivateApi")
        IntentSender createIntentSender() throws Exception {
            final Class<?> iIntentSenderClass = Class.forName(IINTENT_SENDER_DESCRIPTOR);
            final Binder binder = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        data.enforceInterface(IINTENT_SENDER_DESCRIPTOR);
                        data.readInt(); // send result code
                        Intent intent = data.readInt() != 0 ? Intent.CREATOR.createFromParcel(data) : new Intent();
                        offerIntent(intent);
                        if ((flags & IBinder.FLAG_ONEWAY) == 0 && reply != null) {
                            reply.writeNoException();
                            reply.writeInt(0);
                        }
                        return true;
                    }
                    try {
                        return super.onTransact(code, data, reply, flags);
                    } catch (Throwable t) {
                        return false;
                    }
                }
            };

            Object proxy = Proxy.newProxyInstance(
                    iIntentSenderClass.getClassLoader(),
                    new Class<?>[]{iIntentSenderClass},
                    (proxyObj, method, args) -> {
                        String name = method.getName();
                        if ("asBinder".equals(name)) {
                            return binder;
                        }
                        if ("send".equals(name)) {
                            Intent found = null;
                            if (args != null) {
                                for (Object arg : args) {
                                    if (arg instanceof Intent) {
                                        found = (Intent) arg;
                                        break;
                                    }
                                }
                            }
                            offerIntent(found != null ? found : new Intent());
                            if (method.getReturnType() == int.class) {
                                return 0;
                            }
                            return null;
                        }
                        if ("equals".equals(name)) {
                            return args != null && args.length == 1 && proxyObj == args[0];
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(binder);
                        }
                        if ("toString".equals(name)) {
                            return "SimpSynchronousIntentSender";
                        }
                        return null;
                    }
            );
            binder.attachInterface((IInterface) proxy, IINTENT_SENDER_DESCRIPTOR);

            try {
                Constructor<IntentSender> ibinderCtor = IntentSender.class.getConstructor(IBinder.class);
                return ibinderCtor.newInstance(binder);
            } catch (NoSuchMethodException ignored) {
                Constructor<IntentSender> ifaceCtor = IntentSender.class.getConstructor(iIntentSenderClass);
                return ifaceCtor.newInstance(proxy);
            }
        }

        private void offerIntent(Intent intent) {
            queue.offer(intent != null ? intent : new Intent());
        }

        Intent await(long timeoutMs) throws InterruptedException {
            return queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }
}
