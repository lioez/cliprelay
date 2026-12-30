package com.loez.cliprelay;

import android.content.*;
import android.os.*;
import java.io.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Shell-only entry point. The peer may request a socket snapshot and nothing else. */
public final class NetworkProbe {
    private static final String APP = "com.loez.cliprelay";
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
            Intent request = new Intent(APP + ".NETWORK").setComponent(new ComponentName(APP, APP + ".NetworkReceiver"))
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtras(extras);
            ctx.createPackageContext("com.android.shell", 0).sendBroadcast(request);
            ParcelFileDescriptor socket = channels.poll(10, TimeUnit.SECONDS);
            if (socket == null) System.exit(1);
            try (ParcelFileDescriptor fd = socket) {
                InputStream in = new FileInputStream(fd.getFileDescriptor());
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                        new FileOutputStream(fd.getFileDescriptor())));
                while (in.read() == 1) {
                    out.writeBoolean(new File("/sys/class/net/tun0").exists());
                    int count = 0;
                    for (String table : new String[]{"tcp","tcp6","udp","udp6"}) {
                        try (BufferedReader rows = new BufferedReader(new FileReader("/proc/net/" + table))) {
                            rows.readLine();
                            String line;
                            while ((line = rows.readLine()) != null && count < 4096) {
                                String[] row = line.trim().split("\\s+", 11);
                                if (row.length < 10 || row[7].equals("0") || row[3].equals("0A")
                                        || row[3].equals("06") || row[2].endsWith(":0000")) continue;
                                out.writeUTF(row[7]+" "+table.substring(0,3)+" "+row[2]+" "+row[3]
                                        +" "+row[6]+" "+row[9]+" "+(row[1].contains("010012C6:")?"1":"0"));
                                count++;
                            }
                        }
                    }
                    out.writeUTF("");
                    out.flush();
                }
            }
        } catch (Throwable error) {
            System.err.println(error.getClass().getName());
            System.exit(1);
        }
        System.exit(0);
    }
}
