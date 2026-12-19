package com.anytech.simp.privileged;

import android.os.ParcelFileDescriptor;

interface IScrcpySession {
    ParcelFileDescriptor takeVideoFd();
    ParcelFileDescriptor takeControlFd();
    boolean isAlive();
    String getDiagnosticOutput();
    void stop();
}
