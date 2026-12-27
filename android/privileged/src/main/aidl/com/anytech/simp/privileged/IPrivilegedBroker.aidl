package com.anytech.simp.privileged;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import com.anytech.simp.privileged.IAudioBroker;

interface IPrivilegedBroker {
    int getUid() = 1;
    String getStatusJson() = 2;
    IAudioBroker getAudioBroker() = 3;
    boolean wakeScreen() = 4;
    String grantSelfPermissions() = 5;
    boolean setAccessibilityComponentEnabled(String componentClassName, boolean enabled) = 6;
    Bundle startScrcpy(in ParcelFileDescriptor serverJarFd, in Bundle options, IBinder clientDeathToken) = 7;
    IBinder getFileSystemService() = 8;
    void truncateFile(String path, long size) = 9;
    String getClipboardText() = 10;
    String[] getClipboardMimeTypes() = 11;
    boolean setClipboardText(String text) = 12;
    String installPackageStream(in ParcelFileDescriptor apkPipeFd, boolean allowDowngrade, boolean grantRuntimePermissions) = 13;
    String uninstallPackage(String packageName, boolean keepData) = 14;
    String launchComponent(String packageName, String className) = 15;
    String configureSmsRateLimit(boolean enabled, int maxCount, int intervalMs, boolean scheduleReboot) = 16;
    boolean scheduleReboot() = 17;
    void destroy() = 16777114;
}
