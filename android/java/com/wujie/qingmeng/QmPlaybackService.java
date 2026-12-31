package com.wujie.qingmeng;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 前台播放服务（mediaPlayback）。
 *
 * <p>为什么需要它：只有前台服务里的通知才**常驻、划不掉**，应用切到后台后进程也不会
 * 被系统随手回收 —— 之前用普通 {@code NotificationManager.notify} 的通知既会被划掉，
 * 熄屏几分钟后播放还容易被杀。
 *
 * <p>为什么要这么薄：播放状态、MediaSession、音频解码全在 Leno VM 里（单线程），
 * 这里**不碰任何播放逻辑** —— 只负责"把 Activity 造好的那张通知挂成前台通知"。
 * 通知对象走**同进程静态字段**交接，不走 Intent extra：
 * 封面位图可能很大，塞 intent 会撞 TransactionTooLargeException。
 *
 * <p>没有前台服务类型（API 29 以下）时退化为普通 startForeground。
 */
public class QmPlaybackService extends Service {
    private static final String TAG = "qm_fgs";
    /** 与 SdlActivity.NOTIF_ID 保持一致（同一张通知：前台服务挂的就是它）。 */
    public static final int NOTIF_ID = 20261228;
    public static final String CHANNEL_ID = "qingmeng_media";
    private static final String ACTION_START = "com.wujie.qingmeng.FGS_START";

    /** 同进程交接：Activity 造好的通知先放这儿，onStartCommand 里取走。 */
    private static Notification sPending = null;
    private static QmPlaybackService sInst = null;
    private boolean mForeground = false;

    public static boolean isRunning() { return sInst != null; }

    /** 播放开始：拉起服务并转前台（通知常驻、不可划掉）。 */
    public static void startForeground(Context ctx, Notification n) {
        sPending = n;
        Intent i = new Intent(ctx, QmPlaybackService.class).setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception e) {
            // 后台拉起前台服务可能被系统拒绝（Android 12+ 限制）：退回普通通知，别把应用带崩
            Log.w(TAG, "startForegroundService 被拒绝", e);
        }
    }

    /** 已在跑：直接换掉前台通知（标题/封面/播放态变化时调）。返回 false = 服务不在，调用方自行拉起。 */
    public static boolean update(Notification n) {
        QmPlaybackService s = sInst;
        if (s == null) return false;
        sPending = n;
        s.show(n);
        return true;
    }

    /** 退出应用：停服务（前台通知随之撤掉）。 */
    public static void stop(Context ctx) {
        sPending = null;
        ctx.stopService(new Intent(ctx, QmPlaybackService.class));
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        sInst = this;
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = sPending;
        if (n == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        show(n);
        // 状态全在 VM 里 ⇒ 被系统重建没有意义，别让它重启
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        sInst = null;
        if (mForeground) {
            stopForeground(true);
            mForeground = false;
        }
        super.onDestroy();
    }

    private void show(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
        mForeground = true;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "青檬播放控制", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(ch);
    }
}
