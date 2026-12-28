package io.dualpane.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 【0.1.319】局域网可见：前台服务保活，让「没开副屏」时 `/api/peer` 也能应答。
 *
 * 取舍写在案：默认关。开了才有常驻通知、才耗电；只要求「想玩的时候两台都在手上」的场景，
 * 不开也能在 app 活着时被扫到 —— 这个开关只是把「可见」从"看运气"变成"确定"。
 *
 * 服务不负责停 MjpegServer：退出游戏该不该停由原来那条路径决定，这里只保证"有人在监听"。
 */
public class PeerService extends Service {
    static final String TAG = "DpPeer";
    static final int NOTIF_ID = 0x0d1;
    static final String CH = "dp_peer";
    private static final String ACTION_START = "io.dualpane.app.PEER_START";
    private static final String ACTION_STOP = "io.dualpane.app.PEER_STOP";

    static boolean enabled(Context c) {
        return c.getSharedPreferences("dp_pref", Context.MODE_PRIVATE).getBoolean("peerVisible", false);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("dp_pref", Context.MODE_PRIVATE).edit().putBoolean("peerVisible", on).apply();
        if (on) start(c);
        else stop(c);
    }

    static void start(Context c) {
        Intent i = new Intent(c, PeerService.class).setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            Log.w(TAG, "起常驻服务失败：" + t);
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, PeerService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        ensureChannel(this);
        try {
            startForeground(NOTIF_ID, buildNotif(this));
        } catch (Throwable t) {
            // Android 12+ 后台起前台服务会被拒：起不来就退化成普通服务，别崩
            Log.w(TAG, "startForeground 被拒：" + t);
        }
        try {
            MjpegServer.obtain(getAssets()).start();
            Log.i(TAG, "常驻监听已就绪，端口 " + MjpegServer.PORT + "，设备 " + PeerId.name());
        } catch (Throwable t) {
            Log.w(TAG, "起监听失败：" + t);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "常驻服务停止");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CH) != null) return;
        NotificationChannel ch = new NotificationChannel(CH, "副屏待命", NotificationManager.IMPORTANCE_MIN);
        ch.setDescription("让局域网里其他 DualPane 随时能发现这台设备");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private static Notification buildNotif(Context c) {
        Intent open = new Intent(c, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(c, CH) : new Notification.Builder(c);
        return b.setContentTitle("DualPane 副屏待命")
                .setContentText(PeerId.name() + " · 端口 " + MjpegServer.PORT)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }
}
