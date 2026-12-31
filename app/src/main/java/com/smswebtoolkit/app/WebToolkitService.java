package com.smswebtoolkit.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 免 root 模式下保持 AppHttpServer 所在进程处于前台服务状态，
 * 避免被系统（如 ColorOS 超级冻结）冻结导致本地网页长时间无响应。
 */
public class WebToolkitService extends Service {
    private static final String CHANNEL_ID = "webtoolkit_server";
    private static final int NOTIFICATION_ID = 1001;

    public static void start(Context context) {
        try {
            context.startForegroundService(new Intent(context, WebToolkitService.class));
        } catch (Exception e) {
            try { context.startService(new Intent(context, WebToolkitService.class)); }
            catch (Exception ignored) {}
        }
    }

    public static void stop(Context context) {
        try { context.stopService(new Intent(context, WebToolkitService.class)); }
        catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Web 服务", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("短信网页工具箱本地服务运行状态");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent, flags);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("短信网页工具箱")
                .setContentText("Web 服务运行中（点击返回应用）")
                .setContentIntent(pi)
                .setOngoing(true);
        startForeground(NOTIFICATION_ID, b.build());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try { stopForeground(true); } catch (Exception ignored) {}
    }
}
