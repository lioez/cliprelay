package com.loez.cliprelay;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PersistableBundle;
import android.os.Process;
import androidx.annotation.Keep;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs only as an isolated Shizuku UserService (Shell/Root UID).
 * Holds no network access, no room credentials, and no arbitrary command execution.
 */
@Keep
public class ShizukuClipService extends IShizukuClipMonitor.Stub {
    private static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;
    // Stay well below Binder's 1 MiB transaction buffer; larger texts stream over a pipe.
    private static final int BINDER_TEXT_LIMIT_BYTES = 256 * 1024;
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    private final Context baseContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService pipeWriter = Executors.newSingleThreadExecutor();
    private volatile boolean skipSensitive = true;
    private volatile IShizukuClipSink activeSink;
    private ClipboardManager clipboard;
    private ClipboardManager.OnPrimaryClipChangedListener listener;

    public ShizukuClipService() {
        this.baseContext = null;
    }

    public ShizukuClipService(Context context) {
        this.baseContext = context;
    }

    private Context resolveShellContext() throws Exception {
        Context ctx = baseContext;
        if (ctx == null) {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) thread = at.getMethod("systemMain").invoke(null);
            ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
        }
        final String opPkg = (Process.myUid() == 0) ? "android" : "com.android.shell";
        return new ContextWrapper(ctx.createPackageContext(opPkg, 0)) {
            @Override public String getOpPackageName() { return opPkg; }
            @Override public String getPackageName() { return opPkg; }
        };
    }

    // OriginOS ClipboardManager asks Settings.Global for a UI interaction hint.
    // Non-app Shell/UserService processes fall back to vivo's 7-arg IClipboard signature.
    private ClipData readClip() throws Exception {
        if (!"vivo".equalsIgnoreCase(Build.MANUFACTURER)) return clipboard.getPrimaryClip();
        Class<?> type = Class.forName("android.content.IClipboard");
        Method read;
        try {
            read = type.getMethod("getPrimaryClip", String.class, String.class, String.class,
                    String.class, int.class, int.class, boolean.class);
        } catch (NoSuchMethodException standard) {
            return clipboard.getPrimaryClip();
        }
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "clipboard");
        Object service = Class.forName("android.content.IClipboard$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        String opPkg = (Process.myUid() == 0) ? "android" : "com.android.shell";
        return (ClipData) read.invoke(service, opPkg, null, null, null, 0, 0, false);
    }

    private static boolean isSensitive(ClipDescription description) {
        if (description == null) return false;
        PersistableBundle extras = description.getExtras();
        return extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false);
    }

    private static boolean isImageDescription(ClipDescription description) {
        return description != null && description.hasMimeType("image/*");
    }

    static boolean isOwnIncomingImageUri(String authority, String path) {
        if (!"com.loez.cliprelay.fileprovider".equals(authority) || path == null) return false;
        int slash = path.lastIndexOf('/');
        String name = (slash >= 0) ? path.substring(slash + 1) : path;
        return name.startsWith("cliprelay-incoming.") || name.startsWith("cliprelay-incoming-");
    }

    static boolean isLocalMediaScheme(String scheme) {
        return "content".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme);
    }

    static boolean hasExplicitNonImageMime(ClipDescription description) {
        if (description == null) return false;
        int count = description.getMimeTypeCount();
        if (count == 0) return false;
        for (int i = 0; i < count; i++) {
            String m = description.getMimeType(i);
            if (m == null) continue;
            String lower = m.toLowerCase(java.util.Locale.US);
            if (lower.startsWith("image/")
                    || "text/uri-list".equals(lower)
                    || "application/octet-stream".equals(lower)
                    || "*/*".equals(lower)) {
                return false;
            }
        }
        return true;
    }

    static boolean looksLikeImageUri(String pathOrUri) {
        if (pathOrUri == null || pathOrUri.isEmpty()) return false;
        String lower = pathOrUri.toLowerCase(java.util.Locale.US);
        if (!lower.startsWith("content:") && !lower.startsWith("file:")) return false;
        int q = lower.indexOf('?');
        if (q >= 0) lower = lower.substring(0, q);
        int h = lower.indexOf('#');
        if (h >= 0) lower = lower.substring(0, h);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp")
                || lower.endsWith(".heic") || lower.endsWith(".heif")
                || lower.contains("/images/") || lower.contains("media/external/images");
    }

    private static boolean isOwnIncomingUri(ClipData data) {
        if (data == null || data.getItemCount() == 0) return false;
        ClipData.Item item = data.getItemAt(0);
        if (item == null || item.getUri() == null) return false;
        Uri uri = item.getUri();
        return isOwnIncomingImageUri(uri.getAuthority(), uri.getPath());
    }

    private void onClipChanged() {
        IShizukuClipSink sink = activeSink;
        if (sink == null || clipboard == null) return;
        try {
            boolean skip = skipSensitive;
            ClipDescription description = clipboard.getPrimaryClipDescription();
            if (description == null) return;
            if (skip && isSensitive(description)) return;
            if (isImageDescription(description)) {
                ClipData probe = null;
                try {
                    probe = readClip();
                } catch (Throwable ignored) {
                    // Fall through and let the host app attempt a focused read.
                }
                if (probe != null) {
                    if (skip && isSensitive(probe.getDescription())) return;
                    if (isOwnIncomingUri(probe)) return;
                }
                sink.onImageCopied();
                return;
            }
            ClipData data = readClip();
            if (data == null || data.getItemCount() == 0) return;
            if (skip && isSensitive(data.getDescription())) return;
            ClipData.Item item = data.getItemAt(0);
            if (item == null) return;
            Uri uri = item.getUri();
            if (uri != null && isOwnIncomingImageUri(uri.getAuthority(), uri.getPath())) return;
            CharSequence text = item.getText();
            boolean localUri = uri != null && isLocalMediaScheme(uri.getScheme());
            if (localUri) {
                boolean isImage = isImageDescription(data.getDescription())
                        || looksLikeImageUri(uri.toString())
                        || ((text == null || text.length() == 0)
                            && !hasExplicitNonImageMime(data.getDescription()));
                if (isImage) {
                    sink.onImageCopied();
                    return;
                }
            }
            if (text == null || text.length() == 0) return;
            if (text.length() > MAX_TEXT_BYTES) return;
            String value = text.toString();
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > MAX_TEXT_BYTES) return;
            if (utf8.length <= BINDER_TEXT_LIMIT_BYTES) {
                sink.onText(value);
            } else {
                sendLargeText(sink, utf8);
            }
        } catch (Throwable failed) {
            try {
                sink.onError(failed.getClass().getSimpleName());
            } catch (Throwable ignored) {
                // peer closed
            }
        }
    }

    private void sendLargeText(final IShizukuClipSink sink, final byte[] utf8) throws Exception {
        final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        final ParcelFileDescriptor readEnd = pipe[0];
        final ParcelFileDescriptor writeEnd = pipe[1];
        try {
            sink.onLargeText(readEnd, utf8.length);
        } catch (Throwable err) {
            try { readEnd.close(); } catch (Throwable ignored) {}
            try { writeEnd.close(); } catch (Throwable ignored) {}
            throw err;
        }
        try { readEnd.close(); } catch (Throwable ignored) {}
        pipeWriter.execute(() -> {
            try (ParcelFileDescriptor outFd = writeEnd;
                 FileOutputStream fos = new FileOutputStream(outFd.getFileDescriptor())) {
                fos.write(utf8);
                fos.flush();
            } catch (Throwable ignored) {
                // peer closed pipe
            }
        });
    }

    @Override
    public void start(final IShizukuClipSink sink, final boolean initialSkipSensitive) {
        this.skipSensitive = initialSkipSensitive;
        this.activeSink = sink;
        mainHandler.post(() -> {
            try {
                if (clipboard == null) {
                    Context shell = resolveShellContext();
                    Constructor<ClipboardManager> ctor =
                            ClipboardManager.class.getDeclaredConstructor(Context.class, Handler.class);
                    ctor.setAccessible(true);
                    clipboard = ctor.newInstance(shell, mainHandler);
                }
                if (listener != null) {
                    clipboard.removePrimaryClipChangedListener(listener);
                }
                listener = this::onClipChanged;
                clipboard.addPrimaryClipChangedListener(listener);
                sink.onReady(Process.myUid());
            } catch (Throwable failed) {
                try {
                    sink.onError("start:" + failed.getClass().getSimpleName());
                } catch (Throwable ignored) {
                    // peer closed
                }
            }
        });
    }

    @Override
    public void setSkipSensitive(boolean value) {
        this.skipSensitive = value;
    }

    @Override
    public void destroy() {
        activeSink = null;
        try {
            if (clipboard != null && listener != null) {
                clipboard.removePrimaryClipChangedListener(listener);
            }
        } catch (Throwable ignored) {
            // shutting down
        }
        pipeWriter.shutdownNow();
        System.exit(0);
    }
}
