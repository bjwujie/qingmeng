#!/bin/bash
# ============================================================================
# build.sh —— 把「青檬」打成可安装的 Android APK
# ----------------------------------------------------------------------------
# 与上游 LenoLang/android/build_android.sh 同一条手工链路（aapt2 + javac + d8 + apksigner），
# 独立出来的原因只有三条：
#   1. 包名/应用名独立（com.wujie.qingmeng / 青檬），不覆盖上游 com.leno.app 探针包
#   2. 上游缺 org.libsdl.app.* 的 Java 宿主，这里从 SDL 3.4.20 官方源码带一份
#   3. 上游 android-34 在本机缺失，改用本机已装的 android-35
# ============================================================================
set -euo pipefail

LENOLANG="D:/LenoLang-main/LenoLang-main"
APP="D:/QingMeng/android"
OUT="$APP/build"
SDK="${ANDROID_HOME:-C:/Users/bjyua/AppData/Local/Android/Sdk}"
JDK="${JAVA_HOME:-D:/Android/jdk-21}"
NDK="${ANDROID_NDK_HOME:-D:/Android/android-ndk-r26d}"
BT="$SDK/build-tools/36.0.0"   # 34 的 D8 8.2.2 对 SDL3 匿名类报 NPE，36 的 D8 8.10 正常
JAR="$SDK/platforms/android-35/android.jar"
API=21
TARGET=35
ABIS="${ABIS:-arm64-v8a}"
LENO="$LENOLANG/build/leno.exe"
NDKBIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"

[ -d "$NDKBIN" ] || { echo "找不到 NDK: $NDKBIN"; exit 1; }
[ -f "$JAR" ]    || { echo "找不到 android.jar: $JAR"; exit 1; }
[ -x "$LENO" ]   || { echo "找不到桌面编译器: $LENO"; exit 1; }

mkdir -p "$OUT"

echo "== 1/8 交叉编译 libleno.so (API $API, $ABIS) =="
SRC=$(cd "$LENOLANG" && cat sources_core.txt sources_vm.txt \
      | tr -d '\r' | grep -v '^[[:space:]]*$' | tr '\\' '/')
for ABI in $ABIS; do
    if [ "${SKIP_SO:-0}" = "1" ] && [ -f "$OUT/$ABI/libleno.so" ]; then
        echo "   -> 复用现有 $ABI/libleno.so"
        continue
    fi
    case "$ABI" in
        arm64-v8a) TRI=aarch64-linux-android; FFI=src/module/ffi/leno_ffi_arm64.c ;;
        x86_64)    TRI=x86_64-linux-android;  FFI=src/module/ffi/leno_ffi_linux.c ;;
        *) echo "未知 ABI: $ABI"; exit 1 ;;
    esac
    CC="$NDKBIN/${TRI}${API}-clang"
    mkdir -p "$OUT/$ABI"
    ( cd "$LENOLANG" && "$CC" -shared -fPIC -O2 -std=c99 \
        -DLENO_VM_ONLY -Wno-typedef-redefinition -Isrc -Isrc/include \
        $SRC "$FFI" "$APP/jni/leno_jni.c" \
        -o "$OUT/$ABI/libleno.so" -lm -ldl -llog )
    "$NDKBIN/llvm-strip" --strip-unneeded "$OUT/$ABI/libleno.so" 2>/dev/null || true
    ls -lh "$OUT/$ABI/libleno.so" | awk -v a="$ABI" '{print "   ->", a, $5}'
done

echo "== 2/8 编译青檬字节码 =="
( cd "$APP/assets/qingmeng" && "$LENO" -c qingmeng.leno 2>&1 | grep -E 'error:|warning:|编译成功' || true )
[ -f "$APP/assets/qingmeng/qingmeng.lenb" ] || { echo "字节码未生成"; exit 1; }
ls -lh "$APP/assets/qingmeng/qingmeng.lenb" | awk '{print "   ->", $9, $5}'

