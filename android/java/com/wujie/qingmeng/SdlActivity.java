package com.wujie.qingmeng;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * SDL3 形态的宿主 Activity：继承 SDL 官方的 {@code org.libsdl.app.SDLActivity}。
 *
 * <p>为什么必须是继承，而不是自己写一个普通 Activity：
 * SDL3 的 Android 视频/音频/输入驱动不是纯 native 的 ——
 * libSDL3.so 在自己的 {@code JNI_OnLoad} 里
 * {@code FindClass("org/libsdl/app/SDLActivity")} 并 {@code RegisterNatives}，
 * 之后由 Java 侧的 {@code SDLSurface} 提供 Surface、把触摸与生命周期事件转发给 native。
 *
 * <p>之前（TextView 宿主）的失败原因也在这里：libSDL3.so 是由 Leno 的
 * {@code ffi.load} 用 {@code dlopen} 拉起来的，而 <b>dlopen 不触发 JNI_OnLoad</b>
 * ⇒ SDL 内部的 {@code mJavaVM} 永远为空 ⇒ {@code SDL_Init(VIDEO)} 当场返回
 * "Failed, there is no JavaVM"（见 src/core/android/SDL_android.c:491）。
 * 手动补调它的 JNI_OnLoad 更糟：找不到 SDLActivity 类会抛 pending exception，
 * ART 直接 abort 整个进程（有 tombstone）。
 *
 * <p>现在 SDL3 由 {@code System.loadLibrary("SDL3")} 加载（JNI_OnLoad 正常执行、
 * JavaVM 缓存到位），Leno 的 VM 再 {@code ffi.load} 同一个 .so 时拿到的就是
 * 同一个已初始化的实例 —— 因为 dlopen 同一路径只会增加引用计数，不会重新初始化。
 *
 * <p>进程模型：
 * <pre>
 *   SDLActivity.onCreate  → loadLibraries()：SDL3 / SDL3_image / SDL3_ttf / leno
 *   SDLActivity.onStart   → 起 SDLThread，调我们的 main()
 *   main()                → setDataDir()，再 nativeRunMain("libleno.so", "leno_sdl_main")
 *   leno_sdl_main()       → 在这个 SDL 主线程上跑 .lenb（VM 单线程执行）
 * </pre>
 * 关键点：VM 必须跑在 SDL 的"主线程"上（SDL_RunApp 认定的那个），
 * 否则 SDL_Init(VIDEO) 会因为不是主线程而失败。
 */
public class SdlActivity extends org.libsdl.app.SDLActivity {
    private static final String TAG = "leno_sdl";

    /** 由 main() 传给 leno_sdl_main 的 argv[1]。 */
    private static String sLenbPath = null;

    /** 把可写目录交给 VM（否则 Android 上 _tmpdir() 会退到不存在的 /tmp）。 */
    static native void setDataDir(String dir);

    /**
     * 把真实屏幕密度（densityDpi/160）交给框架。
     *
     * <p>为什么非得由 Java 给：SDL 3.4.20 的 Android 后端既没实现
     * {@code SDL_GetWindowDisplayScale}（恒 1.0），也没给
     * {@code SDL_DisplayMode.pixel_density} 赋值（恒 1.0）。实测 AVD
     * （720x1280 / 420dpi）两者都是 1.0，而窗口高度 1217 又确实是物理像素
     * ⇒ 框架拿 1.0 就等于没做任何适配（13px 字只有 5dp，手指点不中）。
     * {@code getDisplayMetrics().density} 才是那个 2.625。
     */
    static native void setAndroidDensity(float density);

    /**
     * 往 SDL 事件队列投一条 <b>AC_BACK</b> 键事件（scancode 282）。
     *
     * <p>为什么要自己投：{@code SDL_HINT_ANDROID_TRAP_BACK_BUTTON} 只是让
     * {@code SDLActivity.onBackPressed()} 不调 {@code super}（不 finish Activity），
     * 它<b>不会</b>产生任何 SDL 事件 —— 只设 hint 的话按返回键毫无反应。
     * 所以由这里补一条真事件，交给框架做"分层返回"（关弹层 → 关窗口 → 退出）。
     */
    static native void injectBackKey();

