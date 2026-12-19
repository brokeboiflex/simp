package com.anytech.simp.privileged;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import com.anytech.simp.privileged.IAudioBroker;

interface IPrivilegedBroker {
    int getUid();
    String getStatusJson();
    IAudioBroker getAudioBroker();
    boolean wakeScreen();
    String grantSelfPermissions();
    boolean setAccessibilityComponentEnabled(String componentClassName, boolean enabled);
    Bundle startScrcpy(in ParcelFileDescriptor serverJarFd, in Bundle options, IBinder clientDeathToken);
    IBinder getFileSystemService();
    void truncateFile(String path, long size);
    String getClipboardText();
    String[] getClipboardMimeTypes();
    boolean setClipboardText(String text);
    String installPackageStream(in ParcelFileDescriptor apkPipeFd, boolean allowDowngrade, boolean grantRuntimePermissions);
    String uninstallPackage(String packageName, boolean keepData);
    void destroy();
}
