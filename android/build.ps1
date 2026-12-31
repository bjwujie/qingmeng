# build.ps1 -- PowerShell port of build.sh (no bash/WSL on this machine).
# Steps: reuse/compile libleno.so -> compile bytecode -> aapt2 -> javac -> d8
#        -> apkadd injection -> zipalign + sign.
param(
    [switch]$BuildSo,
    [string]$Abi = "arm64-v8a"
)
$ErrorActionPreference = "Stop"

$LENOLANG = "D:/LenoLang-main/LenoLang-main"
$APP      = "D:/QingMeng/android"
$OUT      = "$APP/build"
$SDK      = "C:/Users/bjyua/AppData/Local/Android/Sdk"
$JDK      = "D:/Android/jdk-21"
$NDK      = "D:/Android/android-ndk-r26d"
$BT       = "$SDK/build-tools/36.0.0"
$JAR      = "$SDK/platforms/android-35/android.jar"
$API      = 21
$TARGET   = 35
$LENO     = "$LENOLANG/build/leno.exe"
$NDKBIN   = "$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"

function Step($msg) { Write-Host "== $msg ==" -ForegroundColor Cyan }
function Run-Exe($exe, [string[]]$argv) {
    & $exe @argv
    if ($LASTEXITCODE -ne 0) { throw "FAILED($LASTEXITCODE): $exe" }
}

if (-not (Test-Path $JAR))  { throw "android.jar not found: $JAR" }
if (-not (Test-Path $LENO)) { throw "leno.exe not found: $LENO" }
New-Item -ItemType Directory -Force -Path $OUT | Out-Null

