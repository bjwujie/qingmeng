// ============================================================================
// Leno Android JNI 胶水
// ----------------------------------------------------------------------------
// 职责只有三件（刻意保持薄，理由见 docs 的讨论：桥比 VM 值钱）：
//   1. JNI_OnLoad 存下 JavaVM ⇒ 后续任何 native 线程都能 Attach
//   2. 把 stdout 接到匿名管道，后台线程收字节流回传给 Java
//      （Leno 的 print 走 fwrite(stdout) + fflush，见 src/module/io/io.c）
//   3. 调 `lenolang_run_lenb()` 跑字节码
//
// 为什么用 jbyteArray 而不是 NewStringUTF：NewStringUTF 吃的是 **modified UTF-8**，
//   对 4 字节序列（emoji / 生僻字）解码是错的；而且 pipe 读到的块可能在多字节字符
//   中间截断。改传原始字节 + Java 侧 StandardCharsets.UTF_8 解码，两个问题一起没了。
//
// 线程模型：runLenb 在 Java 的后台线程里同步跑（VM 是单线程执行模型）；
//   输出回传走独立 reader 线程 ⇒ 必须 AttachCurrentThread（JNI 不 attach 会崩）。
// ============================================================================

#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <pthread.h>
#include <errno.h>
#include <dlfcn.h>
#include <sys/stat.h>

#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "leno_jni", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "leno_jni", __VA_ARGS__)

#include "leno_vm_runtime.h"
#include "leno_error.h"
#include "leno_serialize.h"   // LENO_BIN_VERSION（buildInfo 里报出来，排查"字节码版本不符"用）

static JavaVM* g_vm = NULL;
static jobject g_activity = NULL;      // SdlActivity 的全局引用（registerHost 注册）
static jobject g_sink = NULL;          // stdout 回传目标（可能就是 g_activity）
static jmethodID g_on_output = NULL;   // void onOutput(byte[])
static int g_ready = 0;                // stdout 是否已接管（只接管一次）
static int g_pipe_w = -1;              // 管道写端（fd 1 被 dup2 到它）
static int g_saved_stdout = -1;        // 原来的 fd 1，收尾时还回去
static int g_saved_stderr = -1;        // 原来的 fd 2

// ---------------------------------------------------------------------------
// 行缓冲：只有遇到 '\n' 才回调 Java。
// 目的：pipe 的一次 read 很可能切在多字节 UTF-8 字符中间，整块直接解码会花屏。
//   攒到换行为止再送 ⇒ 一次回调永远是一整行合法 UTF-8（末尾残留由 flush 兜底）。
// ---------------------------------------------------------------------------
typedef struct {
    char* data;
    size_t len;
    size_t cap;
} OutBuf;

static OutBuf g_out = { NULL, 0, 0 };

static int outbuf_push(OutBuf* b, const char* p, size_t n) {
    if (b->len + n + 1 > b->cap) {
        size_t cap = (b->cap ? b->cap * 2 : 4096);
        while (cap < b->len + n + 1) cap *= 2;
        char* nd = (char*)realloc(b->data, cap);
        if (!nd) return 0;
        b->data = nd;
        b->cap = cap;
    }
    memcpy(b->data + b->len, p, n);
    b->len += n;
    b->data[b->len] = '\0';
    return 1;
}

// 逐行镜像到 logcat。
// 为什么需要：自动化的能力探针一次输出几十行，靠截图 OCR 认字既慢又会错；
//   镜像之后 `adb logcat -s leno_jni` 就能直接 grep 结果。
// 为什么逐行而不是整块：logcat 单条上限约 4KB，且含 '\n' 的条目在 `-v brief` 下会被拆得难看。
static void mirror_to_logcat(const char* p, size_t cut) {
    size_t start = 0;
    while (start < cut) {
        size_t end = start;
        while (end < cut && p[end] != '\n') end++;
        size_t n = end - start;
        if (n > 0) {
            // 单行过长时截断：避免被 logcat 的上限悄悄截掉尾部，看不出是"截断"还是"就这么多"
            if (n > 900) { LOGI("%.*s …(truncated)", 900, p + start); }
            else         { LOGI("%.*s", (int)n, p + start); }
        }
        start = (end < cut) ? end + 1 : cut;
    }
}

