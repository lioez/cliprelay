package com.loez.cliprelay;

import android.os.ParcelFileDescriptor;

interface IShizukuClipSink {
    void onReady(int uid);
    void onText(String text);
    void onLargeText(in ParcelFileDescriptor fd, int byteLen);
    void onImageCopied();
    void onError(String reason);
}
