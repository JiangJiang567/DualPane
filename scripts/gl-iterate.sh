#!/usr/bin/env bash
# 0.1.94 GL shader 真机迭代：编译 NDS so → 打包 → 装包 → 重载 ROM → 读落盘日志
set -e
NDK=/e/DevKit/android-sdk/ndk/26.3.11579264/toolchains/llvm/prebuilt/windows-x86_64/bin
NINJA=/e/DevKit/android-sdk/cmake/3.31.6/bin/ninja.exe
DEV=192.168.124.10:34749
ADB="adb -s $DEV"
LOGDIR=/sdcard/Android/data/io.dualpane.app/files

cd E:/DualPane/.native-build
"$NINJA" dualpane 2>&1 | tail -2
"$NDK/llvm-strip.exe" --strip-unneeded libdualpane.so
cp libdualpane.so E:/DualPane/app/src/main/jniLibs/arm64-v8a/libdualpane.so
cd E:/DualPane
gradle assembleRelease 2>&1 | tail -2
adb connect "$DEV" 2>&1 | tail -1
for i in 1 2 3; do
  $ADB get-state >/dev/null 2>&1 && break
  adb connect "$DEV" >/dev/null 2>&1 || true
  sleep 2
done
$ADB install -r app/build/outputs/apk/release/app-release.apk 2>&1 | tail -1
$ADB shell "am force-stop io.dualpane.app; rm -f $LOGDIR/melon-log.txt"
$ADB shell "am start -n io.dualpane.app/.MainActivity" >/dev/null 2>&1
sleep 3
$ADB shell "input tap 1706 945"; sleep 1
$ADB shell "input tap 921 595"; sleep 2
$ADB shell "input tap 1263 612"; sleep 14
echo "=== 落盘错误 ==="
$ADB shell "cat $LOGDIR/melon-log.txt 2>/dev/null" 2>&1 | tr -d '\r' | grep -iE "GLFAIL|ERROR|failed to compile" | head -20 || true
echo "=== 渲染模式 ==="
$ADB shell "grep -E '渲染：|GL 渲染|EGL' $LOGDIR/native-stage.txt" 2>&1 | tr -d '\r' | tail -3