// 把 buf 里到最后一个 '\n' 为止的内容交给 Java，剩余部分留在缓冲里
static void outbuf_emit_lines(JNIEnv* env, OutBuf* b, int force) {
    if (!b->len) return;
    size_t cut = b->len;
    if (!force) {
        size_t i = b->len;
        while (i > 0 && b->data[i - 1] != '\n') i--;
        if (i == 0) return;          // 还没有完整行 ⇒ 等
        cut = i;
    }
    mirror_to_logcat(b->data, cut);

    // SDL 形态的宿主没有 TextView（界面是 SDLSurface）⇒ g_sink 为空，
    // 输出只走 logcat。这里必须容忍空 sink，否则整条 print 链路会段错误。
    if (g_sink && g_on_output) {
        jbyteArray arr = (*env)->NewByteArray(env, (jsize)cut);
        if (!arr) return;
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)cut, (const jbyte*)b->data);
        (*env)->CallVoidMethod(env, g_sink, g_on_output, arr);
        (*env)->DeleteLocalRef(env, arr);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    // 去掉已发出的部分；缓冲区缩到 0 但保留已分配的堆（下一行直接复用）
    memmove(b->data, b->data + cut, b->len - cut);
    b->len -= cut;
    b->data[b->len] = '\0';
}

static void* reader_main(void* arg) {
    int fd = (int)(intptr_t)arg;
    char chunk[2048];
    JNIEnv* env = NULL;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;

    for (;;) {
        ssize_t n = read(fd, chunk, sizeof(chunk));
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;                     // 写端全关 ⇒ EOF
        if (!outbuf_push(&g_out, chunk, (size_t)n)) break;
        outbuf_emit_lines(env, &g_out, 0);
    }
    outbuf_emit_lines(env, &g_out, 1);          // 收尾：没有换行的尾巴也要送出去
    close(fd);
    (*g_vm)->DetachCurrentThread(g_vm);
    return NULL;
}

// 取当前线程的 JNIEnv（nativeRunMain 出的线程未必有 env 参数，兜底 Attach 一次）
static JNIEnv* jni_env_current(void) {
    JNIEnv* env = NULL;
    if (!g_vm) return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void**)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) == JNI_OK) return env;
    return NULL;
}

// 接管 fd 1。必须在第一次跑字节码**之前**调用，且只调一次。
// sink 允许为 NULL：若 registerHost 已注册 SdlActivity，就自动接到它的 onOutput(byte[])
// （青檬靠这条把 [QMSTATE] 行传给 Java 侧更新 MediaSession 通知），否则只镜像 logcat。
static int stdout_hook_install(JNIEnv* env, jobject sink) {
    if (g_ready) return 1;
    if (!env) env = jni_env_current();

    if (g_activity && g_on_output) {
        g_sink = g_activity;              // 已在 registerHost 里建好全局引用，勿重复 NewGlobalRef
    } else if (sink && env) {
        g_sink = (*env)->NewGlobalRef(env, sink);
        if (!g_sink) return 0;

        jclass cls = (*env)->GetObjectClass(env, sink);
        g_on_output = (*env)->GetMethodID(env, cls, "onOutput", "([B)V");
        (*env)->DeleteLocalRef(env, cls);
        if (!g_on_output) return 0;
    } else {
        g_sink = NULL;
        g_on_output = NULL;
    }

    int fds[2];
    if (pipe(fds) != 0) { LOGE("pipe 失败 errno=%d", errno); return 0; }

    g_saved_stdout = dup(1);
    g_saved_stderr = dup(2);
    g_pipe_w = fds[1];

    // Leno 的 print 自己会 fflush；这里再把 stdout 设成无缓冲，保证顺序与实时性
    setvbuf(stdout, NULL, _IONBF, 0);
    setvbuf(stderr, NULL, _IONBF, 0);
    fflush(stdout);
    fflush(stderr);

    // ⚠ 必须把**写端**（fds[1]）dup 到 fd 1：这里一开始写成 fds[0]，
    //   结果是 fd 1 变成读端 ⇒ printf 写自己 ⇒ EBADF 静默失败，
    //   reader 永远读到 0 字节（屏上只有 host 那几行，VM 的 print 全丢）。
    // fd 2 也要接：Leno 的运行期错误全走 stderr（`fprintf(stderr, "[错误]…")`），
    //   而 Android 的 app 进程**不会**把 native stderr 送到 logcat ⇒ 不接就等于吞掉所有报错。
    if (dup2(fds[1], 1) < 0 || dup2(fds[1], 2) < 0) {
        LOGE("dup2 失败 errno=%d", errno);
        return 0;
    }

    pthread_t th;
    if (pthread_create(&th, NULL, reader_main, (void*)(intptr_t)fds[0]) != 0) {
        LOGE("pthread_create 失败");
        return 0;
    }
    pthread_detach(th);

    g_ready = 1;
    return 1;
}

