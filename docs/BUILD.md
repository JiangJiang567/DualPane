# DualPane 构建说明

> 基线版本 1.0.1。只写「现在怎么把包编出来」，改了什么、为什么改，看 `docs/待办清单.md`（不入库）。

---

## 1 环境

| 项 | 值 |
| --- | --- |
| JDK | 17（`JAVA_HOME` 指到 JDK 根目录，不是 `bin`） |
| Android SDK | `compileSdk 34`，`minSdk 24`，`targetSdk 34` |
| NDK | r26d（`26.3.11579264`） |
| CMake（native） | ≥ 3.25；SDK 自带的 3.22.1 编 Azahar 会直接报错 |
| Gradle | 8.5 |
| ABI | 只出 `arm64-v8a` |

---

## 2 打正式包

### 2.0 前提：`jniLibs` 里必须已有 `.so`

从 1.0.2 起 `app/src/main/jniLibs/` **不进仓库**（`.gitignore` 已排除）。历史里 300 多次重复提交把这批 `.so` 攒到 80 MB，是仓库瘦身的主要目标。代价是：新 clone 下来直接 `assembleRelease`，包里会缺 `libdualpane*.so`，装上去一开模拟器就 `UnsatisfiedLinkError`。

所以完整链路是「先编 native，再打包」：

```powershell
# 1) 首次配置（只需一次；已有 .native-build 可跳过）
& "<cmake>\bin\cmake.exe" -S <工程根>\app\src\main\cpp -B <工程根>\.native-build `
    -G Ninja -DCMAKE_TOOLCHAIN_FILE=<ndk>\build\cmake\android.toolchain.cmake `
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DCMAKE_BUILD_TYPE=Release

# 2) 编出 libdualpane.so
& "<cmake>\bin\cmake.exe" --build <工程根>\.native-build --target dualpane

# 3) strip 后放进 jniLibs（assembleRelease 只从这里取 .so）
& "<ndk>\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe" --strip-unneeded <产物 so>

# 4) 确认目录里 9 个库齐全，再走下面的打包
Get-ChildItem <工程根>\app\src\main\jniLibs\arm64-v8a
```

需要的 9 个库：`libdualpane` `libdualpane3ds` `libdualpane3ds_vk` `libdualpane_gba` `libdualpane_md` `libdualpane_nes` `libdualpane_ps1` `libdualpane_ps1core` `libdualpane_snes`。

改过 native 之后再走 §3。

### 2.1 打包

```powershell
$env:JAVA_HOME = "<你的 JDK17 路径>"
& "<gradle 路径>\bin\gradle.bat" -p <工程根> :app:assembleRelease --offline
```

产物：`app/build/outputs/apk/release/app-release.apk`

签名读 `gradle.properties` 里这四个属性（缺省回落到本机调试密钥库，那样只有本机能装、不能给别人升级）：

```
DUALPANE_STORE_FILE=<jks 路径>
DUALPANE_STORE_PASSWORD=
DUALPANE_KEY_ALIAS=
DUALPANE_KEY_PASSWORD=
```

`gradle.properties` 与 `*.jks` 都在 `.gitignore` 里，**不要提交**。

---

## 3 改 native 之后

gradle **不会**自动重编 native。改了 `app/src/main/cpp/` 下任何文件（包括内核源码）都要手工走这四步：

```powershell
# 1) 编
& "<cmake>\bin\cmake.exe" --build <工程根>\.native-build --target dualpane
# 2) 瘦身
& "<ndk>\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe" --strip-unneeded <产物 so>
# 3) 覆盖 JNI 目录（不覆盖的话 assembleRelease 打进去的还是旧 so）
#    app/src/main/jniLibs/arm64-v8a/libdualpane.so
# 4) 再跑 §2 打包
```

漏掉第 3 步是这里最容易踩的坑：包编成功、装上跑，行为却完全没变。

---

## 4 装到真机

```powershell
adb install -r -d app-release.apk
```

- 覆盖升级用 `-r`；`-d` 允许 versionCode 回退，调试期间有用。
- 全新安装走系统安装器的话，部分 ROM 会拦「未知来源」，用
  `am start -a VIEW -d file:///sdcard/Download/x.apk -t application/vnd.android.package-archive` 拉起安装页。
- 「所有文件访问」权限授权页：
  `am start -a android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION -d package:<包名>`

---

## 5 3DS 内核（Azahar）的上游补丁

Azahar 是以上游源码为工作副本、在本地打补丁后编成静态库的。升级上游后要**重新确认这三条**仍然生效：

### 5.1 允许 Android 用软渲染

`CMakeLists.txt` 里上游写的是

```cmake
CMAKE_DEPENDENT_OPTION(ENABLE_SOFTWARE_RENDERER "Enables the software renderer" ON "NOT ANDROID" OFF)
```

改成无条件 `option(... ON)`。原因：DualPane 取帧走 CPU 读像素，Android 上只有软渲染这条路；副作用是 core 体积略增。

### 5.2 `constexpr std::string` 改成 `inline const`

`src/common/android_utils.h` 里的 `static constexpr std::string` 在 NDK r26d 的 libc++ 下编不过，改 `inline const std::string`。

### 5.3 构建参数

- 目标名是 `citra_core`，不是 `core`
- `-O1 -g0`，`ninja -j3`（8GB 内存峰值仍余约 1.7GB，不必降到 `-j2`）
- 关掉：Qt / SDL2 / OpenGL / Vulkan / LTO / tests / cubeb / openal / libusb / gdbstub / web_service / scripting

链接 `libdualpane.so` 时的静态库顺序（依赖从下往上）：

```
citra_core → video_core → audio_core → citra_common → dynarmic → teakra →
cryptopp → libressl(ssl, crypto) → boost_serialization → fmt → faad2 →
SoundTouch → enet → xxhash → zstd → lodepng
```

> 逐版本的调试过程（0.1.5 到 1.0 每轮改了什么、撞了什么）留在本地 `azahar-build-notes.md`，不进仓库。

---

## 6 其它常踩的坑

| 现象 | 原因 |
| --- | --- |
| gradle 报 `invalid directory` | `JAVA_HOME` 指错了一级（指到了 `bin` 或拼错路径） |
| 编过了但行为没变 | native 改动没覆盖 `jniLibs/.../libdualpane.so`（见 §3 第 3 步） |
| 装好一开模拟器就 `UnsatisfiedLinkError: libdualpane.so` | 新 clone 后没先编 native，`jniLibs` 是空的（见 §2.0） |
| release 正常、debug 正常，但某些回调不触发 | 混淆把 `@JavascriptInterface` 方法名改了，需要在 proguard 里 keep |
| 库只认出个别 ROM | 「所有文件访问」权限被拒，库回落到了应用专属目录，主页会有状态条提示 |
| 游戏画面局部拉丝 / 墙块缺失 | 见 `docs/现状说明.md` §8：`BetterPolygons` 默认关闭，别随手开回 |
