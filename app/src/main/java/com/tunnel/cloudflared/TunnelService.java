package com.tunnel.cloudflared;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * 前台服务：承载 JNI 引擎，保证隧道在切换 App / 息屏后仍持续运行。
 * START_STICKY 让系统在内存紧张杀掉进程后自动重建服务。
 */
public class TunnelService extends Service {

    private static final String TAG = "TunnelService";
    private static final String CHANNEL_ID = "tunnel_channel";
    private static final int NOTI_ID = 1001;

    public static final String ACTION_START_QUICK = "start_quick";
    public static final String ACTION_START_TOKEN = "start_token";
    public static final String ACTION_STOP = "stop";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_PROTOCOL = "protocol";
    public static final String EXTRA_TOKEN = "token";
    // 记住上次启动参数，供服务被系统重建后自动恢复
    public static final String PREF_LAUNCH = "launch_params";

    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        TunnelManager.init(this);
        acquireWakeLock();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cloudflared:tunnel");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(24 * 60 * 60 * 1000L); // 最长 24 小时，防止永久持有
            }
        } catch (Throwable t) {
            Log.w(TAG, "acquire wakelock failed", t);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();

        if (intent == null) {
            // 系统重建服务（START_STICKY），自动恢复上次的隧道
            Log.d(TAG, "service restarted by system, restoring last launch");
            restoreLastLaunch();
            return START_STICKY;
        }

        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            TunnelManager.stop();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_START_TOKEN.equals(action)) {
            String token = intent.getStringExtra(EXTRA_TOKEN);
            if (token != null && !token.isEmpty()) {
                saveLaunch(action, 0, null, token);
                TunnelManager.startToken(token);
            }
        } else {
            int port = intent.getIntExtra(EXTRA_PORT, 8080);
            String protocol = intent.getStringExtra(EXTRA_PROTOCOL);
            if (protocol == null || protocol.isEmpty()) {
                protocol = "http";
            }
            saveLaunch(action, port, protocol, null);
            TunnelManager.startQuick(port, protocol);
        }
        return START_STICKY;
    }

    private void saveLaunch(String action, int port, String protocol, String token) {
        try {
            getSharedPreferences(PREF_LAUNCH, MODE_PRIVATE).edit()
                    .putString("action", action)
                    .putInt("port", port)
                    .putString("protocol", protocol)
                    .putString("token", token)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private void restoreLastLaunch() {
        try {
            android.content.SharedPreferences p = getSharedPreferences(PREF_LAUNCH, MODE_PRIVATE);
            String action = p.getString("action", ACTION_START_QUICK);
            if (ACTION_START_TOKEN.equals(action)) {
                String token = p.getString("token", "");
                if (!token.isEmpty()) {
                    TunnelManager.startToken(token);
                }
            } else {
                TunnelManager.startQuick(p.getInt("port", 8080), p.getString("protocol", "http"));
            }
        } catch (Throwable t) {
            Log.e(TAG, "restore failed", t);
        }
    }

    private void startForegroundCompat() {
        createChannel();
        Intent ni = new Intent(this, MainActivity.class);
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, ni, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        Notification n = builder
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Cloudflare 隧道")
                .setContentText("隧道后台运行中，点击返回应用")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTI_ID, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTI_ID, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
            // 兜底：部分 ROM 上带 type 的调用失败，退回普通调用
            try {
                startForeground(NOTI_ID, n);
            } catch (Throwable t2) {
                Log.e(TAG, "startForeground fallback failed", t2);
            }
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "隧道服务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持 Cloudflare 隧道在后台运行");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(ch);
            }
        }
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