static void stdout_hook_restore(void) {
    if (!g_ready) return;
    fflush(stdout);
    fflush(stderr);
    if (g_saved_stdout >= 0) {
        dup2(g_saved_stdout, 1);
        close(g_saved_stdout);
        g_saved_stdout = -1;
    }
    if (g_saved_stderr >= 0) {
        dup2(g_saved_stderr, 2);
        close(g_saved_stderr);
        g_saved_stderr = -1;
    }
    if (g_pipe_w >= 0) {
        close(g_pipe_w);          // 写端关闭 ⇒ reader 收到 EOF 后自行退出
        g_pipe_w = -1;
    }
    g_ready = 0;
}

// ---------------------------------------------------------------------------
// 【历史坑，留档免得下次又踩】SDL3 的 JavaVM 是靠它自己的 JNI_OnLoad 缓存的，
// 而 dlopen 不会触发 JNI_OnLoad ⇒ SDL 内部报 "Failed, there is no JavaVM"，
// Android 上 SDL_Init 直接失败。
//
// 试过在这里 dlopen("libSDL3.so") 后手动调它的 JNI_OnLoad(vm, NULL)：
// **会让进程直接 abort** —— SDL 的 JNI_OnLoad 里会 FindClass("org/libsdl/app/SDLActivity")
// 并 RegisterNatives，宿主里没有这个类 ⇒ 抛 pending exception，ART 于是
// `art::Thread::AssertNoPendingException` 直接杀进程（实测 tombstone 栈：
//   ClassLinker::FindClass → Thread::Abort）。
//
// ★ 2026-11-19 已解决：改成 SDL 官方形态 —— 见 com.leno.app.SdlActivity
//   （继承 org.libsdl.app.SDLActivity，SDL3 由 System.loadLibrary 加载 ⇒
//    JNI_OnLoad 正常跑，JavaVM 缓存到位），入口就是本文件末尾的 leno_sdl_main()。
// ---------------------------------------------------------------------------

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

// ---------------------------------------------------------------------------
// void setDataDir(String dir)
//   把 app 的可写目录（getFilesDir()）交给 VM。
//   为什么必须显式给：Android 沙箱里 `_tmpdir()` 取不到 TMPDIR，原来会退到 "/tmp"
//   —— 那个路径既不存在也不可写，任何落盘都会失败，而报错点离原因很远。
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_com_wujie_qingmeng_MainActivity_setDataDir(JNIEnv* env, jobject thiz, jstring jdir) {
    (void)thiz;
    if (!jdir) return;
    const char* dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    if (dir) {
        leno_set_data_dir(dir);
        LOGI("dataDir = %s", dir);
        (*env)->ReleaseStringUTFChars(env, jdir, dir);
    }
}

// ---------------------------------------------------------------------------
// int runLenb(String absPath)
//   返回 VM 的退出码：0 = 正常；非 0 = 脚本/VM 报错（与桌面 `leno_vm app.lenb` 同口径）
// ---------------------------------------------------------------------------
JNIEXPORT jint JNICALL
Java_com_wujie_qingmeng_MainActivity_runLenb(JNIEnv* env, jobject thiz, jstring jpath) {
    if (!g_vm) (*env)->GetJavaVM(env, &g_vm);
    if (!stdout_hook_install(env, thiz)) {
        return -900;   // 挂钩失败（pipe/线程创建失败）—— 明确区别于 VM 的退出码
    }

    const char* path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return -901;

    LOGI("runLenb 开始: %s", path);
    leno_error_init();                       // 幂等；Android 上 fd1/fd2 都有效 ⇒ 不会抢重定向
    int rc = lenolang_run_lenb(path);        // ← 真正的入口（src/vm_main.c 导出）
    LOGI("VM 返回 %d", rc);

    (*env)->ReleaseStringUTFChars(env, jpath, path);
    stdout_hook_restore();
    return (jint)rc;
}

