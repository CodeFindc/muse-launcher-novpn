package com.seekstars.muselauncher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * 轻量级多号后台保活前台服务（可选开关，默认关闭）：
 * - 挂低优先级静音常驻通知，防止 Android 在锁屏/切其他 App 后冻结网络与 WebSocket；
 * - 仅在用户主动开启「后台持续保活」时运行，关闭开关或退出 App 时自动销毁。
 */
public final class KeepAliveService extends Service {

    private static final String CHANNEL_ID = "muse_keep_alive";
    private static final int NOTIF_ID = 4201;
    private static final String EXTRA_ALIVE_COUNT = "alive_count";

    public static void start(Context context, int aliveCount) {
        if (context == null) return;
        try {
            Intent intent = new Intent(context.getApplicationContext(), KeepAliveService.class);
            intent.putExtra(EXTRA_ALIVE_COUNT, Math.max(1, aliveCount));
            ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context context) {
        if (context == null) return;
        try {
            context.getApplicationContext().stopService(
                    new Intent(context.getApplicationContext(), KeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        int count = intent != null ? intent.getIntExtra(EXTRA_ALIVE_COUNT, 1) : 1;
        ensureChannel();
        Notification notif = buildNotification(Math.max(1, count));
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable ignored) {
            stopSelf();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "多号后台保活",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("保持已登录的 Muse 账号在后台与锁屏时不断线");
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(int aliveCount) {
        Intent launch = new Intent(this, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Muse 多号保活运行中")
                .setContentText("当前已常驻 " + aliveCount + " 个账号 · 点击返回")
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build();
    }
}