echo "== 3/8 编译 res/ 资源 =="
rm -f "$OUT/res.zip"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"

echo "== 4/8 aapt2 link =="
rm -rf "$OUT/gen" "$OUT/base.apk"
mkdir -p "$OUT/gen"
"$BT/aapt2" link \
    -I "$JAR" -R "$OUT/res.zip" -A "$APP/assets" \
    --manifest "$APP/AndroidManifest.xml" \
    --java "$OUT/gen" \
    --min-sdk-version $API --target-sdk-version $TARGET \
    --auto-add-overlay \
    -o "$OUT/base.apk"

echo "== 5/8 修正 assets 子目录条目名（Windows aapt2 反斜杠坑） =="
"$LENO" "$LENOLANG/android/tools/assetpaths.leno" "$OUT/base.apk"

echo "== 6/8 编译 Java（含 SDL3 官方宿主） =="
CLS="$OUT/classes_b36"
mkdir -p "$CLS"
"$JDK/bin/javac" -J-Duser.language=en -J-Duser.country=US \
    -source 8 -target 8 -nowarn -encoding UTF-8 \
    -classpath "$JAR" \
    -d "$CLS" \
    $(find "$APP/java" "$APP/sdl_java" "$OUT/gen" -name '*.java') \
    > "$OUT/javac.log" 2>&1 || {
        cat "$OUT/javac.log"; echo "javac 失败"; exit 1; }
echo "   java 源文件: $(find "$APP/java" "$APP/sdl_java" -name '*.java' | wc -l) 个"

echo "== 7/8 dex + 注入 .so =="
DEX="$OUT/dex_b36"
mkdir -p "$DEX"
"$JDK/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
    --lib "$JAR" --min-api $API --output "$DEX" \
    $(find "$CLS" -name '*.class')

cp "$OUT/base.apk" "$OUT/unsigned.apk"
"$LENO" "$LENOLANG/android/tools/apkadd.leno" "$OUT/unsigned.apk" deflate \
    "$DEX/classes.dex" classes.dex
for ABI in $ABIS; do
    "$LENO" "$LENOLANG/android/tools/apkadd.leno" "$OUT/unsigned.apk" stored \
        "$OUT/$ABI/libleno.so" "lib/$ABI/libleno.so"
    PACKED=""
    for PKG_LIBS in "$LENOLANG"/build/leno_module/*/lib/android/"$ABI"; do
        [ -d "$PKG_LIBS" ] || continue
        for so in "$PKG_LIBS"/*.so; do
            [ -f "$so" ] || continue
            NAME="$(basename "$so")"
            case " $PACKED " in *" $NAME "*) continue;; esac
            PACKED="$PACKED $NAME"
            ST="$OUT/$ABI/$NAME"
            "$NDKBIN/llvm-strip" --strip-unneeded "$so" -o "$ST" 2>/dev/null || cp "$so" "$ST"
            "$LENO" "$LENOLANG/android/tools/apkadd.leno" "$OUT/unsigned.apk" stored \
                "$ST" "lib/$ABI/$NAME"
            echo "   + lib/$ABI/$NAME  $(wc -c < "$ST") bytes"
        done
    done
done

echo "== 8/8 zipalign + 签名 =="
KS="$OUT/debug.keystore"
if [ ! -f "$KS" ]; then
    "$JDK/bin/keytool" -genkeypair -keystore "$KS" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=QingMeng Debug,O=QingMeng,C=CN" >/dev/null 2>&1
fi
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
APK="$APP/青檬_v0.1.0.apk"
"$JDK/bin/java" -jar "$BT/lib/apksigner.jar" sign \
    --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --v1-signing-enabled true --v2-signing-enabled true \
    --out "$APK" "$OUT/aligned.apk"
"$JDK/bin/java" -jar "$BT/lib/apksigner.jar" verify --print-certs "$APK" | head -4
ls -lh "$APK" | awk '{print "APK:", $9, $5}'
echo "完成: $APK"