// 供 Java 侧确认 .so 真的加载成功、以及跑的是哪套 ABI
JNIEXPORT jstring JNICALL
Java_com_wujie_qingmeng_MainActivity_buildInfo(JNIEnv* env, jobject thiz) {
    char buf[256];
    snprintf(buf, sizeof(buf),
             "leno vm / android / %s / ptr=%d / LENO_BIN_VERSION=%d",
#if defined(__aarch64__)
             "arm64-v8a",
#elif defined(__arm__)
             "armeabi-v7a",
#elif defined(__x86_64__)
             "x86_64",
#else
             "unknown",
#endif
             (int)(sizeof(void*) * 8),
             LENO_BIN_VERSION);
    return (*env)->NewStringUTF(env, buf);
}

// ---------------------------------------------------------------------------
// SDL 形态宿主（com.leno.app.SdlActivity）用的同一份 setDataDir
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_com_wujie_qingmeng_SdlActivity_setDataDir(JNIEnv* env, jclass cls, jstring jdir) {
    (void)cls;
    if (!jdir) return;
    const char* dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    if (dir) {
        leno_set_data_dir(dir);
        LOGI("dataDir = %s", dir);
        (*env)->ReleaseStringUTFChars(env, jdir, dir);
    }
}

// ---------------------------------------------------------------------------
// void setAndroidDensity(float density)
//   把 Android 的**真实屏幕密度**（densityDpi / 160，例如 420dpi ⇒ 2.625）交给框架。
//
//   为什么必须由 Java 侧给：SDL 3.4.20 的 Android 后端**不填**这两个值 ——
//     · SDL_GetWindowDisplayScale(win)      ⇒ 恒 1.0（后端未实现）
//     · SDL_DisplayMode.pixel_density       ⇒ 恒 1.0（Android 没赋值）
//   实测 AVD（720x1280 / 420dpi）两者都给 1.0，而窗口尺寸 1217 又确实是物理像素
//   ⇒ 框架按 1.0 算就等于**什么都没适配**（13px 字只有 5dp、点不中）✗
//   Java 的 `getResources().getDisplayMetrics().density` 才是那个 2.625 ✓
//
//   为什么走 SDL hint 而不是新 builtin / 函数指针表：hint 是纯字符串键值对，
//   Leno 侧只要一行 `SDL_GetHint` 就能读（见 sdl_core.getPlatformDensity）——
//   不必为传递一个 float 去改 VM 的 builtin 表或加一套 JNI 缓存。
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_com_wujie_qingmeng_SdlActivity_setAndroidDensity(JNIEnv* env, jclass cls, jfloat density) {
    (void)env; (void)cls;
    char buf[32];
    snprintf(buf, sizeof(buf), "%.4f", (double)density);
    // libSDL3.so 已由 System.loadLibrary("SDL3") 加载（SdlActivity.getLibraries 的第一个），
    //   这里 dlopen 同一路径只是加引用计数、拿到同一个 handle ⇒ 符号可解析 ✓
    void* h = dlopen("libSDL3.so", RTLD_NOW | RTLD_GLOBAL);
    if (!h) h = dlopen("libSDL3.so.0", RTLD_NOW | RTLD_GLOBAL);
    if (!h) { LOGE("setAndroidDensity: dlopen libSDL3.so 失败: %s", dlerror()); return; }
    int (*set_hint)(const char*, const char*) =
        (int (*)(const char*, const char*))dlsym(h, "SDL_SetHint");
    if (!set_hint) { LOGE("setAndroidDensity: 找不到 SDL_SetHint"); return; }
    set_hint("LENO_ANDROID_DENSITY", buf);
    LOGI("androidDensity = %s", buf);
}

