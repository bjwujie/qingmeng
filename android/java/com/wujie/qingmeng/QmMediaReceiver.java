package com.wujie.qingmeng;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 通知栏媒体按钮接收器。
 *
 * <p>不直接碰播放器状态：只把按钮翻译成一个内部 SDL 键码投进事件队列，
 * 由 Leno 主循环里的 handleEvent 统一执行（VM 单线程，避免跨线程改状态）。
 */
public class QmMediaReceiver extends BroadcastReceiver {
    public static final String ACT_NEXT  = "com.wujie.qingmeng.MEDIA_NEXT";
    public static final String ACT_PREV  = "com.wujie.qingmeng.MEDIA_PREV";
    public static final String ACT_PLAY  = "com.wujie.qingmeng.MEDIA_PLAY";
    public static final String ACT_PAUSE = "com.wujie.qingmeng.MEDIA_PAUSE";
    public static final String ACT_TOGGLE = "com.wujie.qingmeng.MEDIA_TOGGLE";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = intent.getAction();
        int code = 204;                       // F13 = 播放/暂停
        if (ACT_NEXT.equals(a))  code = 205;  // F14 = 下一曲
        if (ACT_PREV.equals(a))  code = 206;  // F15 = 上一曲
        if (ACT_PLAY.equals(a))  code = 207;  // F16 = 强制播放
        if (ACT_PAUSE.equals(a)) code = 208;  // SDL_SCANCODE_F17 = 强制暂停
        SdlActivity.injectMediaKey(code);
    }
}
