package com.loez.cliprelay;

import com.loez.cliprelay.IShizukuClipSink;

interface IShizukuClipMonitor {
    void start(IShizukuClipSink sink, boolean skipSensitive) = 1;
    void setSkipSensitive(boolean skipSensitive) = 2;
    void destroy() = 16777114;
}