// ---------------------------------------------------------------------------
// void injectBackKey()
//   把 Android 的**返回键**变成一条真正的 SDL key 事件，交给 VM 处理。
//
//   为什么必须自己注入（这是 SDL3 的一个坑）：
//     `SDL_HINT_ANDROID_TRAP_BACK_BUTTON` 只是让 `SDLActivity.onBackPressed()`
//     **不再调用 super**（不 finish Activity），它**不会**发任何事件到 SDL 队列
//     —— 见 SDLActivity.java:731-735，那儿只有一句 `return`。
//     实测：只设 hint 的话，按返回键**毫无反应**（比直接退出还糟）✗
//   ⇒ 必须由宿主在 onBackPressed 里自己投一条 KEY_DOWN（scancode = AC_BACK）。
//
//   为什么用 SDL_GetKeyboardFocus 取 windowID：事件带 windowID=0 时框架找不到窗口，
//   会被当成"无归属事件"直接丢掉 ⇒ 返回键无效。有焦点的那个就是该收键的窗口 ✓
//   （Android 单窗口模型下必然拿到主窗口；桌面上这个函数只用于自测，不影响任何东西）
// ---------------------------------------------------------------------------
// 通用：往 SDL 事件队列投一对 KEY_DOWN / KEY_UP（由 Leno 侧 handleEvent 识别 scancode）
static void inject_sdl_key(int sc) {
    void* h = dlopen("libSDL3.so", RTLD_NOW | RTLD_GLOBAL);
    if (!h) h = dlopen("libSDL3.so.0", RTLD_NOW | RTLD_GLOBAL);
    if (!h) { LOGE("inject_sdl_key: dlopen libSDL3.so 失败: %s", dlerror()); return; }

    int (*push_event)(void*) = (int (*)(void*))dlsym(h, "SDL_PushEvent");
    void* (*get_focus)(void) = (void* (*)(void))dlsym(h, "SDL_GetKeyboardFocus");
    uint32_t (*get_wid)(void*) = (uint32_t (*)(void*))dlsym(h, "SDL_GetWindowID");
    if (!push_event) { LOGE("inject_sdl_key: 找不到 SDL_PushEvent"); return; }

    uint32_t wid = 0;
    if (get_focus && get_wid) {
        void* win = get_focus();
        // 切后台（控制中心/锁屏下拉）时键盘焦点为 NULL ⇒ 退回拿第一个窗口的 ID；
        // 否则事件 windowID=0，会被框架当"无归属事件"丢掉 ⇒ 媒体键在后台全失灵 ✗
        if (!win) {
            void** (*get_wins)(int*) = (void** (*)(int*))dlsym(h, "SDL_GetWindows");
            if (get_wins) {
                int n = 0;
                void** arr = get_wins(&n);
                if (arr && n > 0) win = arr[0];
                if (arr) {
                    void (*sdl_free)(void*) = (void (*)(void*))dlsym(h, "SDL_free");
                    if (sdl_free) sdl_free(arr);
                }
            }
        }
        if (win) wid = get_wid(win);
    }

    // SDL_Event 是 128 字节 union；SDL3 的 SDL_KeyboardEvent 真实字段偏移：
    //   type=0 timestamp=8 windowID=16 which=20 state=21 repeat=22 padding=23
    //   scancode=24 key=28 mod=32 padding2=34 raw=40
    //   （旧版 injectBackKey 把 scancode 错写到 28/key 与 32/mod，scancode 一直是 0；
    //     真机返回键之所以正常，是 SDL Android 后端自己投递的 AC_BACK，没走这个函数 ✗）
    unsigned char buf[128];

    for (int phase = 0; phase < 2; phase++) {
        memset(buf, 0, sizeof(buf));
        *(uint32_t*)(buf + 0)  = (phase == 0) ? 0x300u : 0x301u;   // KEY_DOWN / KEY_UP
        *(uint32_t*)(buf + 16) = wid;
        *(uint8_t*)(buf + 20)  = 1;                                // which = keyboard
        *(uint8_t*)(buf + 21)  = (phase == 0) ? 1 : 0;             // state = PRESSED/RELEASED
        *(uint8_t*)(buf + 22)  = 0;                                // repeat = false
        *(uint32_t*)(buf + 24) = (uint32_t)sc;                     // SDL_Scancode
        *(uint32_t*)(buf + 28) = (uint32_t)sc | (1u << 30);        // SDLK = scancode | MASK
        push_event(buf);
    }
    LOGI("inject_sdl_key: wid=%u sc=%d 已投递", wid, sc);
}

JNIEXPORT void JNICALL
Java_com_wujie_qingmeng_SdlActivity_injectBackKey(JNIEnv* env, jclass cls) {
    (void)env; (void)cls;
    inject_sdl_key(282);                                           // SDL_SCANCODE_AC_BACK
}

// 通知栏 / MediaSession / 蓝牙线控 → Leno 播放器。
// 用 F13..F16 作内部协议键（Android 无这些物理键，不会误触）：
//   204=播放/暂停, 205=下一曲, 206=上一曲, 207=强制播放, 208=强制暂停
JNIEXPORT void JNICALL
Java_com_wujie_qingmeng_SdlActivity_injectMediaKey(JNIEnv* env, jclass cls, jint code) {
    (void)env; (void)cls;
    inject_sdl_key((int)code);
}

