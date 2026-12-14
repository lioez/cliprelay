package com.loez.cliprelay.usb;

import android.content.*;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Standalone app_process entry point. No network, files, tokens or command interface. */
public final class ClipRelayUsb {
    private static final String APP = "com.loez.cliprelay";
    private final ArrayBlockingQueue<Integer> replies = new ArrayBlockingQueue<>(1);
    private final ParcelFileDescriptor channel;
    private final DataOutputStream out;
    private final ClipboardManager clipboard;

    private ClipRelayUsb(Context context, ParcelFileDescriptor socket) throws Exception {
        channel = socket;
        out = new DataOutputStream(new FileOutputStream(socket.getFileDescriptor()));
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
        try {
            out.writeInt(0);
            Integer permit = replies.poll(4, TimeUnit.SECONDS);
            if (permit == null) System.exit(1);
            if (permit != 1) return;
            ClipDescription description = clipboard.getPrimaryClipDescription();
            if (description == null || sensitive(description)) return;
            if (description.hasMimeType("image/*")) {
                out.writeInt(-1);
                return;
            }
            ClipData data = readClip();
            if (data == null) {
                if (description.hasMimeType("text/*")) System.exit(1);
                return;
            }
            if (data.getItemCount() == 0 || sensitive(data.getDescription())) return;
            ClipData.Item item = data.getItemAt(0);
            CharSequence text = item.getText();
            if (text == null || text.length() == 0) {
                if (item.getUri() != null) out.writeInt(-1);
                return;
            }
            if (text.length() > 2097152) return;
            byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 2097152) return;
            out.writeInt(bytes.length);
            out.write(bytes);
        } catch (Exception failed) {
            System.exit(1);
        }
    }

    private static boolean sensitive(ClipDescription desc) {
        PersistableBundle extras = desc.getExtras();
        return extras != null && extras.getBoolean("android.content.extra.IS_SENSITIVE", false);
    }

    public static void main(String[] args) {
        try {
            if (android.os.Process.myUid() != 2000) return;
            Looper.prepareMainLooper();
            Class<?> activity = Class.forName("android.app.ActivityThread");
            Object thread = activity.getMethod("systemMain").invoke(null);
            Context ctx = (Context) activity.getMethod("getSystemContext").invoke(thread);
            int uid = ctx.getPackageManager().getApplicationInfo(APP, 0).uid;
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
            Intent request = new Intent(APP + ".USB").setComponent(new ComponentName(APP, APP + ".UsbReceiver"))
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtras(extras);
            ctx.createPackageContext("com.android.shell", 0).sendBroadcast(request);
            ParcelFileDescriptor socket = channels.poll(3, TimeUnit.SECONDS);
            if (socket == null) System.exit(1);
            ClipRelayUsb helper = new ClipRelayUsb(ctx, socket);
            DataInputStream in = new DataInputStream(new FileInputStream(socket.getFileDescriptor()));
            helper.out.writeInt(0x43524231);
            if (in.read() != 1) System.exit(1);
            new Thread(() -> {
                try {
                    int flag;
                    while ((flag = in.read()) >= 0 && helper.replies.offer(flag)) {}
                } catch (IOException closed) { /* peer closed */ }
                System.exit(0);
            }).start();
            clipboardRegister(helper);
            Looper.loop();
        } catch (Throwable failed) {
            System.exit(1);
        }
    }

    private static void clipboardRegister(ClipRelayUsb helper) throws IOException {
        helper.clipboard.addPrimaryClipChangedListener(helper::changed);
        helper.out.writeInt(-2);
        System.out.println("READY");
        System.out.flush();
    }
}
