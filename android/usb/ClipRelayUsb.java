package com.loez.cliprelay.usb;

import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Standalone app_process entry point (uid=2000).
 * No network, files, tokens or command interface.
 * Survives same-signature host APK updates by re-handshaking on EOF with bounded backoff;
 * exits immediately on explicit stop flag (2), package removal, or 10 min disconnect timeout.
 */
public final class ClipRelayUsb {
    private static final String APP = "com.loez.cliprelay";
    private static final int MAGIC = 0x43524231;
    private static final int FLAG_ALLOW_SKIP_SENSITIVE = 1;
    private static final int FLAG_EXPLICIT_STOP = 2;
    private static final int FLAG_ALLOW_INCLUDE_SENSITIVE = 3;
    private static final long MAX_RECONNECT_MS = 10 * 60 * 1000L;

    private final ArrayBlockingQueue<Integer> replies = new ArrayBlockingQueue<>(1);
    private final ExecutorService eventWorker = Executors.newSingleThreadExecutor();
    private final ClipboardManager clipboard;
    private volatile DataOutputStream out;
    private volatile ParcelFileDescriptor currentSocket;

    private ClipRelayUsb(Context context) throws Exception {
        // The system context otherwise attributes reads to android instead of the Shell UID.
        Context shell = new ContextWrapper(context.createPackageContext("com.android.shell", 0)) {
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public String getPackageName() { return "com.android.shell"; }
        };
        var ctor = ClipboardManager.class.getDeclaredConstructor(Context.class, Handler.class);
        ctor.setAccessible(true);
        clipboard = ctor.newInstance(shell, new Handler(Looper.getMainLooper()));
    }

    // OriginOS ClipboardManager asks Settings.Global for a UI interaction hint.
    // app_process has no registered application thread for that provider.
    private ClipData readClip() throws Exception {
        if (!"vivo".equalsIgnoreCase(Build.MANUFACTURER)) return clipboard.getPrimaryClip();
        Class<?> type = Class.forName("android.content.IClipboard");
        java.lang.reflect.Method read;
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
        return (ClipData) read.invoke(service, "com.android.shell", null, null, null, 0, 0, false);
    }

    private void changed() {
        // Keep main Looper non-blocking; execute IPC check and socket I/O on worker thread.
        eventWorker.execute(this::handleChange);
    }

