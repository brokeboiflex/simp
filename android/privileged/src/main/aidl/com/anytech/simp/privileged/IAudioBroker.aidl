package com.anytech.simp.privileged;
import android.os.ParcelFileDescriptor;
interface IAudioBroker {
    void destroy() = 16777114;
    String preflight() = 1;
    ParcelFileDescriptor startAudio(int sampleRate) = 2;
    void stopAudio() = 3;
}