    /** 往 SDL 队列投媒体控制键：204=播放暂停 205=下一曲 206=上一曲 207=播放 208=暂停。 */
    static native void injectMediaKey(int code);

    /** 系统进度条拖动：把目标毫秒交给 Leno（走 SDL hint + 209 键触发）。 */
    static native void injectMediaSeek(long ms);

    /** 把本 Activity 交给 stdout hook，让 Leno 的 [QMSTATE] 行能回传更新媒体通知。 */
    static native void registerHost(SdlActivity act);

    private static final int NOTIF_ID = 20261228;
    private static final String CHANNEL_ID = "qingmeng_media";
    private MediaSession mSession = null;
    private NotificationManager mNm = null;
    private String mLastStateKey = "";
    private String mLastMetaKey = "";
    private Bitmap mLastArt = null;
    private long mLastStateMs = 0;
    private boolean mDarkTheme = false;

    // ===== ★ 2026-12-30：前台服务 + 音频焦点 + 拔耳机暂停 =====
    private AudioManager mAudio = null;
    private AudioFocusRequest mFocusRequest = null;   // API 26+ 用对象式请求；老系统走 listener 重载
    private boolean mFocusHeld = false;              // 当前是否持有焦点（避免重复请求 / 重复放弃）
    private boolean mPausedByFocus = false;          // 这次暂停是"被别的应用抢走焦点"造成的 ⇒ 拿回来要自动续播
    private boolean mFgsOn = false;                  // 前台服务是否已拉起
    private boolean mNoisyOn = false;                // ACTION_AUDIO_BECOMING_NOISY 是否已注册

    // ===== ★ 2026-12-30（第 2 批）：系统媒体库扫描 + 读音频权限 =====
    //   · 缺权限才问一次（SharedPreferences 记住，绝不在每次启动反复弹窗）
    //   · 扫 MediaStore 的音频（mp3/flac/wav/ogg；m4a/aac 内核解不了 ⇒ 排除）
    //   · 结果写成 files/qingmeng/media_paths.txt，再投 210 键让 Leno 并进曲库
    private static final int REQ_AUDIO_PERM = 20261230;
    private static final String QM_PREFS = "qm_prefs";
    private static final String K_PERM_ASKED = "audio_perm_asked";
    private boolean mScanPosted = false;
    private android.os.Handler mHandler = null;
    private ContentObserver mMediaObs = null;