Step "1/8 libleno.so (API $API, $Abi)"
$soPath = "$OUT/$Abi/libleno.so"
if ((-not $BuildSo) -and (Test-Path $soPath)) {
    Write-Host "   -> reuse $Abi/libleno.so"
} else {
    $src = Get-Content "$LENOLANG/sources_core.txt", "$LENOLANG/sources_vm.txt" |
        ForEach-Object { $_.Trim() } | Where-Object { $_ -ne "" } | ForEach-Object { $_.Replace('\', '/') }
    $tri = "aarch64-linux-android"; $ffi = "src/module/ffi/leno_ffi_arm64.c"
    if ($Abi -eq "x86_64") { $tri = "x86_64-linux-android"; $ffi = "src/module/ffi/leno_ffi_linux.c" }
    $cc = "$NDKBIN/${tri}${API}-clang"
    New-Item -ItemType Directory -Force -Path "$OUT/$Abi" | Out-Null
    Push-Location $LENOLANG
    try {
        $argv = @("-shared", "-fPIC", "-O2", "-std=c99", "-DLENO_VM_ONLY", "-Wno-typedef-redefinition",
                  "-Isrc", "-Isrc/include") + $src + @($ffi, "$APP/jni/leno_jni.c", "-o", $soPath,
                  "-lm", "-ldl", "-llog")
        Run-Exe $cc $argv
    } finally { Pop-Location }
    & "$NDKBIN/llvm-strip.exe" --strip-unneeded $soPath 2>$null
    Write-Host "   -> $Abi $((Get-Item $soPath).Length) bytes"
}

Step "2/8 compile qingmeng.leno"
Push-Location "$APP/assets/qingmeng"
try { Run-Exe $LENO @("-c", "qingmeng.leno") } finally { Pop-Location }
$lenb = "$APP/assets/qingmeng/qingmeng.lenb"
if (-not (Test-Path $lenb)) { throw "bytecode not generated" }
Write-Host "   -> $lenb $((Get-Item $lenb).Length) bytes"

Step "3/8 compile res/"
Remove-Item "$OUT/res.zip" -ErrorAction SilentlyContinue
Run-Exe "$BT/aapt2.exe" @("compile", "--dir", "$APP/res", "-o", "$OUT/res.zip")

Step "4/8 aapt2 link"
Remove-Item "$OUT/gen", "$OUT/base.apk" -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path "$OUT/gen" | Out-Null
Run-Exe "$BT/aapt2.exe" @("link", "-I", $JAR, "-R", "$OUT/res.zip", "-A", "$APP/assets",
    "--manifest", "$APP/AndroidManifest.xml", "--java", "$OUT/gen",
    "--min-sdk-version", "$API", "--target-sdk-version", "$TARGET",
    "--auto-add-overlay", "-o", "$OUT/base.apk")

Step "5/8 fix asset entry separators"
Run-Exe $LENO @("$LENOLANG/android/tools/assetpaths.leno", "$OUT/base.apk")

Step "6/8 javac"
$CLS = "$OUT/classes_b36"
Remove-Item $CLS -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $CLS | Out-Null
$javaFiles = @()
foreach ($d in @("$APP/java", "$APP/sdl_java", "$OUT/gen")) {
    $javaFiles += Get-ChildItem $d -Recurse -Filter *.java | ForEach-Object { $_.FullName }
}
$argFile = "$OUT/javac_sources.txt"
Set-Content -Path $argFile -Value ($javaFiles | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' }) -Encoding ASCII
Run-Exe "$JDK/bin/javac.exe" @("-J-Duser.language=en", "-J-Duser.country=US", "-source", "8", "-target", "8",
    "-nowarn", "-encoding", "UTF-8", "-classpath", $JAR, "-d", $CLS, "@$argFile")
Write-Host "   java files: $($javaFiles.Count)"

Step "7/8 dex + inject .so"
$DEX = "$OUT/dex_b36"
Remove-Item $DEX -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $DEX | Out-Null
$classFiles = Get-ChildItem $CLS -Recurse -Filter *.class | ForEach-Object { $_.FullName }
# d8 rewrites classes.dex per invocation, so feed it ONE input: pack the class tree into a jar
# (same as the bash script passing every .class at once, minus the command-line length limit)
Add-Type -AssemblyName System.IO.Compression.FileSystem
$clsJar = "$OUT/classes.jar"
Remove-Item $clsJar -ErrorAction SilentlyContinue
[System.IO.Compression.ZipFile]::CreateFromDirectory($CLS, $clsJar)
Write-Host "   classes: $($classFiles.Count) -> $clsJar"
Run-Exe "$JDK/bin/java.exe" @("-cp", "$BT/lib/d8.jar", "com.android.tools.r8.D8", "--lib", $JAR,
    "--min-api", "$API", "--output", $DEX, $clsJar)
Write-Host "   -> classes.dex $((Get-Item "$DEX/classes.dex").Length) bytes"
Copy-Item "$OUT/base.apk" "$OUT/unsigned.apk" -Force
Run-Exe $LENO @("$LENOLANG/android/tools/apkadd.leno", "$OUT/unsigned.apk", "deflate", "$DEX/classes.dex", "classes.dex")
Run-Exe $LENO @("$LENOLANG/android/tools/apkadd.leno", "$OUT/unsigned.apk", "stored", $soPath, "lib/$Abi/libleno.so")
$packed = @()
foreach ($mod in Get-ChildItem "$LENOLANG/build/leno_module" -Directory) {
    $libDir = Join-Path $mod.FullName "lib/android/$Abi"
    if (-not (Test-Path $libDir)) { continue }
    foreach ($so in Get-ChildItem $libDir -Filter *.so) {
        if ($packed -contains $so.Name) { continue }
        $packed += $so.Name
        $st = "$OUT/$Abi/$($so.Name)"
        & "$NDKBIN/llvm-strip.exe" --strip-unneeded $so.FullName -o $st 2>$null
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path $st)) { Copy-Item $so.FullName $st -Force }
        Run-Exe $LENO @("$LENOLANG/android/tools/apkadd.leno", "$OUT/unsigned.apk", "stored", $st, "lib/$Abi/$($so.Name)")
        Write-Host "   + lib/$Abi/$($so.Name) $((Get-Item $st).Length) bytes"
    }
}

Step "8/8 zipalign + sign"
$KS = "$OUT/debug.keystore"
if (-not (Test-Path $KS)) {
    Run-Exe "$JDK/bin/keytool.exe" @("-genkeypair", "-keystore", $KS, "-storepass", "android", "-keypass", "android",
        "-alias", "androiddebugkey", "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
        "-dname", "CN=QingMeng Debug,O=QingMeng,C=CN")
}
Run-Exe "$BT/zipalign.exe" @("-f", "-p", "4", "$OUT/unsigned.apk", "$OUT/aligned.apk")
# keep the existing localized file name (looked up on disk: this script stays pure ASCII,
# otherwise PowerShell 5 mis-decodes the file and mangles non-ASCII literals)
$prev = Get-ChildItem $APP -Filter "*_v0.1.0.apk" -File | Select-Object -First 1
if ($prev) { $APK = $prev.FullName } else { $APK = "$APP/qingmeng_v0.1.0.apk" }
Run-Exe "$JDK/bin/java.exe" @("-jar", "$BT/lib/apksigner.jar", "sign",
    "--ks", $KS, "--ks-pass", "pass:android", "--key-pass", "pass:android",
    "--v1-signing-enabled", "true", "--v2-signing-enabled", "true", "--out", $APK, "$OUT/aligned.apk")
Run-Exe "$JDK/bin/java.exe" @("-jar", "$BT/lib/apksigner.jar", "verify", "--print-certs", $APK)
Write-Host "APK: $APK $((Get-Item $APK).Length) bytes" -ForegroundColor Green