// 往 SDL hint 写一个键值（用于 Java → Leno 传非按键类参数，例如进度条目标位置）
static void sdl_set_hint_str(const char* name, const char* value) {
    void* h = dlopen("libSDL3.so", RTLD_NOW | RTLD_GLOBAL);
    if (!h) h = dlopen("libSDL3.so.0", RTLD_NOW | RTLD_GLOBAL);
    if (!h) { LOGE("sdl_set_hint_str: dlopen libSDL3.so 失败: %s", dlerror()); return; }
    int (*set_hint)(const char*, const char*) =
        (int (*)(const char*, const char*))dlsym(h, "SDL_SetHint");
    if (!set_hint) { LOGE("sdl_set_hint_str: 找不到 SDL_SetHint"); return; }
    set_hint(name, value);
}

// 系统媒体卡片 / 控制中心拖动进度条（MediaSession.Callback.onSeekTo）
//   → 把目标位置（毫秒）写进 SDL hint "QM_SEEK_MS"，再投 F18(209) 键让 Leno 读取并 seek。
//   为什么复用 hint：和 setAndroidDensity 同一条路（纯字符串键值，Leno 侧 SDL3.getHint 直接读），
//   不必为传一个 long 去给 VM 加 builtin / JNI 缓存。
JNIEXPORT void JNICALL
Java_com_wujie_qingmeng_SdlActivity_injectMediaSeek(JNIEnv* env, jclass cls, jlong ms) {
    (void)env; (void)cls;
    if (ms < 0) ms = 0;
    char buf[32];
    snprintf(buf, sizeof(buf), "%lld", (long long)ms);
    sdl_set_hint_str("QM_SEEK_MS", buf);
    inject_sdl_key(209);
}

// 把 SdlActivity 实例交给 stdout hook，用于把 [QMSTATE] 行回传 Java 更新媒体通知
JNIEXPORT void JNICALL
Java_com_wujie_qingmeng_SdlActivity_registerHost(JNIEnv* env, jclass cls, jobject act) {
    (void)cls;
    if (!act) return;
    if (g_activity) (*env)->DeleteGlobalRef(env, g_activity);
    g_activity = (*env)->NewGlobalRef(env, act);
    jclass c = (*env)->GetObjectClass(env, act);
    g_on_output = (*env)->GetMethodID(env, c, "onOutput", "([B)V");
    (*env)->DeleteLocalRef(env, c);
    if (!g_on_output) LOGE("registerHost: 找不到 onOutput([B)V");
    else LOGI("registerHost: 已注册 Java 宿主");
}

// ---------------------------------------------------------------------------
// int leno_sdl_main(int argc, char** argv)
//
//   SDL 官方宿主约定的入口：由 SDLActivity 的 SDLThread →
//   nativeRunMain("libleno.so", "leno_sdl_main", args) → SDL_RunApp(...) 调进来。
//   **运行在 SDL 认定的主线程上**，这是 SDL_Init(VIDEO) 能成功的前提。
//
//   argv[0] 是 SDL 固定塞的 "app_process"，argv[1] 是 Java 侧 getArguments() 给的
//   .lenb 绝对路径。
// ---------------------------------------------------------------------------
__attribute__((visibility("default")))
int leno_sdl_main(int argc, char** argv) {
    if (!g_vm) {
        // 正常路径下 libleno.so 是被 System.loadLibrary("leno") 加载的，
        // JNI_OnLoad 已经存过 vm；这里兜底一次，避免被别的加载方式拉起来时崩。
        LOGE("leno_sdl_main: 没有 JavaVM（libleno.so 不是被 System.loadLibrary 加载的？）");
    }

    const char* path = (argc > 1) ? argv[1] : NULL;
    if (!path || path[0] == '\0') {
        LOGE("leno_sdl_main: 缺少 .lenb 路径（argv 里只有一个元素）");
        return -901;
    }

    // 输出镜像 logcat；若 registerHost 已注册 SdlActivity，同时把行回传给 onOutput(byte[])
    stdout_hook_install(NULL, g_activity);

    LOGI("leno_sdl_main: %s（主线程）", path);
    leno_error_init();
    int rc = lenolang_run_lenb(path);
    LOGI("VM 返回 %d", rc);

    stdout_hook_restore();
    return rc;
}