    /** 拔耳机 / 断开蓝牙：按平台规范立即暂停（不销毁播放态，插回可继续）。 */
    private final BroadcastReceiver mNoisy = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction())) {
                mPausedByFocus = false;
                injectMediaKey(208);           // 208 = 强制暂停（已在暂停时无副作用）
            }
        }
    };

    /**
     * 焦点变化：丢掉焦点 ⇒ 暂停；重新拿回 ⇒ 只有"因为丢焦点才暂停的"才自动续播。
     * 走 injectMediaKey 而不是直接改 Java 侧状态：播放状态只有一个主人（Leno 主循环）。
     */
    private final AudioManager.OnAudioFocusChangeListener mFocusListener =
            new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int change) {
            if (change == AudioManager.AUDIOFOCUS_LOSS
                    || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                mFocusHeld = false;
                mPausedByFocus = true;
                injectMediaKey(208);
            } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                mFocusHeld = true;
                if (mPausedByFocus) {
                    mPausedByFocus = false;
                    injectMediaKey(207);       // 207 = 强制播放
                }
            }
        }
    };

    private void ensureAudioFocus() {
        if (mAudio == null || mFocusHeld) return;
        int r;
        if (Build.VERSION.SDK_INT >= 26) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            mFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(mFocusListener)
                    .build();
            r = mAudio.requestAudioFocus(mFocusRequest);
        } else {
            r = mAudio.requestAudioFocus(mFocusListener,
                    AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        mFocusHeld = (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
    }

    private void dropAudioFocus() {
        if (mAudio == null || !mFocusHeld) return;
        if (Build.VERSION.SDK_INT >= 26) {
            if (mFocusRequest != null) mAudio.abandonAudioFocusRequest(mFocusRequest);
        } else {
            mAudio.abandonAudioFocus(mFocusListener);
        }
        mFocusHeld = false;
    }

    /**
     * 返回键：<b>不</b>退出 Activity，改为交给 VM 处理。
     *
     * <p>原来的行为（不重写）：系统直接 {@code finish()} ⇒ "设置弹窗开着按返回，
     * 整个程序没了、状态全丢"。现在 VM 里 {@code run()} 会分层处理：
     * 先让下拉框/对话框消费，再关最上层的虚拟弹窗，最后才关窗口。
     * 用户想真正退出时，VM 会把主窗口关掉 ⇒ {@code SDL_main} 返回 ⇒ Activity 自然结束。
     */
    /**
     * 浅色底 → 状态栏 / 导航栏图标要深色（APPEARANCE_LIGHT_*）。
     *
     * <p>主题里已经写了 {@code windowLightStatusBar=true}，但 SDL 在
     * {@code SDL_CreateWindow} 时会通过 {@code COMMAND_CHANGE_WINDOW_STYLE} 调
     * {@code setSystemUiVisibility(SYSTEM_UI_FLAG_LAYOUT_STABLE | VISIBLE)} ——
     * 这一下把主题设的 LIGHT_STATUS_BAR 位清掉了，状态栏就变成浅底白字（几乎看不见）。
     * 所以窗口拿到焦点 / onResume 之后（都晚于建窗）再补设一次。
     */
    @SuppressWarnings("deprecation")
    private void applyBars(boolean light) {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ic = w.getInsetsController();
            if (ic != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ic.setSystemBarsAppearance(light ? mask : 0, mask);
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            int v = w.getDecorView().getSystemUiVisibility();
            int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) mask |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            if (light) v |= mask; else v &= ~mask;
            w.getDecorView().setSystemUiVisibility(v);
        }
        // 深色模式下给状态栏/导航栏实底，避免浅色窗口背景配浅色图标看不见
        if (Build.VERSION.SDK_INT >= 21) {
            w.setStatusBarColor(light ? Color.TRANSPARENT : 0xFF161B14);
            w.setNavigationBarColor(light ? Color.TRANSPARENT : 0xFF161B14);
        }
    }

    private void applyLightBars() {
        applyBars(!mDarkTheme);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyLightBars();
        // 建窗是异步的：稍后再补一次，防止 SDL 的窗口样式命令比这次调用更晚落地
        getWindow().getDecorView().postDelayed(new Runnable() {
            @Override
            public void run() {
                applyLightBars();
            }
        }, 600);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyLightBars();
    }

    @Override
    public void onBackPressed() {
        injectBackKey();
        // 刻意不调 super.onBackPressed()：那一句就是 finish()。
        // （trapBack hint 已在 core.init 里设为 1，这里再显式拦一层，双保险 ✓）
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // 先把 .lenb 落到应用私有目录：assets 里的条目 native 侧没有 fd 可读，
        // 而 VM 的入口只接受文件路径。
        String dir = getIntent().getStringExtra("assetsdir");
        if (dir == null || dir.isEmpty()) dir = "qingmeng";
        String asset = getIntent().getStringExtra("asset");
        if (asset == null || asset.isEmpty()) asset = "qingmeng.lenb";
        // assetsdir 给定时，asset 按"该目录下的相对路径"解释（qingmeng + qingmeng.lenb + music/）
        if (dir != null && !asset.startsWith(dir + "/")) asset = dir + "/" + asset;

        // 整棵资源树先落地：assets/<dir>/** → filesDir/<dir>/**
        // 为什么需要：VM 的 dirs.res_dir() 在未打包态 = 字节码所在目录，应用里
        // dirs.join(res_dir(), "images/x.png") 就靠这条把图片放到 .lenb 旁边。
        // （此前 copyAsset 一次只拷一个名字 —— 带子目录/z 张图的界面没法用）
        if (dir != null) {
            File root = new File(getFilesDir(), dir);
            try {
                copyAssetTree(dir, root);
                Log.i(TAG, "已展开资源树 " + dir + " → " + root.getAbsolutePath());
            } catch (IOException e) {
                Log.e(TAG, "展开资源树失败: " + dir, e);
            }
        }

        // 调试后门：--es path /data/local/tmp/x.lenb（adb push 后免重装 APK 迭代）
        String abs = getIntent().getStringExtra("path");
        if (abs != null) {
            sLenbPath = abs;
            Log.i(TAG, "使用设备上的字节码: " + abs);
        } else {
            File dst = new File(getFilesDir(), asset);
            sLenbPath = dst.getAbsolutePath();
            try {
                copyAsset(asset, dst);
                Log.i(TAG, "已展开 " + asset + " → " + sLenbPath + " (" + dst.length() + " 字节)");
            } catch (IOException e) {
                Log.e(TAG, "展开 asset 失败: " + asset, e);
            }
        }

        super.onCreate(savedInstanceState);
        // super.onCreate 之后 libleno.so 才加载完，JNI 符号可解析
        registerHost(this);
        ensureMediaSession();
        // 音频焦点：播放时申请、暂停时放弃（见 updateMedia）；拔耳机/断蓝牙立刻暂停
        mAudio = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (!mNoisyOn) {
            IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mNoisy, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mNoisy, f);
            }
            mNoisyOn = true;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                   != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1001);
        }
        // ★ 第 2 批：公共曲库 —— 缺权限问一次；已授权就先扫一遍并监听媒体库变化
        if (mHandler == null) mHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        maybeAskAudioPerm();
        watchMediaStore();
    }

    // ===== ★ 2026-12-30（第 2 批）：读音频权限 + MediaStore 扫描 =====

    /** 读音频的运行时权限：Android 13+ 用 READ_MEDIA_AUDIO，旧系统用 READ_EXTERNAL_STORAGE。 */
    private String audioPerm() {
        if (Build.VERSION.SDK_INT >= 33) return "android.permission.READ_MEDIA_AUDIO";
        return android.Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasAudioPerm() {
        return checkSelfPermission(audioPerm()) == PackageManager.PERMISSION_GRANTED;
    }

    /** 只在缺权限且没问过时问一次；已授权则直接排一次扫描。 */
    private void maybeAskAudioPerm() {
        if (hasAudioPerm()) { scheduleMediaScan(800); return; }
        if (getSharedPreferences(QM_PREFS, MODE_PRIVATE).getBoolean(K_PERM_ASKED, false)) return;
        getSharedPreferences(QM_PREFS, MODE_PRIVATE).edit().putBoolean(K_PERM_ASKED, true).apply();
        try {
            requestPermissions(new String[]{audioPerm()}, REQ_AUDIO_PERM);
        } catch (Exception e) {
            Log.e(TAG, "requestPermissions(audio) 失败", e);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_AUDIO_PERM) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                scheduleMediaScan(400);
            } else {
                Log.i(TAG, "未授予读音频权限，只用应用私有曲库");
            }
        }
    }

    /** 防抖排一次媒体库扫描（媒体库变动会连着来好几条回调）。 */
    private void scheduleMediaScan(int delayMs) {
        if (mHandler == null) mHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        if (mScanPosted) return;
        mScanPosted = true;
        mHandler.postDelayed(new Runnable() {
            @Override public void run() {
                mScanPosted = false;
                runMediaScan();
            }
        }, delayMs);
    }

    /** 后台线程扫 MediaStore，写完路径表再投 210 键（Leno 侧据此并进曲库）。 */
    private void runMediaScan() {
        if (!hasAudioPerm()) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                java.util.ArrayList<String> ps = queryAudio();
                writeMediaPaths(ps);
                Log.i(TAG, "MediaStore 扫描完成：" + ps.size() + " 首");
                injectMediaKey(210);
            }
        }, "qm-mediascan");
        t.setDaemon(true);
        t.start();
    }

    /** 查公共存储里的音频文件绝对路径（只认内核能解的四种扩展名）。 */
    private java.util.ArrayList<String> queryAudio() {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        android.database.Cursor c = null;
        String self = getFilesDir().getAbsolutePath();
        try {
            String[] proj = new String[]{MediaStore.Audio.Media.DATA};
            c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    proj, null, null, null);
            if (c == null) return out;
            int col = c.getColumnIndex(MediaStore.Audio.Media.DATA);
            if (col < 0) return out;
            while (c.moveToNext()) {
                String p = c.getString(col);
                if (p == null || p.length() == 0) continue;
                String lower = p.toLowerCase();
                boolean ok = lower.endsWith(".mp3") || lower.endsWith(".flac")
                        || lower.endsWith(".wav") || lower.endsWith(".ogg");
                if (!ok) continue;                     // m4a / aac 等解码不了的排除
                if (p.startsWith(self)) continue;      // 私有曲库由 Leno 自己扫，不重复
                out.add(p);
            }
        } catch (Exception e) {
            Log.e(TAG, "MediaStore 查询失败", e);
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    /** 写 media_paths.txt（先写 .tmp 再改名，避免 Leno 读到半截）。返回条数。 */
    private int writeMediaPaths(java.util.ArrayList<String> paths) {
        File dir = new File(getFilesDir(), "qingmeng");
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, "media_paths.tmp");
        File dst = new File(dir, "media_paths.txt");
        FileOutputStream fos = null;
        try {
            StringBuilder sb = new StringBuilder(paths.size() * 64);
            for (int i = 0; i < paths.size(); i++) sb.append(paths.get(i)).append('\n');
            fos = new FileOutputStream(tmp);
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.close();
            fos = null;
            if (!tmp.renameTo(dst)) {
                dst.delete();
                if (!tmp.renameTo(dst)) Log.e(TAG, "media_paths.txt 改名失败");
            }
        } catch (Exception e) {
            Log.e(TAG, "写 media_paths 失败", e);
        } finally {
            if (fos != null) try { fos.close(); } catch (IOException ignored) {}
        }
        return paths.size();
    }

    /** 监听系统媒体库增删（下载完成 / 传输文件 / 删除），变动后防抖重扫。 */
    private void watchMediaStore() {
        if (mMediaObs != null) return;
        mMediaObs = new ContentObserver(mHandler) {
            @Override public void onChange(boolean selfChange) { scheduleMediaScan(1500); }
        };
        try {
            getContentResolver().registerContentObserver(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mMediaObs);
        } catch (Exception e) {
            Log.e(TAG, "注册媒体库监听失败", e);
            mMediaObs = null;
        }
    }

    @Override
    protected void onDestroy() {
        if (mNoisyOn) {
            try { unregisterReceiver(mNoisy); } catch (Exception ignored) {}
            mNoisyOn = false;
        }
        if (mMediaObs != null) {
            try { getContentResolver().unregisterContentObserver(mMediaObs); } catch (Exception ignored) {}
            mMediaObs = null;
        }
        dropAudioFocus();
        QmPlaybackService.stop(this);
        mFgsOn = false;
        if (mSession != null) {
            mSession.setActive(false);
            mSession.release();
            mSession = null;
        }
        if (mNm != null) mNm.cancel(NOTIF_ID);
        super.onDestroy();
    }

    /**
     * 接收 Leno 侧的 print 行（由 libleno.so 的 stdout hook 回传）。
     * 只在 reader 线程里更新 MediaSession / 通知，不碰任何 View。
     */
    public void onOutput(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        int start = 0;
        while (start < text.length()) {
            int nl = text.indexOf('\n', start);
            String line = (nl < 0) ? text.substring(start) : text.substring(start, nl);
            if (line.startsWith("[QMSTATE]|")) updateMedia(line);
            if (line.startsWith("[QMTHEME]|")) {
                String[] p = line.split("\\|", -1);
                mDarkTheme = p.length > 1 && "1".equals(p[1]);
                applyBars(!mDarkTheme);
                getWindow().getDecorView().postDelayed(new Runnable() {
                    @Override public void run() { applyBars(!mDarkTheme); }
                }, 600);
            }
            if (nl < 0) break;
            start = nl + 1;
        }
    }

    private void ensureMediaSession() {
        mNm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && mNm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "青檬播放控制", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            mNm.createNotificationChannel(ch);
        }
        if (mSession != null) return;
        mSession = new MediaSession(this, "QingMeng");
        mSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { injectMediaKey(207); }
            @Override public void onPause() { injectMediaKey(208); }
            @Override public void onStop() { injectMediaKey(208); }
            @Override public void onSkipToNext() { injectMediaKey(205); }
            @Override public void onSkipToPrevious() { injectMediaKey(206); }
            @Override public void onSeekTo(long pos) { injectMediaSeek(pos); }
        });
        mSession.setActive(true);
    }

    // [QMSTATE]|playing(0/1)|title|artist|coverPath|positionSec|durationSec|album
    private void updateMedia(String line) {
        if (mSession == null || mNm == null) return;
        String[] f = line.split("\\|", -1);
        if (f.length < 7) return;
        boolean playing = "1".equals(f[1]);
        String title = f[2];
        String artist = f[3];
        String cover = f[4];
        String album = f.length > 7 ? f[7] : "";   // 内嵌专辑标签（旧格式没有这一列）
        long pos = 0L;
        long dur = 0L;
        try { pos = (long) (Double.parseDouble(f[5]) * 1000.0); } catch (Exception ignored) {}
        try { dur = (long) (Double.parseDouble(f[6]) * 1000.0); } catch (Exception ignored) {}

        String metaKey = title + "|" + artist + "|" + album + "|" + cover + "|" + dur;
        String key = playing + "|" + metaKey;
        long now = System.currentTimeMillis();
        // 进度每秒最多同步一次；标题/封面/播放态/时长变化立即同步
        if (key.equals(mLastStateKey) && now - mLastStateMs < 900) return;

        // 元数据（标题/歌手/封面/时长）只在变化时重建 —— 原来每秒 decodeFile 一遍封面很浪费；
        // 关键：补上 METADATA_KEY_DURATION，系统媒体卡片才知道总时长、才画得出进度条。
        if (!metaKey.equals(mLastMetaKey)) {
            mLastMetaKey = metaKey;
            Bitmap art = null;
            if (cover.length() > 0) {
                try { art = BitmapFactory.decodeFile(cover); } catch (Exception ignored) {}
            }
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist);
            if (album.length() > 0) mb.putString(MediaMetadata.METADATA_KEY_ALBUM, album);
            if (dur > 0) mb.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
            if (art != null) mb.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
            mSession.setMetadata(mb.build());
            mLastArt = art;
        }

        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_STOP;
        // 有 ACTION_SEEK_TO 系统才允许拖进度条（要配合 onSeekTo 回调）
        if (dur > 0) actions |= PlaybackState.ACTION_SEEK_TO;
        // ★ 暂停时播放速度必须写 0.0：写 1.0 系统会当成"还在走"，锁屏/媒体卡片的
        //   进度条会自己往前爬（与真实播放位置脱节）
        mSession.setPlaybackState(new PlaybackState.Builder()
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                          pos, playing ? 1.0f : 0.0f)
                .setActions(actions)
                .build());
        // 音频焦点跟着播放态走：在播 ⇒ 要 GAIN，暂停 ⇒ 还回去
        if (playing) {
            mPausedByFocus = false;        // 重新起播 ⇒ 上一次"被抢焦点"已翻篇
            ensureAudioFocus();
        } else {
            dropAudioFocus();
        }
        mLastStateMs = now;

        if (!key.equals(mLastStateKey)) {
            mLastStateKey = key;
            postNotification(title, artist, mLastArt, playing);
        }
    }

    private PendingIntent mediaPI(String action, int req) {
        Intent i = new Intent(this, QmMediaReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(this, req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void postNotification(String title, String artist, Bitmap art, boolean playing) {
        Intent open = new Intent(Intent.ACTION_MAIN);
        open.setClass(this, SdlActivity.class);
        open.addCategory(Intent.CATEGORY_LAUNCHER);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent piOpen = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ID);
        else b = new Notification.Builder(this);
        b.setContentTitle(title)
         .setContentText(artist)
         .setContentIntent(piOpen)
         .setSmallIcon(android.R.drawable.ic_media_play)
         .setOnlyAlertOnce(true)
         .setOngoing(playing || mFgsOn)   // 前台服务通知常驻：用户划不掉
         .setVisibility(Notification.VISIBILITY_PUBLIC)
         .setStyle(new Notification.MediaStyle()
                 .setMediaSession(mSession.getSessionToken())
                 .setShowActionsInCompactView(0, 1, 2))
         .addAction(android.R.drawable.ic_media_previous, "上一曲",
                    mediaPI(QmMediaReceiver.ACT_PREV, 1))
         .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                    playing ? "暂停" : "播放", mediaPI(QmMediaReceiver.ACT_TOGGLE, 2))
         .addAction(android.R.drawable.ic_media_next, "下一曲",
                    mediaPI(QmMediaReceiver.ACT_NEXT, 3));
        if (art != null) b.setLargeIcon(art);
        Notification n = b.build();
        // ★ 2026-12-30：通知改由前台服务挂出 —— 播放时 startForeground（常驻、划不掉、
        //   后台不被回收）；暂停时沿用同一个服务换内容（服务没起来过才退回普通通知）
        if (playing) {
            if (mFgsOn && QmPlaybackService.update(n)) return;
            QmPlaybackService.startForeground(this, n);
            mFgsOn = true;
            return;
        }
        if (mFgsOn && QmPlaybackService.update(n)) return;
        mNm.notify(NOTIF_ID, n);
    }

    /**
     * 加载顺序有讲究：SDL3 先（image/ttf 依赖它），leno 最后
     * —— 因为 getMainSharedObject() 取的是数组里<b>最后一个</b>库来 dlsym 入口函数。
     */
    @Override
    protected String[] getLibraries() {
        // 青檬只用到 SDL3 + SDL3_ttf；SDL3_image 未随模块提供 Android 产物，
        // 多写一个进数组会让 SDL.loadLibrary 抛 UnsatisfiedLinkError 直接废掉整个 Activity。
        return new String[] { "SDL3", "SDL3_ttf", "leno" };
    }

    @Override
    protected String getMainFunction() {
        return "leno_sdl_main";
    }

    @Override
    protected String[] getArguments() {
        return new String[] { sLenbPath == null ? "" : sLenbPath };
    }

    @Override
    protected void main() {
        // 在 SDLThread 上、nativeRunMain 之前调用：此时 libleno.so 已由
        // loadLibraries() 加载，JNI 符号可解析，且 VM 还没开始跑字节码。
        setDataDir(getFilesDir().getAbsolutePath());
        // 同一时机把密度推进去 —— 框架的第一个 Window 就要用（再晚就来不及了）
        setAndroidDensity(getResources().getDisplayMetrics().density);
        super.main();
    }

    /**
     * 递归把 assets 里的一个目录整棵拷到磁盘。
     *
     * <p>{@code AssetManager.list(path)} 对目录返回子项名字、对文件返回空数组，
     * 所以拿子项数就能区分"目录"和"文件"，不必事先知道清单。
     */
    private void copyAssetTree(String assetDir, File dstDir) throws IOException {
        String[] kids = getAssets().list(assetDir);
        if (kids == null) return;
        if (!dstDir.exists() && !dstDir.mkdirs()) {
            throw new IOException("mkdirs 失败: " + dstDir);
        }
        for (String k : kids) {
            String child = assetDir + "/" + k;
            String[] sub = getAssets().list(child);
            if (sub != null && sub.length > 0) {
                copyAssetTree(child, new File(dstDir, k));
            } else {
                try {
                    copyAsset(child, new File(dstDir, k));
                } catch (IOException e) {
                    Log.e(TAG, "跳过 " + child, e);
                }
            }
        }
    }

    private void copyAsset(String name, File dst) throws IOException {
        File p = dst.getParentFile();
        if (p != null && !p.exists() && !p.mkdirs()) {
            throw new IOException("mkdirs 失败: " + p);
        }
        try (InputStream in = getAssets().open(name);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
