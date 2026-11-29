# DualPane（M0 链路原型）

把一块设备的屏幕送到另一块设备上全屏显示，目标最终形态是：**主机跑 NDS / 3DS 模拟，多台副屏各占一块屏**。

当前进度：**M0**——还没有接内核，先用测试图案验证「编码 → 局域网 → 浏览器全屏 → 触摸回传」这条链路。

## 目录

```
dualpane/
├── app/src/main/java/io/dualpane/app/
│   ├── MainActivity.java   主机界面：启动服务、显示接入地址与状态
│   ├── MjpegServer.java    HTTP + MJPEG 服务（M1 换成 WebRTC）
│   └── TestPattern.java    测试图源（M1 换成 melonDS 的 GetFramebuffers）
└── app/src/main/assets/web/index.html   副屏页面（等比适配 + 触摸回传）
```

## 怎么跑

1. 装 APK 到安卓手机，打开后屏幕会显示一个地址，例如 `http://192.168.1.23:8080`
2. 副屏设备（手机 / 平板 / 笔记本 / 电视浏览器）连同一个 WiFi，打开这个地址
3. 副屏上应出现蓝底测试画面，含帧序号与时间戳；点画面，主机界面会显示收到的归一化坐标

同网段、5GHz 优先。M0 走 MJPEG，延迟会比最终形态高，只用于验证链路。

## 自建

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## 许可

上游 melonDS 为 GPLv3、Azahar 为 GPLv3+，本项目整体按 **GPLv3** 发布，永久免费、非商用。详见策划案第 11 章。


## M0 第二半：真实内核出帧（当前状态）

APK 里现在带的是**真正的 melonDS 内核**（软渲染、JIT 关闭），不再是假测试图。

启用方式：把 NDS ROM 放到

```
/sdcard/Android/data/io.dualpane.app/files/rom.nds
```

然后启动 App。找到 ROM 时，主页状态栏会显示「内核：melonDS（软渲染）」；找不到就退回测试图案（「内核：测试图案」）。

当前只推**上屏**（256×192）到副屏，下屏像素已经在 JNI 里一起取出来了，等 M1 的屏幕源抽象再分两路上 WebRTC。

需要注意：
- 软渲染 + `-O1`，帧率不保证，M0 只验证「能跑、能出帧、能推流」，性能验收放 M1（ARM64 JIT 或 GL）。
- 没有接 BIOS/固件选择、存档回写、音频、麦克风、摄像头、联机；这些在 `platform_android.cpp` 里是空壳实现。
- ROM 与 BIOS 由使用者自备，APK 不内置任何游戏数据。


## 3DS 内核（Azahar）接入状态

屏幕源层已经改成通用分发（`/api/screens` 返回 sid/尺寸/是否触摸，MjpegServer 按 sid 存帧），
所以 3DS 只要把 `3ds.top`(400×240)、`3ds.bottom`(320×240) 注册进来，传输与副屏页不用改。

内核本体暂时没编出来，原因写在下面，属于构建环境限制，不是代码问题：

1. `refs/azahar` 的 36 个 submodule 全是空目录，必须 `git submodule update --init --depth 1`
   才能拿到 boost / dynarmic / cryptopp / fmt / enet / faad2 / httplib 等。
2. 本机只有 2 核 / 4GB 内存 / 9.7GB 空闲磁盘。Azahar 的 core + video_core 在 -O2 下
   单个 TU 峰值就能吃掉 3~4GB；boost 与 dynarmic 又是模板重灾区，按经验需要
   8 核 / 16GB 内存 / 30GB 磁盘才稳。
3. melonDS 那次 83 个 TU 就已经把 4GB 打满，靠 -O1 + 串行才过；Azahar 的文件数
   与依赖量级都更大，直接照搬会 OOM。

建议的接入顺序（换到大机器后执行）：

- 先只编 `core`（关掉 `ENABLE_QT`、`ENABLE_SDL2`、`ENABLE_OPENGL`，用软件渲染路径），产出 `libcore.a`；
- 写一份 `platform_azahar.cpp`，实现 Azahar 的 `Core::System`/`Frontend` 所需桩函数（比 melonDS 的平台层多出
  「用户目录、配置、日志、消息回调」几类）；
- JNI 里加 `nativeInit3ds(fd, size)`，跑 `Core::System::GetInstance().LoadRom()`，
  每帧从 `VideoCore::RendererBase` 取上下屏表面（3DS 的立体两帧天然分开，直接对应 D-11 的双眼来源）；
- 注册 `3ds.top` / `3ds.bottom` 两个屏幕源，触摸映射到下屏。
