package com.xiaozhushou.monitor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * 监控前台服务（1.4.1 保活核心）。
 *
 * 为什么必须有它：Android 12+ 的 Cached App Freezer 会把切到后台、又没有前台
 * 服务的进程整个冻结（SIGSTOP），tokio/SSH 全部停摆；澎湃OS 的后台管控更激进。
 * 挂上前台服务通知后进程按"可感知"优先级运行，系统不冻结、低内存时最后才杀。
 *
 * 职责：
 *   1. specialUse 前台服务 + 常驻通知（点通知回到 App）；
 *   2. PARTIAL_WAKE_LOCK：灭屏后 CPU 不休眠，SSH 长连接与采集定时器继续跑；
 *   3. WIFI_MODE_FULL_HIGH_PERF：Wi-Fi 不进省电模式，避免灭屏断流；
 *   4. 每 5s 读 Rust 写的 monitor_stats.txt 刷新"N 台在线 / M 台主机"；
 *   5. START_STICKY + onTaskRemoved 自拉起：最近任务划掉也不停监控，
 *      真正退出走界面"退出"（XmmBridge.quit → stopService + killProcess）。
 *
 * 注意：本服务不启动后端。后端由 MainActivity.startBackend 在进程内拉起，
 * STARTED OnceLock 保证全进程只起一次；服务只负责"让进程活着"。
 */
public class MonitorService extends Service {

    private static final String TAG = "XMM";
    private static final String CHANNEL_ID = "xmm_monitor";
    private static final int NOTIF_ID = 1;
    /** Android 14+ 要求声明前台服务用途；主机监控不属于任何既有类别，用 specialUse。 */
    private static final String FGS_SUBTYPE =
            "com.xiaozhushou.monitor.SSH_HOST_MONITORING";

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String lastText = "";
    private boolean started = false;

    private final Runnable statsTick = new Runnable() {
        @Override
        public void run() {
            refreshNotification();
            handler.postDelayed(this, 5000);
        }
    };

    /** MainActivity 起后端成功后调用；重复调用安全。 */
    static void start(Context ctx) {
        Intent i = new Intent(ctx, MonitorService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            // 极端情况（厂商限制后台启动）不影响前台监控，只记日志
            Log.e(TAG, "前台服务启动失败", t);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!started) {
            started = true;
            try {
                Notification n = buildNotification("监控运行中");
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(NOTIF_ID, n);
                }
            } catch (Throwable t) {
                Log.e(TAG, "startForeground 失败", t);
            }
            acquireLocks();
            handler.post(statsTick);
        }
        // 被系统杀掉后自动重建服务（进程重建时 MainActivity 不一定回来，
        // 但 Application 进程里后端由首次 startBackend 拉起；见 onTaskRemoved 注释）
        return START_STICKY;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "主机监控运行状态", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("常驻通知：保持后台采集不被系统冻结/清理");
        ch.setShowBadge(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("主机监控小助手")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    /** 读 Rust 写的 "online total"，刷新通知文案；内容没变就不打扰系统。 */
    private void refreshNotification() {
        String text = "监控运行中";
        try {
            File f = new File(getFilesDir(), "monitor_stats.txt");
            if (f.exists()) {
                try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                    byte[] buf = new byte[(int) Math.min(64, raf.length())];
                    raf.readFully(buf);
                    String[] parts = new String(buf, StandardCharsets.UTF_8).trim().split("\\s+");
                    if (parts.length == 2) {
                        int online = Integer.parseInt(parts[0]);
                        int total = Integer.parseInt(parts[1]);
                        text = total == 0 ? "监控运行中 · 未配置主机"
                                : "监控运行中 · " + online + " 台在线 / 共 " + total + " 台";
                    }
                }
            }
        } catch (Throwable ignored) {
            // 统计只是锦上添花，读不到就用默认文案
        }
        if (text.equals(lastText)) return;
        lastText = text;
        try {
            getSystemService(NotificationManager.class).notify(NOTIF_ID, buildNotification(text));
        } catch (Throwable t) {
            Log.w(TAG, "通知刷新失败", t);
        }
    }

    private void acquireLocks() {
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            // PARTIAL：只保 CPU，屏幕照常熄灭；不设超时 = 监控期间一直持有，
            // 退出/销毁时显式释放。这是"灭屏继续采集"的关键。
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xmm:monitor");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Throwable t) {
            Log.e(TAG, "WakeLock 获取失败", t);
        }
        try {
            WifiManager wm = getSystemService(WifiManager.class);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "xmm:monitor");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        } catch (Throwable t) {
            Log.e(TAG, "WifiLock 获取失败", t);
        }
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
    }

    /**
     * 最近任务被划掉：不停监控（这正是用户要的"切走继续采集"）。
     * 部分 ROM 划任务会连带杀进程，这里先把自己重新排上，争取存活；
     * 若进程真被杀，START_STICKY 会重建服务。想真正退出请用界面"退出"。
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            start(this);
        } catch (Throwable ignored) {
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        releaseLocks();
        started = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