    private void handleChange() {
        DataOutputStream stream = out;
        ParcelFileDescriptor sock = currentSocket;
        if (stream == null || sock == null) return;
        try {
            replies.clear();
            stream.writeInt(0);
            stream.flush();
            Integer permit = replies.poll(4, TimeUnit.SECONDS);
            if (permit == null) {
                forceClose(sock);
                return;
            }
            if (permit == FLAG_EXPLICIT_STOP) {
                System.exit(0);
                return;
            }
            if (permit != FLAG_ALLOW_SKIP_SENSITIVE && permit != FLAG_ALLOW_INCLUDE_SENSITIVE) return;
            boolean skipSensitive = (permit == FLAG_ALLOW_SKIP_SENSITIVE);
            ClipDescription description = clipboard.getPrimaryClipDescription();
            if (description == null) return;
            if (skipSensitive && sensitive(description)) return;
            if (description.hasMimeType("image/*")) {
                ClipData probe = null;
                try {
                    probe = readClip();
                } catch (Exception ignored) {
                    // Fall through and let the host app attempt a focused read.
                }
                if (probe != null) {
                    if (skipSensitive && sensitive(probe.getDescription())) return;
                    if (isOwnIncomingUri(probe)) return;
                }
                stream.writeInt(-1);
                stream.flush();
                return;
            }
            ClipData data = readClip();
            // Transient null clip (race/lock) should skip only this event, not kill the session.
            if (data == null || data.getItemCount() == 0) return;
            if (skipSensitive && sensitive(data.getDescription())) return;
            ClipData.Item item = data.getItemAt(0);
            if (item == null) return;
            Uri uri = item.getUri();
            if (uri != null && isOwnIncomingImageUri(uri)) return;
            CharSequence text = item.getText();
            boolean localUri = uri != null && isLocalMediaScheme(uri.getScheme());
            if (localUri) {
                boolean isImage = (data.getDescription() != null && data.getDescription().hasMimeType("image/*"))
                        || looksLikeImageUri(uri.toString())
                        || ((text == null || text.length() == 0)
                            && !hasExplicitNonImageMime(data.getDescription()));
                if (isImage) {
                    stream.writeInt(-1);
                    stream.flush();
                    return;
                }
            }
            if (text == null || text.length() == 0) return;
            if (text.length() > 2097152) return;
            byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 2097152) return;
            stream.writeInt(bytes.length);
            stream.write(bytes);
            stream.flush();
        } catch (IOException ioError) {
            forceClose(sock);
        } catch (Exception ignored) {
            // Skip transient read errors without stalling the socket.
        }
    }

    private void forceClose(ParcelFileDescriptor sock) {
        if (currentSocket == sock) {
            out = null;
            currentSocket = null;
        }
        try { sock.close(); } catch (IOException ignored) {}
    }

    private static boolean isOwnIncomingUri(ClipData data) {
        if (data == null || data.getItemCount() == 0) return false;
        ClipData.Item item = data.getItemAt(0);
        return item != null && item.getUri() != null && isOwnIncomingImageUri(item.getUri());
    }

    private static boolean isOwnIncomingImageUri(Uri uri) {
        if (!"com.loez.cliprelay.fileprovider".equals(uri.getAuthority())) return false;
        String path = uri.getPath();
        if (path == null) return false;
        int slash = path.lastIndexOf('/');
        String name = (slash >= 0) ? path.substring(slash + 1) : path;
        return name.startsWith("cliprelay-incoming.") || name.startsWith("cliprelay-incoming-");
    }

    private static boolean isLocalMediaScheme(String scheme) {
        return "content".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme);
    }

    private static boolean hasExplicitNonImageMime(ClipDescription desc) {
        if (desc == null) return false;
        int count = desc.getMimeTypeCount();
        if (count == 0) return false;
        for (int i = 0; i < count; i++) {
            String m = desc.getMimeType(i);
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

    private static boolean looksLikeImageUri(String pathOrUri) {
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

    private static boolean sensitive(ClipDescription desc) {
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        return extras != null && extras.getBoolean("android.content.extra.IS_SENSITIVE", false);
    }

    private static ParcelFileDescriptor handshakeOnce(Context ctx) throws Exception {
        int uid;
        try {
            uid = ctx.getPackageManager().getApplicationInfo(APP, 0).uid;
        } catch (PackageManager.NameNotFoundException removed) {
            System.exit(0);
            return null;
        }
        ArrayBlockingQueue<ParcelFileDescriptor> channels = new ArrayBlockingQueue<>(1);
        Binder handshake = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != FIRST_CALL_TRANSACTION || getCallingUid() != uid) return false;
                IBinder callback = data.readStrongBinder();
                Parcel offer = Parcel.obtain();
                Parcel answer = Parcel.obtain();
                try {
                    ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
                    try (ParcelFileDescriptor receiver = pair[1]) {
                        receiver.writeToParcel(offer, 0);
                        if (callback.transact(FIRST_CALL_TRANSACTION, offer, answer, 0)
                                && answer.readInt() == 1 && channels.offer(pair[0])) return true;
                    }
                    pair[0].close();
                } catch (Exception ignored) {
                    return false;
                } finally {
                    offer.recycle();
                    answer.recycle();
                }
                return false;
            }
        };
        Bundle extras = new Bundle();
        extras.putBinder("handshake", handshake);
        Intent request = new Intent(APP + ".USB")
                .setComponent(new ComponentName(APP, APP + ".UsbReceiver"))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtras(extras);
        ctx.createPackageContext("com.android.shell", 0).sendBroadcast(request);
        return channels.poll(3, TimeUnit.SECONDS);
    }

    private static void serveLoop(Context ctx, ClipRelayUsb helper) {
        boolean everConnected = false;
        long disconnectedAt = SystemClock.elapsedRealtime();
        long backoffMs = 500L;
        while (true) {
            ParcelFileDescriptor socket = null;
            boolean established = false;
            try {
                socket = handshakeOnce(ctx);
                if (socket == null) {
                    if (!everConnected) System.exit(1);
                    if (SystemClock.elapsedRealtime() - disconnectedAt >= MAX_RECONNECT_MS) System.exit(0);
                    Thread.sleep(backoffMs);
                    backoffMs = Math.min(backoffMs * 2, 15_000L);
                    continue;
                }
                DataOutputStream dos = new DataOutputStream(new FileOutputStream(socket.getFileDescriptor()));
                DataInputStream dis = new DataInputStream(new FileInputStream(socket.getFileDescriptor()));
                dos.writeInt(MAGIC);
                dos.flush();
                int hello = dis.read();
                if (hello == FLAG_EXPLICIT_STOP) {
                    socket.close();
                    System.exit(0);
                }
                if (hello != FLAG_ALLOW_SKIP_SENSITIVE) {
                    socket.close();
                    if (!everConnected) System.exit(1);
                    if (SystemClock.elapsedRealtime() - disconnectedAt >= MAX_RECONNECT_MS) System.exit(0);
                    Thread.sleep(backoffMs);
                    backoffMs = Math.min(backoffMs * 2, 15_000L);
                    continue;
                }
                dos.writeInt(-2);
                dos.flush();
                helper.currentSocket = socket;
                helper.out = dos;
                established = true;
                if (!everConnected) {
                    everConnected = true;
                    System.out.println("READY");
                    System.out.flush();
                }
                backoffMs = 500L;
                int flag;
                while ((flag = dis.read()) >= 0) {
                    if (flag == FLAG_EXPLICIT_STOP) {
                        System.exit(0);
                    }
                    helper.replies.clear();
                    helper.replies.offer(flag);
                }
            } catch (IOException closed) {
                if (!everConnected) System.exit(1);
            } catch (Throwable ignored) {
                if (!everConnected) System.exit(1);
            } finally {
                if (socket != null) helper.forceClose(socket);
            }
            // Only reset the disconnect deadline after a real established session drops.
            if (established) {
                disconnectedAt = SystemClock.elapsedRealtime();
            } else if (SystemClock.elapsedRealtime() - disconnectedAt >= MAX_RECONNECT_MS) {
                System.exit(0);
            }
            try { Thread.sleep(backoffMs); } catch (InterruptedException ignored) {}
            backoffMs = Math.min(backoffMs * 2, 15_000L);
        }
    }

    public static void main(String[] args) {
        try {
            if (android.os.Process.myUid() != 2000) return;
            Looper.prepareMainLooper();
            Class<?> activity = Class.forName("android.app.ActivityThread");
            Object thread = activity.getMethod("systemMain").invoke(null);
            Context ctx = (Context) activity.getMethod("getSystemContext").invoke(thread);
            ClipRelayUsb helper = new ClipRelayUsb(ctx);
            helper.clipboard.addPrimaryClipChangedListener(helper::changed);
            new Thread(() -> serveLoop(ctx, helper), "cliprelay-usb-link").start();
            Looper.loop();
        } catch (Throwable failed) {
            System.exit(1);
        }
    }
}
