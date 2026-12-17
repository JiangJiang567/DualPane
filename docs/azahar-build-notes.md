# Azahar(3DS) 本地编译补丁记录

本文件记录为了让 Azahar core 能在 **Windows + NDK r26d + CMake 3.31** 下编成
`arm64-v8a` 静态库，对上游源码所做的改动。改的是 `E:\Refs\azahar`（上游工作副本），
不是 DualPane 自己的代码；升级 Azahar 后需要重新确认这些补丁是否仍然必要。

## 1. CMakeLists.txt：允许 Android 上使用软渲染

上游原文（第 149 行）：

```cmake
CMAKE_DEPENDENT_OPTION(ENABLE_SOFTWARE_RENDERER "Enables the software renderer" ON "NOT ANDROID" OFF)
```

改为：

```cmake
option(ENABLE_SOFTWARE_RENDERER "Enables the software renderer" ON)
```

原因：DualPane 的副屏取帧走 CPU 读像素（和 melonDS 那条链路一致），
如果不启用软渲染，Android 上只能走 Vulkan/GLES，主机手机要额外扛 GPU 开销。
副作用：`src/video_core/software` 相关 TU 会参与编译，core 体积略增。

## 2. src/common/android_utils.h：`constexpr std::string` 改成 `inline const`

上游原文：

```cpp
static constexpr std::string GOOGLEPLAY = "googlePlay";
static constexpr std::string VANILLA = "vanilla";
```

改为：

```cpp
static inline const std::string GOOGLEPLAY{"googlePlay"};
static inline const std::string VANILLA{"vanilla"};
```

原因：NDK r26d 的 libc++ 不接受「指向堆分配子对象的指针」作为常量表达式，
报 `constexpr variable 'GOOGLEPLAY' must be initialized by a constant expression`。
上游在 MSVC/新版本 clang 下可以编过，NDK 工具链不行。

## 3. 构建参数（不是源码改动，但要一起记住）

- CMake **必须 ≥ 3.25**，SDK 自带的 3.22.1 会直接报错；这里用 `cmake;3.31.6`
- 目标名是 `citra_core`，不是文档里写的 `core`（`ninja: error: unknown target 'core'` 就是这个）
- `-O1 -g0` + `ninja -j3`：8GB 内存实测峰值仍余 1.7GB，不需要降到 `-j2`
- 关掉：Qt / SDL2 / OpenGL / Vulkan / LTO / tests / cubeb / openal / libusb / gdbstub / web_service / scripting

## 4. 已生成的产物（E:\Refs\azahar\build-android-core）

| 库 | 大小 |
|---|---|
| `src\core\libcitra_core.a` | 81.3 MB |
| `externals\cryptopp\libcryptopp.a` | 16.8 MB |
| `externals\teakra\src\libteakra.a` | 15.5 MB |
| `externals\dynarmic\src\dynarmic\libdynarmic.a` | 10.9 MB |
| `externals\libressl\crypto\libcrypto.a` | 5.0 MB |
| `src\video_core\libvideo_core.a` | 4.2 MB |
| `src\common\libcitra_common.a` | 3.6 MB |
| `src\audio_core\libaudio_core.a` | 2.2 MB |
| `externals\boost_serialization` / `faad2` / `fmt` / `enet` / `lodepng` / `SoundTouch` / `xxhash` / `zstd` / `ssl` | 合计 < 5 MB |

链接 `libdualpane.so` 时需要按依赖顺序带上这些静态库（core → video_core → audio_core →
common → dynarmic → teakra → cryptopp → libressl(ssl,crypto) → boost_serialization → fmt →
faad2 → SoundTouch → enet → xxhash → zstd → lodepng）。

## 5. 前端适配层（已完成，产出 libdualpane3ds.so）

Azahar 不像 melonDS 那样有独立的 `Platform` 层，它用 `Frontend::EmuWindow` 抽象 + `VideoCore::CreateRenderer`。
所以适配层直接做在 Azahar 源码树里，作为它的一个「前端」编译，避免手工复制 20 多个 include 路径和
一整串宏定义（那是必错的路）。

新增文件（`E:\Refs\azahar\src\dualpane_agent\`）：

| 文件 | 作用 |
|---|---|
| `emuwindow_dualpane.h/.cpp` | headless 的 `EmuWindow`：PollEvents/SwapBuffers/MakeCurrent 全空实现，`window_info.type = Headless`，不建 GL/Vulkan 上下文 |
| `jni_3ds.cpp` | JNI 桥：`nativeInit(path)`、`nativeRunFrame()`、`nativeFrameCopy(sid,byte[],int[])`、`nativeTouch(x,y,pressed)`、`nativeStop()` |
| `CMakeLists.txt` | 目标 `dualpane3ds`，链接 `citra_core` / `video_core` / `audio_core` / `citra_common` / `network` / `input_common` 及全部外部静态库 |

还需在 `src/CMakeLists.txt` 末尾加：

```cmake
if (ANDROID)
    add_subdirectory(dualpane_agent)
endif()
```

取帧原理：`static_cast<SwRenderer::RendererSoftware&>(system.GPU().Renderer()).Screen(ScreenId)`
直接给 `ScreenInfo{width,height,pixels}`（RGBA8），上屏是 `ScreenId::TopLeft`（400×240），
下屏是 `ScreenId::Bottom`（320×240），不需要任何 GL 读回。

产物：`build-android-core\src\dualpane_agent\libdualpane3ds.so`，50.9MB → strip 后 33.6MB，
已拷到 `E:\DualPane\app\src\main\jniLibs\arm64-v8a\`；导出的 6 个 JNI 符号已用 llvm-nm 核对过。

## 6. 尚未完成（Java 层接进来）

1. Java 类 `Emulator3DS`（`System.loadLibrary("dualpane3ds")`，声明那 6 个 native 方法）。
2. 屏幕源抽象：现在 `MjpegServer` / `WebRtcBridge` / `MainActivity` 都把 `EmulatorCore` 和
   `"nds.top"` / `"nds.bottom"` 写死。3DS 要接进来，得抽一个 `CoreSource` 接口
   （`isReady / stepFrame / sids / widthOf / heightOf / touchable / frame / touch / releaseTouch / setKeyMask`），
   让 melonDS 与 Azahar 两个实现都满足它，再把上面三个类里的写死引用换成接口。
3. 按键：3DS 键表（A/B/X/Y、ZL/ZR、Circle Pad）与 NDS 不同，`nativeKeyMask` 目前是空实现，
   要接 `HID` 的 pad 状态。
4. ROM/存档：3DS 用路径载入（`nativeInit(path)`），SAF 的 content Uri 需要先落到 cache 目录再传路径。

## 7. 已知限制

- 3DS 游戏（尤其 .cia / 加密 ROM）需要系统密钥；homebrew 与未加密 .3ds 可直接跑，加密镜像会
  返回 `ErrorLoader_ErrorEncrypted`。
- 软件渲染在主机手机上大约是实机 30–60% 速度，M2 只求「能出帧、能分屏」，性能留给 M6。


## 8. Java 层接入（v0.1.5，A 方案第一步 + 3DS 落地）

抽象出 `CoreSource`（`app/src/main/java/io/dualpane/app/CoreSource.java`）：

```java
boolean isReady(); int stepFrame(); String[] sids();
int widthOf(String sid); int heightOf(String sid); boolean touchable(String sid);
Bitmap frame(String sid); Bitmap top(); Bitmap bottom();
void touch(String sid, float nx, float ny); void releaseTouch();
void setKeyMask(int mask); int readAudio(short[] out, int maxFrames); void release();
default String primarySid(); default String touchSid();
```

`EmulatorCore`（melonDS）与 `Emulator3DS`（Azahar）都实现它，`MjpegServer` / `WebRtcBridge` /
`EmulatorCoreHolder` / `AudioOut` / `MainActivity` 里的类型与写死的 `nds.top` / `nds.bottom`
全部换成接口调用（`primarySid()` / `touchSid()` / `touchable(sid)`）。NDS 侧行为不变。

### 取帧格式的坑（重要）

上游 `SwRenderer::ScreenInfo::pixels` 不是行主序 RGBA：`renderer_software.cpp` 里写的是
`output_offset = (x * height + y) * 4`（**列主序**），并且源像素取的是 `stride - x`（**横向镜像**，
这套布局本来是给 GLES 上传纹理用的）。直接 memcpy 出去画面会转 90° 且左右反。
现在在 `jni_3ds.cpp::nativeFrameCopy` 里做重排：

```cpp
row[x*4 + c] = src[((w - 1 - x) * h + y) * 4 + c];
```

转成行主序后写入 Java 的直接缓冲区（`ByteBuffer.allocateDirect`），
Java 侧 `Bitmap.copyPixelsFromBuffer()` 一次拷贝即可，不做逐像素 int 拼装。

副作用：上游 `stride - x` 的写法本身带 1 px 偏移（x=0 会取到下一行开头），
重排后画面会整体错 1 列。首版先接受，等 D-09 描述符稳定后再改上游或改成自己读 Pica framebuffer。

### 尺寸不写死

新增 `nativeScreenDims(sid, int[])`，`Emulator3DS.stepFrame()` 每帧按内核给的 `w/h` 校正
位图与缓冲区（个别游戏会切 800×240 宽屏），避免固定 400×240 时崩在 `copyPixelsFromBuffer`。

### ROM 载入

Azahar 的 `Sys().Load()` 只认真实路径，SAF 的 `content://` fd 走不通：
`MainActivity.prepare3ds()` 在后台线程把 Uri 整个拷到 `getExternalFilesDir/roms/<name>`，
同名同大小直接复用，再 `new Emulator3DS().loadRom(path)`。
内核按后缀自动选：`.nds/.dsi` → melonDS；`.3ds/.cci/.cxi/.app/.cia/.3dsx` → Azahar。
后缀判断放在 `RomStore.is3dsName()`，避免「列目录」时把 35MB 的原生库提前加载进来。

### 仍然缺的

1. 3DS 按键：`nativeKeyMask` 还是空实现，要接 `HID` pad 状态（A/B/X/Y、ZL/ZR、Circle Pad）。
2. 3DS 音频：`readAudio()` 返回 0，主机侧暂静音。
3. 3DS 存档：`nativeInit(path, saveDir)` 的 saveDir 目前没用上，Azahar 的 sdmc/NAND 落在默认位置，
   存档回写没打通。
4. 触摸与 `RunLoop` 用 `synchronized` 串行化，触控有最多一帧的延迟。

## 9. 第二轮：按键 / 触摸 / 音频 / 存档（v0.1.6）

### 9.1 上游补丁增到 5 处

| # | 文件 | 改动 | 原因 |
|---|---|---|---|
| 4 | `src/video_core/renderer_software/renderer_software.cpp` L54 | `pixel_stride - x` → `pixel_stride - 1 - x` | 原写法 x=0 会读到下一行行首，画面整体错 1 列；改后与 JNI 的重排对齐，画面不再偏 |
| 5 | `src/audio_core/dsp_interface.h/.cpp` | 新增 `SetSinkDirect(std::unique_ptr<Sink>)` | 无窗口前端要自己接管音频输出；`SetSink` 只能从固定的 SinkType 里挑，没有注册入口 |

### 9.2 按键

- 3DS 的 `PadState` 位序（A/B/Select/Start/Right/Left/Up/Down/R/L/X/Y）与 NDS 完全一致，
  所以副屏网页发的 12 位掩码可以直接用，不需要换位。
- 注入走 `Service::HID::Module::SetInputOverride()`（与 RPC 服务器同一入口），
  `buttons` 覆盖 + `circle_pad_set` 留空。
- ZL/ZR 不在 `PadState` 里（在 extra HID / ir:rst），本轮没做。

### 9.3 无窗口前端必须自己初始化的两件事（否则必崩）

1. `InputCommon::Init()`：`keyboard` / `analog_from_button` / `motion_emu` 这些工厂只有 Qt 前端注册，
   无窗口前端不注册的话 `Input::CreateDevice` 返回 nullptr，HID 第一次更新就段错误。
2. `Settings::values.current_input_profile`：默认全空字符串，同样会得到空指针。
   给一套惰性设备（`engine:keyboard` 永不按下、`engine:analog_from_button` 恒 0、
   `engine:motion_emu`、`engine:emu_window` 触摸），真正输入全走 InputOverride。

### 9.4 触摸

不走 `EmuWindow::TouchPressed()`（那条路径在 `framebuffer_layout` 里还会做一次轴交换/翻转，
和我们的布局容易打架），直接用 HID 覆盖的 `touch_pressed/touch_x/touch_y`，
坐标就是下屏 320×240 像素，最可控。

### 9.5 音频

- 新增 `src/dualpane_agent/dualpane_sink.h`：`DualPaneSink : AudioCore::Sink`，
  `ImmediateSubmission()=true`，DSP 每帧通过 `PushSamples()` 推进环形缓冲（上限约 0.5 秒，超了丢最旧一半）。
- `nativeInit` 成功后 `Sys().DSP().SetSinkDirect(...)` 接管输出；`nativeReadAudio(short[], int)` 取走。
- 采样率 32728Hz（`AudioCore::native_sample_rate`）；`CoreSource.audioSampleRate()` 让 `AudioOut`
  按内核自己的采样率建 `AudioTrack`，`AudioTrack` 建不起来时静音但不崩。

### 9.6 存档

`nativeInit(path, saveDir)` 里 `FileUtil::SetUserPath(saveDir)`，并建好 `sdmc/`、`nand/`、`sysdata/`。
所以 3DS 存档落在 `Android/data/io.dualpane.app/files/saves/sdmc/...`，重装应用前不会丢。
必须在 `Load()` 之前设，因为归档在初始化时就绑定路径了。

### 9.7 仍未做

1. 立体 3D、多副屏布局画布（M3）、WebRTC 在 3DS 屏上的验证都还没开始。
2. 只会用 DspHle；LLE 那条路没测。
3. extra HID 的 ZL/ZR 只在 HID 覆盖这一层验证了「能读设备状态」，真实游戏里是否生效要实机确认。

## 10. 摇杆与 ZL/ZR（v0.1.7）

### 10.1 Circle Pad

- JNI：`nativeCirclePad(float x, float y)`，归一化 -1..1 存进 `g_circle_x/g_circle_y`，
  `ApplyInputOverride()` 里 `ov.circle_pad_set = true`、
  `ov.circle_pad_x/y = s16(v * 0x9A)`（`MAX_CIRCLEPAD_POS = 0x9A`）。
- Java：`Emulator3DS.setCirclePad()` 加 `CoreSource` 默认方法 `setCirclePad(x,y) {}`，
  NDS 内核不覆盖就自动忽略（melonDS 本来也没有摇杆）。
- 服务端：`POST /api/stick`（form: `cx,cy,cid`，-1..1）；
  WebRTC 走 DataChannel `{t:'stick',x,y}`，`WebRtcBridge.onInputMessage` 里单独分支。
- 网页：`index.html` / `rtc.html` 都加了一个圆形摇杆底座，死区 0.12，
  死区外做二次归一化（不会一出死区就满偏），上报频率约 25Hz，
  抬手立即发 `0,0` 并把摇杆头复位。屏幕 y 轴向下为正，3DS 摇杆向上为正，所以在网页里取反。

### 10.2 ZL/ZR

ZL/ZR 不在 `PadState`（0-11 位）里，3DS 是从 `ir:rst`（extra HID）那条服务读输入设备的，
所以走「注册自己的 ButtonDevice 工厂」这条路：

- `jni_3ds.cpp` 里新增 `DualPaneButton`（读 `std::atomic<bool>`）与
  `DualPaneButtonFactory`，`Input::RegisterFactory<Input::ButtonDevice>("dp_extra", ...)`，
  在 `InputCommon::Init()` 之后、`HID::GetModule` 之前注册。
- `current_input_profile.buttons[NativeButton::ZL] = "engine:dp_extra,btn:zl"`，ZR 同理。
- 位掩码约定：`0-11` 沿用 PadState 位序，`14 = ZL`、`15 = ZR`（和 ArticBase 的约定一致）。
  `nativeKeyMask` 只把低 12 位送 PadState，14/15 位单独存进两个 atomic。
- melonDS 侧 `NDS::SetKeyMask` 只取 `mask & 0x3FF` 和 `(mask>>10)&0x3`，高位被忽略，
  所以网页统一发 16 位掩码对 NDS 没有副作用。

### 10.3 网页不再写死 sid

`index.html` / `rtc.html` 启动时先 `GET /api/screens`，用描述符里的 `sid / name / touch`
决定上屏、下屏和可触摸的那块（NDS 是 `nds.top/nds.bottom`，3DS 是 `3ds.top/3ds.bottom`），
`data-only="3ds"` 的摇杆底座和 ZL/ZR 按钮只在 3DS 内核下显示。
`ws.html`（低延迟档）仍是 12 位掩码、没有摇杆，属于已知差异。

## 11. 手感、状态与存档（v0.1.8）

### 11.1 摇杆手感集中到主机端

网页只发原始归一化坐标，死区和平滑由主机算，原因是 MJPEG 与 WebRTC 两条链路要共用同一套手感，
而且参数要能存下来（换副屏不用重调）。

- 新增 `StickTuning.java`：死区 `dz`（0–0.4，默认 0.10）、平滑 `sm`（0–0.95，默认 0.35）。
  `apply(x,y)` 先按合成位移判死区（斜向不会被单轴死区切歪），死区外重新归一到 0–1，
  再做一阶低通 `last += (target-last)*(1-sm)`；`reset()` 在松手/换 ROM 时清残留。
- `POST /api/settings`（form: `dz,sm`）改参数并落盘（`dp_stick` SharedPreferences）；
  `GET /api/settings` 读回给网页面板。
- `MjpegServer.handleStick` 与 `WebRtcBridge` 的 `{t:'stick'}` 分支都过 `StickTuning.apply`。

### 11.2 推流参数可调

- `MjpegServer` 里 `fps`（5–60，默认 30）、`jpegQuality`（30–95，默认 70）改成 volatile 字段，
  生产者线程每帧现读，改完立即生效（不重启服务）。
- `POST /api/perf`（form: `fps,q`），`GET /api/perf` 读回；参数存在 `dp_perf` 里。
- 网页「参数」面板里两个滑杆，改完 250ms 防抖下发。

### 11.3 状态面板

`GET /api/state` 扩展成 `frames / clients / lastTouchMs / keyClients / fps / q /
kernel / rom / audio / dz / sm`。网页点「参数」时每秒拉一次，显示内核、ROM、帧数、
副屏数、推流参数和音频采样率。内核名由 `MainActivity.attach()` 通过
`server.setKernelInfo(kernelLabel, romLabel)` 塞进去，不靠反射类名。

### 11.4 存档导出 / 导入

- `GET /api/save/export`：把 `files/saves/` 整棵递归打成 zip，带
  `Content-Disposition: attachment` 直接下载（3DS 是 sdmc/nand/sysdata，NDS 是 melonDS 那套，
  结构不同但都是文件树，所以统一按目录打）。
- `POST /api/save/import`：body 是 zip 原始字节，`ZipInputStream` 解到 `saves/`；
  条目名以 `/` 开头、含 `..` 或 `\` 的一律跳过（防路径穿越）。
- 导入后不会自动重载 ROM——存档是在 `Load()` 时绑定的，面板里提示用户手动「重载 ROM」。

## 12. 主机 / 副机同一包（v0.1.9）

同一份 APK 两种角色，不额外维护副机客户端：

- `ClientActivity`：一个全屏 `WebView` 直接打开主机页面（`http://<host>:8080/?sid=bottom&mode=bottom`），
  沉浸式隐藏状态栏/导航栏、`FLAG_KEEP_SCREEN_ON`、`setMediaPlaybackRequiresUserGesture(false)`
  （WebRTC 的 video 元素才能自动播）。副机上的触摸、按键、摇杆、WebRTC 降级全部复用网页那一套。
- `MainActivity` 新增「副机模式」按钮：弹窗填主机地址（`192.168.1.8` 或带端口都认，
  `ClientActivity.buildUrl` 会补齐 `http://` 和 `:8080`），地址存 `dp_client`，下次回填。
  进副机前先 `audio.stop()` + `releaseEmulator()`，把本机内核与音频的内存让出来。
- `AndroidManifest` 开 `android:usesCleartextTraffic="true"`（局域网 http 必需），
  注册 `ClientActivity`（横屏、`configChanges` 全接管，避免转屏重建 WebView）。

已知取舍：副机模式本质是「套壳浏览器」，所以副机的 UI 就是网页 UI（含右上角按钮条）；
真正原生的副机客户端（PSV/Switch/Windows/Linux）仍在 P3。

## 13. 密钥导入与「不内置密钥」（P2-1 第一刀）

### 13.1 上游补丁增到 6 处

| # | 文件 | 改动 | 原因 |
|---|---|---|---|
| 6 | `src/core/hw/aes/key.cpp` | 删掉 `default_keys.h` 的 include，`GetBuiltInKeys()` 恒返回空串 | DualPane 绝不内置密钥，只认用户自己导入的 `sysdata/aes_keys.txt`；同时 `.so` 里不再带那份 61KB 的 blob（strip 后体积少约 10KB，`llvm-nm` 查不到 `default_keys` 符号） |

注意：**没有**去动 `ENABLE_BUILTIN_KEYBLOB` 这个 CMake 开关。它在 `src/CMakeLists.txt` 里是
全局 `add_compile_definitions`，改它会触发整个 `src/` 全量重编（-j3 下几十分钟），
而源码里已经恒返回空串，改不改开关对产物没有影响。

### 13.2 载入前强制重读密钥

`jni_3ds.cpp::nativeInit` 在 `Sys().Load()` 之前加了一句 `HW::AES::InitKeys(true)`。
`InitKeys` 里有个 `static bool initialized`，不传 force 的话一个进程只读一次
`aes_keys.txt`；force 之后「主界面导入密钥 → 点重载 ROM」就能生效，不用杀进程。

### 13.3 Java 侧导入（`KeyStore.java`，纯 Java，不碰内核）

- 落盘到 `<files/saves>/sysdata/{aes_keys.txt, seeddb.bin}`，和内核的 `SysDataDir`
  （`<UserDir>/sysdata`，`UserDir` 由 `ApplySaveDir` 设成 `files/saves`）对齐。
- `aes_keys.txt` 按上游 `LoadPresetKeys` 的规则校验；**没有 `:AES` 段头的会自动补一段**——
  上游只认 `:AES` 段里的 `名字=值`，很多现成文件没有段头，会「导入成功但内核一条也没读到」。
- 值必须是 32 位 hex（`nfcSecret*` 允许更长的偶数位）；坏行丢掉并计数，不整份报废。
- `seeddb.bin` 校验：4 字节条数 + 12 字节填充 + `count * 0x20`，文件长度必须严格相等。
- 写 `.tmp` 再 rename（Android 上是 POSIX rename，能原子覆盖），失败不动原文件。
- 状态只回「槽位有无」：Secure1/2/3/4 的 KeyX、`generatorConstant`、`common0-5`、种子条数，
  **不读也不打印任何密钥内容**。

### 13.4 界面与服务端

- 主界面加「导入密钥」「导入种子库」两个按钮（SAF 选文件），导入后状态区显示槽位摘要和
  「还缺什么」；`/api/state` 增加 `keys` 字段（网页参数面板可以直接看）。
- 顺手修了 `MainActivity.onCreate` 里 `server` 先用后 `new` 的空指针——原代码
  在第 113 行调 `server.setPerf()`、第 132 行才 `new MjpegServer`，一启动就 NPE。

### 13.5 仍未验证

K1–K9 的代码已经全部写完并编译通过，但没有任何一份真密钥、也没有加密样本，
所以「能解出来」这件事**尚未实机验证**，等 B1/B2/B3（见 `docs/待办清单.md`）：

- 关掉内置密钥后，原来那个已解密的 ROM 是否仍正常出帧（回归）。
- 「导入密钥」按钮的真实流程与报错文案是否可达。
- 加密 `.3ds`（单 NCCH、无 seed）→ 验证补丁 7。
- 加密 `.cia`（Common ticket）→ 验证补丁 8/9。

## 14. 加密镜像与 .cia 直接载入（P2-1 第二刀：补丁 7–9）

### 14.1 补丁总表（接第 13 节，编号继续往后）

| # | 文件 | 改动 | 原因 |
|---|---|---|---|
| 7 | 新增 `src/core/file_sys/ncch_crypto_reader.{h,cpp}`；`ncch_container.{h,cpp}`、`src/core/CMakeLists.txt` | 新增 `NCCHCryptoReader`（就地解密的只读 `IOFileBase`）；`LoadHeader` 里两处「加密即拒绝」改成「套解密读取器」，失败仍返回 `ErrorEncrypted` 但带上中文原因；容器加 `is_decrypted` 标志 | 上游前台载入一律拒绝加密 NCCH；AM 安装路径那两道闸（`decryption_authorized`、解密后再用 console-unique 密钥二次加密落盘）保持不动 |
| 8 | `ncch_container.{h,cpp}`、`ncch_crypto_reader.{h,cpp}` | 新增 `OpenCIAContent()`：认出 `.cia`（首字段 0x2020）、用 `CIAContainer` 取 ticket/TMD、切出可执行 content（`SubIOFile`，不拷贝）、content 层用 `CIAContentReader` 解（AES-CBC，key=ticket 的 title key，IV=TMD 的 content index）；新增 `cia_open_failed` 标志 | `.cia` 有两层加密：外层 content 是 CBC，内层还是 NCCH 那套 CTR；且上游 `CIAContainer::GetContentFile` 遇到加密内容直接返回空文件 |
| 9 | `src/core/loader/loader.cpp` | `GetFileLoader` 把 `FileType::CIA` 并入 `AppLoader_NCCH` 分支 | 上游 `.cia` 只走 AM 安装，没有前台载入路由 |

`jni_3ds.cpp` 配套：`PrecheckImage` 不再把 `.cia` 判死（交给容器层给具体原因）；
`ResultText` 的 `ErrorEncrypted` / `ErrorInvalidFormat` 两个分支优先回 `NCCHCryptoLastError()` 的中文原因。

### 14.2 NCCHCryptoReader 的关键实现

- **零明文副本**：不落盘、不整体解密，读的时候就解。`MyType()` 返回 `IOType::Type::CryptoFile`，
  正好让 `DumpRomFS` 继续拒绝导出（和上游态度一致，不给「可分享的成品」）。
- **区域表**（照抄 `am.cpp` 的 `NCCHCryptoFile`）：ExHeader 用主密钥；ExeFS 头用主密钥；
  各 ExeFS 段里名字以 `icon`/`banner` 开头的用主密钥，其余（含 `.code`）用副密钥；RomFS 用副密钥。
  logo 区不解密（上游也没建）。
- **必须先解 ExeFS 头**：段表本身是加密的，所以构造时先解 0x200 拿到 8 个 section，
  再把段区域补进表；补完之后**作废一次缓存**（那 64KB 之前是按「明文」处理的）。
- **CTR**：version 0/2 是 `partition_id` 倒序 + `ctr[8]=1/2/3`；version 1 是 `partition_id` +
  `ctr[12..16)=大端段偏移`；其它版本直接报错并提示。
- **密钥**：`SetKeyY(slot, keyY)` 之后必须 `IsNormalKeyAvailable(slot)` 才算拿得到；
  副密钥槽按 `secondary_key_slot`（0/1/10/11 → Secure1/2/3/4）。`fixed_key` 全零。
- **性能**：RomFS 是随机读，逐 16 字节建一次 `CTR_Mode` 会被 AES KeyExpansion 拖死，
  所以按 64KB 窗口解密缓存（`Refill(base)` → 按区域切段 → `CTR.Seek(pos - stream_base)`）。
- **只读**：`WriteImpl` 恒返回 0；`Seek/Tell` 只维护自己的 `m_pos`，不碰底层文件位置，
  读一律走 `ReadAtArray`（pread 语义），避免和 ExeFS/SubIOFile 抢同一个文件句柄。
- **`OpenCopy()`**：底层 `Child()->OpenCopy()` + 保存的 `NCCH_Header` 重建区域表——
  `ncch_container.cpp::Load` 里 `exefs_file` / RomFS 都是对 `file->OpenCopy()` 再套 `SubIOFile`，
  副本拿不到区域表就整条链路失效。
- proto 版本判断沿用上游：`ncch_header.content_size == file->GetSize()` 时块大小是 1。

### 14.3 CIAContentReader 的关键实现

- content 层是 **AES-CBC**，不是 CTR。但 CBC 解密按块可并行：`P_i = D(C_i) ^ C_{i-1}`，
  所以随机读不用从头顺序解；窗口的第一块用前一块密文（`base-16`）当链，`base==0` 用 IV。
- IV 就是 `TitleMetadata::GetContentCTRByIndex(index)` 返回的 16 字节（前 2 字节是 content index）。
- title key 由 `Ticket::GetTitleKey()` 给（内部已经 `SelectCommonKeyIndex`），
  所以缺 `common0`（slot 0x3D KeyX）时会直接失败，文案指向 aes_keys.txt。
- **只支持 Common ticket**（`GetConsoleID() == 0`）：个人 ticket 要 OTP/CCTCert，直接给中文提示。
- content 选择：优先 index 0（主程序），没有再退化成「最大的那块」。手册/DLC 之类不会被选中。
- `.cia` 的 content 是 `SubIOFile(file->OpenCopy(), offset, size)`，再套 `CIAContentReader`，
  再交给 `LoadHeader` 的补丁 7 套 `NCCHCryptoReader`——两层都在内存里按需解，仍然零明文落盘。

### 14.4 中文报错文案（用户直接看到的）

- 缺 Secure1 → 「加密镜像缺 Secure1 KeyX（在 aes_keys.txt 里补上对应 slot0x..KeyX 和 generatorConstant）」
- 缺 Secure2/3/4 → 对应换成 Secure2/3/4
- 缺 seed → 「缺这个标题的 seed（seeddb.bin 里没有 <TITLE_ID>），导入 seeddb.bin 后再试」
- 版本不支持 → 「NCCH 版本 N 的加密方式还没支持（只做了 0/1/2）」
- `.cia` 个人 ticket → 「这是个人 ticket（绑了某台主机），要 otp.bin / CCTCert 才能解，暂不支持」
- `.cia` 缺 common key → 「解 .cia 内容缺 TicketCommonKey：在 aes_keys.txt 里补 slot0x3DKeyX 和 generatorConstant」
- `.cia` 没有可跑 content → 「这个 .cia 里没有可运行的 content（只有手册/更新包之类）」

### 14.5 已知限制与没做的事

- `.zcia`（压缩 CIA）不在范围；`.cia` 里多个 content 只取一块（选中的那一块）。
- 解密后**不产出**明文 `.cxi/.3ds`，也不碰 `decryption_authorized` 和 AM 安装流程。
- 内置密钥仍然是空（补丁 6），没有 aes_keys.txt 时任何加密镜像都应给出「缺哪把钥匙」而不是泛泛失败。
- 64KB 窗口缓存在 RomFS 大文件顺序读时会有重复解密开销，实测后再决定是否调大（先按 64KB 走）。
- 补丁 7/8/9 目前**只有编译验证**，没有真样本验证（B2/B3）。




## 15. v0.1.10：ws.html 补齐 + 版本 bump

### 15.1 ws.html（低延迟档）不再是残废

原来是写死 `nds.top / nds.bottom`、12 位掩码、没有摇杆和 ZL/ZR。现在：

- 启动先 `GET /api/screens`，按描述符动态生成顶栏按钮（几块屏就几个），
  `sid` 没给就取第一块；触摸只发给描述符里 `touch: true` 的那块。
- 按键掩码升到 16 位（`14 = ZL`、`15 = ZR`），`/api/key` 本来就按整数收，
  并集逻辑不用改；melonDS 只取低 12 位，所以高位对 NDS 无副作用。
- 3DS 内核下显示摇杆底座（`data-only="3ds"`），发 `/api/stick`，死区/平滑仍然在主机端算
  （`StickTuning`），和 `index.html` 共用一套参数。
- 一个坑：`#stick` 的 CSS 默认是 `display:none`，所以显示时必须显式置 `block`，
  直接置 `''` 会回落到 CSS 的 `none`（`index.html` 那张卡片没默认 display，所以那边置 `''` 是对的）。

仍未接：调参面板（低延迟档不做，参数用主机端已存的值）。

### 15.2 APK 体积「突然变小」是正常的

v0.1.9 的 debug APK 是 83,331,020 字节，v0.1.10 只有 48,012,080 字节。差别不是功能丢了：
上一版包里带了两份 `lib/arm64-v8a/libdualpane3ds.so`（33.7MB 一份，未压缩存），
这次 `mergeDebugNativeLibs` 之后只剩一份。核对过条目：3 个 `.so` + 3 个 dex + 3 个网页资源都在。

### 15.3 版本

`versionCode 10` / `versionName 0.1.10`（`app/build.gradle`），交接说明与待办清单已同步。

## 16. NDS 内核稳定性补丁（0.1.15 → 0.1.17）

这一轮全部是被真机闪退逼出来的，问题都在「生命周期/并发」上，不在模拟器逻辑。
排查手段是 0.1.14 加的三个诊断文件，靠它们在无 adb 的情况下拿到了现场。

### 16.1 诊断设施（0.1.14 起）

| 文件 | 写入方 | 内容 |
|---|---|---|
| `boot-trace.txt` | Java `BootTrace` | 启动/载入每个阶段，带毫秒时间戳；兼作安全启动标记（`load-inflight.txt` 存在说明上次载入没走完，下次跳过自动载入） |
| `native-stage.txt` | JNI `nstage()` | 内核初始化细分步骤：读 ROM → parse-rom → NDS 对象 → 软渲染器 → 挂卡带 → Reset → 注存档 → DirectBoot |
| `native-crash.txt` | JNI 信号处理器 | `signal` / `si_addr` / `tid` / 真实 `pc` / `lr`，再沿帧指针链用 `dladdr` 打出模块+偏移 |

三个文件都在 `<外部私有目录>/`（即 `Android/data/io.dualpane.app/files/`）。Android 11 起该目录对文件管理器和 MTP 均不可见，所以主界面提供「导出崩溃记录」，用 SAF 存到「下载」。

要点：`_Unwind_Backtrace` 在信号处理器里跑的是处理器自己的栈，卷不到故障帧（第一帧会是处理器本身）。必须从 `ucontext_t.uc_mcontext` 取 `pc/lr/fp`，再手工沿帧链走（`*(fp)` = 上一帧 fp，`*(fp+8)` = 返回地址）。

符号化命令（保留 `.native-build/libdualpane-unstripped.so`）：

```powershell
llvm-symbolizer --obj=.native-build\libdualpane-unstripped.so -f 0x34c88c
llvm-objdump -d --start-address=0x3265c0 --stop-address=0x326620 .native-build\libdualpane-unstripped.so
```

### 16.2 补丁 #1/#2：GPU 未初始化标志位导致空指针（0.1.15）

真机现场：`SIGSEGV addr=0x0`，栈 `GPU::SetRenderer` ← `GPU::GPU` ← `NDS::NDS` ← `bootFromData`。

反汇编确认崩溃指令是 `ldr x10,[x0]`，`x0` 取自 `Rend`（此时为 null）。上游 `GPU.h` 里 `u16 VRAMCaptureBlockFlags[16]` 没有默认初始化，GPU 由 `new` 分配可能带脏数据；只要某位恰好等于 `CBFlag_IsCapture`，`SetRenderer` 开头调用的 `SyncAllVRAMCaptures()` 就会解引用空 `Rend`。同一台机器同一 ROM 时而成功时而崩，正是脏内存的典型表现。

改法（`melonds_src/GPU.cpp`）：

```cpp
GPU::GPU(...) { ... memset(VRAMCaptureBlockFlags, 0, sizeof(VRAMCaptureBlockFlags)); SetRenderer(...); }
void GPU::SyncAllVRAMCaptures() { if (!Rend) return; ... }
```

### 16.3 补丁 #3：释放与取帧竞态（0.1.16）

真机现场：`SIGABRT`，栈落到 `NDS::RunFrame`，而且前一次载入是成功的——正是重载时主线程 `nativeStop()` 释放 `gNds`，编码线程还在 `nativeRunFrame` 里跑那一帧，use-after-free 把堆写坏后 abort。

改法（`jni_bridge.cpp`）：

- 新增 `static std::mutex gNdsLock`，`nativeRunFrame / nativeInit(Fd) / nativeStop / nativeTouch / nativeReleaseTouch / nativeKeyMask / nativeReadAudio` 全部持锁；`nativeStop` 因此会等当前帧跑完才释放。
- `bootFromData` 开头先 `gNds.reset()`，避免新旧两份内核对象（各含 128MB ROM）同时存在。
- `nativeRunFrame` 里原来在栈上开两个 `256*192` 的 `jint` 数组（各 196KB），JNI 线程栈约 1MB，叠加 RunFrame 自身栈容易踩 guard page；改成 `thread_local std::vector<jint>` 堆缓冲。
- Java 侧 `EmulatorCore.release()` 加 `synchronized`，与 `stepFrame()` 互斥。

### 16.4 补丁 #4：编码线程空指针（0.1.17）

真机现场是 Java 栈：

```
java.lang.NullPointerException
at MjpegServer.encodeFrames(MjpegServer.java:150)   // core.sids()
thread: frame-producer
```

重载时主线程 `attachEmulator(null)` 置空 `core`，编码线程判空后、调用前又变 null；而 daemon 线程的未捕获异常走系统默认处理器，直接把整个进程结束（SDK 36 上尤其干脆）。

改法（`MjpegServer.java`）：

- `core` 改 `volatile`；`encodeFrames` 先取局部快照 `CoreSource c = core`，后续只用 `c`。
- `produceFrames` 循环内 `try { encodeFrames() } catch (Throwable e) { CrashLog.note("frame-producer", e); }`，单帧异常不再杀进程。

### 16.5 已知仍未解决

- 连续重载的验收（五到八次不崩）等真机确认。
- `native-stage.txt` 里偶见阶段断在「读取 ROM 开始」，但同一次进程又在跑帧——文件是多进程/多轮次追加的，读的时候要按 `LOAD-START` 时间对齐看。
- 未做：内核 JIT（当前 `ENABLE_JIT OFF`），帧率仍靠解释器+软渲染。

### 16.6 版本

`versionCode 17` / `versionName 0.1.17`；APK 统一导出到 `dist\DualPane-<版本>.apk`，避免同名文件被客户端缓存成旧包。

## 17. 0.1.18：主机端游戏画面 + .cia 闪退

### 17.1 「NDS 载入没反应」其实是没有画面

真机日志里连续 10 次载入全部 `native-init 返回 true` → `attach 完成` → `LOAD-END ok`，
内核一直是好的。问题在 UI：`attach()` 只做了三件事（挂音频、写 Holder、挂推流），
整个 App 没有一个 View 消费内核的帧，主机手机上自然是「点完什么也没发生」。

新增 `EmulatorActivity`：
- 横屏双屏并排（上屏/下屏各占一半宽），`ImageView.FIT_CENTER` 显示；
- 帧不在这里推进——`MjpegServer.frame-productor` 已经是唯一的时钟（1/fps 秒一次
  `stepFrame`），这里只 `invalidate()` 重绘内核原地更新的那两张 Bitmap，
  避免两处 stepFrame 抢锁、游戏速度翻倍；
- 下屏触摸：把手指位置换算到 FIT_CENTER 的实际画面矩形，再归一化成 0~1 交给内核；
- 软按键一排：↑←↓→ A B X Y L R Start Select，按下置位、抬起清位（NDS/3DS 的 0-11 位序一致）；
- `onPause` 释放所有按键与触摸，防止退出时还按着键让游戏一直跳；
- 主界面加「打开游戏画面」按钮；进程内第一次载入成功自动进入，之后只提示不叠 Activity。

### 17.2 .cia 载入闪退 = 3DS 侧 JNI 方法表全空

符号化结果：

```
Emulator3DS_nativeInit
  → Common::Log::Initialize
    → FileUtil::CreateFullPath → FileUtil::Exists
      → AndroidUtils::CanUseRawFS → AndroidUtils::GetBuildFlavor
        → throw std::runtime_error("Unable get build flavor ... is missing")
          → std::terminate → SIGABRT
```

我们的 Headless 前端从来没调过 `AndroidUtils::InitJNI`，所以 `g_jvm` 与所有
`JMethodID` 都是 null。上游的 `GetBuildFlavor()` / `GetUserDirectory()` 在拿不到
方法 ID 时选择抛异常，而 C++ 异常穿过 JNI 边界没人接就是 terminate。

补丁 10（`src/common/android_utils.cpp`）：
- `GetEnvForThread()`：`g_jvm` 为空直接返回 nullptr；
- `GetBuildFlavor()`：方法 ID 为空返回 `"generic"`（非 GOOGLEPLAY → 允许 POSIX 真实路径）；
- `GetUserDirectory()`：方法 ID 为空返回 `nullopt`（上层已有 nullptr 判空）；
- `IsPortraitMode()` / `IsUsingAngleForOpenGL()`：同样先判空，返回 false。

`jni_3ds.cpp` 同时做了两件事：
- `ApplySaveDir()` 提前到 `EnsureLogAndSettings()` 之前。原来先建 Log 再设路径，
  Log 那一步算出来的是空的用户目录；
- 整个 `nativeInit` 包 `try/catch(std::exception)/catch(...)`，异常转成中文
  `g_last_error` 返回 -1，Java 侧弹 Toast，不再整进程消失。

### 17.3 NDS 侧补充

- `bootFromFd` 整段包 try/catch（0.1.17 有过一次崩在 `bootFromData` 的
  `_Unwind_Resume` 清理路径，说明有异常从读盘段飞出来），异常改成中文错误；
- `JNI_OnLoad` 装 `std::set_terminate`，未捕获异常时往 `native-crash.txt`
  写一行 `terminate: ...`，下次能直接区分段错误与没人接的异常。

### 17.4 版本

`versionCode 18` / `versionName 0.1.18`，`dist\DualPane-0.1.18.apk`（48,036,740 字节）。
`libdualpane.so` 4,982,992 / `libdualpane3ds.so` 35,345,800（未剥离副本留在
`E:\Refs\azahar\build-android-core\src\dualpane_agent\libdualpane3ds-unstripped.so`）。

## 18. 0.1.19：双屏黑屏、主页面横排、3DS 阶段日志

### 18.1 双屏全黑 = 硬件纹理缓存住第一帧

`EmulatorActivity` 最初是直接 `setImageBitmap(core.frame(sid))`，指望内核原地改像素后
`invalidate()` 就能刷新。真机上是纯黑：硬件加速的 Canvas 按 Bitmap 的 generationId
缓存纹理，`setPixels` / `copyPixelsFromBuffer` 只改像素不换 id，纹理永远是第一帧。

`Bitmap.notifyPixelsChanged()` 是隐藏 API，SDK 里编不过。最后的做法是给 `CoreSource`
加一个 `snapshot(sid)`：界面每次换图时新建一张 Bitmap（NDS 直接从 int[] 建，3DS 用
`Bitmap.copy`），新 Bitmap 就是新 generationId，纹理必然重传。界面只在
`frameIndex()` 变了才取快照，不会空转分配。

顺带在游戏界面底部显示帧号（`· 帧 N`），下次如果还是黑屏，一眼就能区分
「帧没推进」和「推进了但显示不出来」。

### 18.2 主界面改横排

原来竖向堆一列，二维码被屏幕下沿切掉一半。现在 `HORIZONTAL` 两栏：左边按钮列套
`ScrollView`（状态文字再长也滚得动），右边二维码独占一栏（400×400 + 「手机扫码 → 副屏」）。

### 18.3 .cia：从「闪退」变成「载入失败」，现在要查载入器

0.1.18 装到真机后 .cia 不再闪退，弹的是「3DS 载入失败：找不到能处理这个文件的载入器」
——即 `System::Load` 里 `Loader::GetLoader()` 返回了空（`core.cpp:373`）。
这一步只可能是：文件打不开（路径/权限），或者 `IdentifyFile` + 扩展名都没认出类型。

0.1.19 给 3DS 侧补了阶段日志 `dp3ds-stage.txt`（与存档目录同级，导出崩溃记录时会一并带上）：

- `nativeInit 进入 path=...`
- `打开文件失败（路径或存储权限）` 或 `magic=XXXX path=...`
- `GetLoader 非空` / `GetLoader 返回空（找不到载入器）`
- `Load 返回状态 N`（0 = Success）

有了这三行就能直接判：卡在打开、卡在识别、还是卡在容器/密钥。

## 19. 0.1.20：JIT、帧率解耦、副屏横屏单屏、软键与按键并集

上一版真机能进《最终幻想3》但「很卡」，追下去是两个结构性问题叠在一起，这一版一起处理。

**19.1 打开 ARM64 JIT**

`app/src/main/cpp/CMakeLists.txt` 里 `ENABLE_JIT` 原本是 `OFF`，纯解释器跑 FF3 这种 3D 重的必然掉帧。改成 `ON` 后编译通过，链接却停在三个符号上：

```
undefined symbol: melonDS::Platform::DynamicLibrary_Load / _Unload / _LoadFunction
```

引用方是 `ARMJIT_Memory.cpp`（JIT 会试着从平台加载可选后端）。`Platform.h` 只声明了这三个函数，Android 侧一直没实现（桌面版在 Qt/SDL 前端里）。补在 `platform_android.cpp`：

```cpp
struct DynamicLibrary { void* handle; };
DynamicLibrary* DynamicLibrary_Load(const char* lib);   // dlopen(RTLD_NOW|RTLD_LOCAL)
void DynamicLibrary_Unload(DynamicLibrary* lib);        // dlclose + delete
void* DynamicLibrary_LoadFunction(DynamicLibrary* lib, const char* name); // dlsym
```

返回 nullptr 是合法结果（找不到就走编进去的那份后端）。重新 configure 一次让 `ENABLE_JIT` 生效，`ninja -C .native-build dualpane` 链接通过，`.so` 从 4,982,992 涨到 5,310,264 字节（JIT 代码段进来了）。

**19.2 帧率解耦：模拟 60Hz，推流随便多少帧**

以前全 App 只有一个帧驱动：`MjpegServer.produceFrames` 每 1/fps 秒调一次 `encodeFrames()`，而 `encodeFrames()` 里第一件事就是 `core.stepFrame()`——**推一帧才跑一帧**。默认 fps=30，DS 实体是 59.83Hz，于是游戏恒定半速，菜单光标一格一格挪。

改法：

- `MjpegServer` 新增 `emu-clock` 守护线程，固定 `1000/60` ms 调 `core.stepFrame()`，跑空了就 20ms 后再看；
- `encodeFrames()` 不再推进内核，只读 `core.frameIndex()` 和当前帧做 JPEG 编码；
- 推流帧率变成纯粹的「编几张图」，调低只是画面变卡顿，游戏速度不再跟着降。

副作用要注意：模拟线程和编码线程现在同时读同一批 `Bitmap`，可能出现一张撕裂帧，但不会崩；`snapshot()` 那条「给界面独立副本」的路径不变。

**19.3 主机端软键重做**

`EmulatorActivity` 从「一排等宽灰 TextView」改成浮在画面底部的控制层：

- 双屏改为铺满整屏（`FIT_CENTER`），按键半透明浮在底部，不再挤掉可视面积；
- 左十字键簇（3×3 网格）、右 ABXY 菱形、中间 Start/Select 胶囊、L/R 浮在左上/右上角；
- 圆角半透明块 + 细描边，按下变亮绿；`ACTION_UP/CANCEL` 都算松开，避免键卡住；
- 尺寸全走 dp（`TypedValue.applyDimension`），不同 dpi 不会一大一小。

**19.4 按键并集：修「菜单光标上下乱跳」**

主机界面原来直接 `core.setKeyMask(keyMask)`，而 `MjpegServer` 那边有一套「多台副屏取并集」的机制：副屏页面抬手时会 `POST /api/key mask=0`，一并集就 `core.setKeyMask(0)`——把主机正按着的方向键清掉了。两套写入互不合并，表现就是光标乱跳、方向键时灵时不灵。

改法：统一到一个入口。

```java
// MjpegServer
static void setHostMask(int mask);   // 主机界面
static void setRtcMask(int mask);    // WebRTC 通道
private static void pushUnion();     // hostMask | rtcMask | unionKeyMask()
```

`EmulatorActivity.setKey()`、`onPause()` 改调 `MjpegServer.setHostMask()`；`WebRtcBridge` 的 `key` 分支改调 `setRtcMask()`；`handleKey()` 里也改成走 `pushUnion()`。这样三路输入谁都不会把别人清掉。

**19.5 副屏页面：一块屏、横屏、等比居中、左右放按键**

`index.html` 的画面一直是「一小块白图」，原因很直接：`#screen` 只有 `max-width/max-height:100%`、没有 `width/height`，256×192 的图按**固有尺寸**渲染。

- `#screen, #bottomImg` 改成 `width:100%; height:100%; object-fit:contain` —— 一块屏铺满、等比放大、居中，多出来的左右两条黑边正好留给按键；
- 竖屏锁定时靠 `@media (orientation: portrait)` 把 `body` 转 90°：`position:fixed; width:100vh; height:100vw; transform: translate(-50%,-50%) rotate(90deg)`。body 上有 transform 就会成为 `position:fixed` 子元素的包含块，所以页面里那些 fixed 元素跟着一起转、按横屏尺寸排布，不用逐个改定位；
- `#pad` 从 `display:none` 改成默认 `block`：十字键贴左黑边竖直居中、ABXY 贴右黑边、Start/Select 在底部中间、L/R 贴顶部两端；
- 按键尺寸用 `--k` 变量，`Math.min(innerWidth, innerHeight) * 0.085` 算，横屏时正好按画面高度走，手机/平板/电视都不会过大或小到点不到；
- 顺手加了「首次触摸时尝试全屏 + `screen.orientation.lock('landscape')`」，失败就靠上面的旋转兜底。

`ws.html`（低延迟档）同步：canvas 本来就是铺满 + 等比居中绘制，只加了同样的竖屏旋转、`--k` 尺寸、按键默认展开并贴左右黑边；`resize()` 里顺带更新 `--k`。

**19.6 交付**

`dist\DualPane-0.1.20.apk`，48,370,072 字节，versionCode 20 / versionName 0.1.20。

## 20. 0.1.21：KEYINPUT 低有效（光标乱跳的真因）+ 按键层去掉整片灰

**20.1 光标乱跳 = 按键掩码反了**

`melonds_src/NDS.cpp` 里 `SetKeyMask(mask)` 是直接往 `KeyInput` 里 OR：

```cpp
u32 oldkey = KeyInput;
KeyInput &= 0xFFFCFC00;
KeyInput |= key_lo | (key_hi << 16);
```

而 `KeyInput` 初值是 `0x007F03FF`——低 10 位全 1。DS 的 `KEYINPUT` 寄存器是**低有效**：0 = 按着，1 = 松开。也就是说它期望收到的掩码是「1 = 松开」。

我们的 Java/网页一路都是「1 = 按下」的直觉写法，`jni_bridge.cpp` 里原封不动传进去：

```cpp
gNds->SetKeyMask((u32)mask);   // 旧代码
```

后果：什么都不按时传 `0`，寄存器被写成全 0 → **12 个键全部被当成按住**；按 ▲ 时反而变成「除了 ▲ 全按住」。所以光标会疯跳，方向键也不按逻辑走。这不是低帧率抖动，也不是并集冲突——是语义反了。

修法（`jni_bridge.cpp`）：

```cpp
u32 pressed = (u32)mask & 0x0FFF;
gNds->SetKeyMask(~pressed & 0x0FFF);
```

上一版做的「三路输入并集」保留：它解决的是「副屏抬手清掉主机按键」这个独立问题。

**20.2 下半屏蒙灰**

`EmulatorActivity` 的按键层原来是一个横跨整屏的 `LinearLayout`，背景 `#66000000`；它的高度等于三行按键（约 150dp），于是屏幕上从中间往下都被这层半透明灰盖住。

改成只给按键本体上色：

- 控制条背景去掉（`setBackground(null)` 效果），保留 padding；
- 十字键 / ABXY 从 46dp 缩到 38dp 格、34dp 键；
- 填充 `#33FFFFFF`、描边 `#59FFFFFF`，按下仍变亮绿；
- Start/Select 28×36dp、L/R 22×26dp。

**20.3 交付**

`dist\DualPane-0.1.21.apk`，48,370,072 字节，versionCode 21 / versionName 0.1.21。

## 21. 0.1.22：输出端像素完美缩放（画质路线第一步）

**21.1 先说清一个被卡住的事实**

上一轮建议「先开 Azhar 的 `resolution_factor / antialiasing / texture_filter`」，动手核源码发现**开不了**：

- `jni_3ds.cpp` 第 197 行写死 `Settings::values.graphics_api = Settings::GraphicsAPI::Software`，走的是 `RendererSoftware`；
- `CMakeLists.txt` 里 Android 默认 `ENABLE_OPENGL OFF`，melonDS 的 `RendererSettings{ScaleFactor, HiresCoordinates, BetterPolygons}` 也只有 GL 系渲染器才读；
- 软渲染器的输出分辨率是固定的（3DS 400×240、NDS 256×192），`resolution_factor` / MSAA / `texture_filter` 一个都不生效。

所以「真提分辨率」这一步必须先解决「无窗口前端怎么拿到 GL 上下文」（EGL 离屏 pbuffer + `glReadPixels`），这是独立的大改动，已记进 `待办清单.md` 的 Q2/Q3。本轮先做**不需要换渲染器**、但肉眼立刻能看出差别的那层。

**21.2 主机界面：自绘 ScreenView（整数倍 + 最近邻）**

原来是 `ImageView + FIT_CENTER`，走的是双线性插值，256×192 拉到 1200×900 必然发虚。换成自绘 `ScreenView`：

```java
int n = Math.max(1, Math.min((int) (w / bw), (int) (h / bh)));  // 整数倍
paint.setFilterBitmap(false);                                   // 最近邻
canvas.drawBitmap(bmp, src, dst, paint);
```

- 每个模拟器像素正好铺 N 个物理像素，边缘是硬边，文字和菜单框一眼就能看出差别；
- 顶栏加了「像素缩放 / 铺满缩放」开关（`dp_pref` 的 `pixelPerfect` 持久化）：像素模式清晰但四周留黑边，铺满模式面积大但会糊；
- 触摸换算改成读同一个 `destRect()`，两种模式下点击位置都准。

**21.3 副屏页面**

- `index.html`：`#screen/#bottomImg` 加 `image-rendering: pixelated`（最近邻）；
- `ws.html`：`scale` 取整（`fit >= 1 ? floor(fit) : fit`），`ctx.imageSmoothingEnabled = fit < 1`；非整数倍会出现「有的像素宽、有的窄」的抖动，整数倍后画面稳。

**21.4 记录在案的后续**

- Q4 NPU 神经超分：用户 2026-11-27 指定后续排期接入，约束（时序稳定、文字幻觉、QNN/NNAPI 后端、模型候选）已写进待办。
- Q5 离线 AI 超分纹理包：可选。

**21.5 交付**

`dist\DualPane-0.1.22.apk`，48,370,328 字节，versionCode 22 / versionName 0.1.22。

## 22. 0.1.23：3DS 换 GLES 渲染器（EGL 离屏）——画质路线第二步

**22.1 为什么必须走这一步**

3DS 的 `resolution_factor / antialiasing / texture_filter` 只有 GL 渲染器读，软渲染器的输出尺寸固定 400×240。所以「画面真的变清楚」= 让 Azhar 在无窗口的 Android 前端里跑起 GLES：自建 EGL pbuffer 上下文，渲完用 `RequestScreenshot` 把两块屏 `glReadPixels` 读回来，再按原流程交给 Java 上屏 / 推流。

**22.2 构建层**

- `build-android-core` 用 `-DENABLE_OPENGL=ON -DENABLE_VULKAN=OFF` 重新 configure；`ENABLE_SOFTWARE_RENDERER` 保留，这样 EGL 起不来还能退回软渲染。
- `src\dualpane_agent\CMakeLists.txt` 在 `ENABLE_OPENGL` 下补 `EGL`、`GLESv3` 链接；产物 `NEEDED` 里能看到 `libEGL.so` / `libGLESv3.so`。
- 踩坑：`emuwindow_dualpane.h` 的内联函数写成 `return gl_ok;`，成员实际叫 `gl_ok_`，`-Werror` 直接 `use of undeclared identifier`；两处已改。

**22.3 上下文（emuwindow_dualpane.cpp）**

`eglGetDisplay(EGL_DEFAULT_DISPLAY)` → `eglInitialize` → `eglBindAPI(EGL_OPENGL_ES_API)` → `eglChooseConfig(PBUFFER_BIT, ES2_BIT, RGBA8, DEPTH24, STENCIL8)` → `eglCreatePbufferSurface(1600×600)` → 先试 ES3 context、失败退 ES2 → `eglMakeCurrent`。`SwapBuffers()` 是空实现（pbuffer 不交换），`NeedsClearing()` 返回是否有 context；析构里释放 EGL。

**22.4 渲染器选择（jni_3ds.cpp nativeInit）**

```cpp
g_gl = g_window->HasGL();
Settings::values.graphics_api = g_gl ? GraphicsAPI::OpenGL : GraphicsAPI::Software;
if (g_gl) g_window->MakeCurrent();
ApplyQuality();
d3stage(g_gl ? "渲染器：OpenGL(GLES)，EGL pbuffer" : "渲染器：软件（EGL 不可用）");
```

`ApplyQuality()`：`resolution_factor = g_quality(1~4)`、`texture_filter = 倍率>1 ? Bicubic : NoFilter`、`antialiasing = None`（MSAA 在这颗 SoC 上带宽翻倍收益有限，先关）。

**22.5 读回（两屏一张图）**

- `CaptureLayout()`：`width = 400f + 320f`、`height = 240f`，`top_screen = {0,0,400f,240f}`、`bottom_screen = {400f,0,720f,240f}`（`Common::Rectangle<u32>` 是 left/top/right/bottom，right/bottom 为边界语义）。
- `RequestCapture()` 在 `RunLoop()` **之前**挂 `Renderer().RequestScreenshot(g_cap.data(), cb, lay)`——它只在 `RendererOpenGL::SwapBuffers` 里真正执行（建同尺寸 FBO、`DrawScreens(layout)`、`glReadPixels(GL_BGRA, UNSIGNED_INT_8_8_8_8_REV)`）；`RunLoop()` 之后读 `g_cap_done` 得到是否成功。
- `nativeScreenDims` / `nativeFrameCopy` 全部按 `g_gl` 分支：GL 下尺寸 = `400f/320f × 240f`；拷贝时按列切出两屏、**上下翻转**（`glReadPixels` 行序自下而上）+ **交换 R/B**（Bitmap ARGB_8888 要 0xAARRGGBB）。
- 软件路径保持原样（`SoftRenderer().Screen()`），GL 下绝不再 `static_cast` 到软渲染器（那是 UB）。

**22.6 Java 侧**

- `Emulator3DS`：`setQuality(1~4)` / `quality()`，载入前 `nativeSetQuality(quality)` 再 `nativeInit`；`touch()` 换算改成固定乘 `BOT_W/BOT_H`（2x 后位图是 640×480，拿位图尺寸乘会让触点落到左上 1/4）。
- `MainActivity`：新增一颗「3DS 画质：1x 原生 / 2x / 3x」按钮，点一下循环，`dp_pref` 的 `q3ds` 持久化，Toast 提示「重载生效」。
- `syncSize()` 本来就跟 `nativeScreenDims` 走，倍率变了会自动重建 Bitmap/缓冲，不用额外改。

**22.7 交付**

`dist\DualPane-0.1.23.apk`，49,119,896 字节，versionCode 23 / versionName 0.1.23。`libdualpane3ds.so` 重链后未剥离 54,533,784 → 剥离 36,097,072 字节。

**22.8 尚未验证（真机才知）**

- EGL pbuffer 在 OPPO PLD110 / Adreno 上能不能拿到 ES3 context（拿不到会退 ES2，理论上也够跑）；
- 2x 下 FF3 的实际帧率与发热（每帧 `glReadPixels` 两屏 = 800×240+640×240 的同步读回，是最大开销点，若掉帧下一步改成「读回降频到推流 fps」）；
- 按键位置、触摸是否仍准（已按原生坐标修）；
- 崩溃兜底：GL 初始化失败应自动退软渲染，`dp3ds-stage.txt` 里会写「渲染器：软件（EGL 不可用）」。

## 23. 0.1.24：NDS 想走 GL 渲染器 → 撞到「桌面 GL 实现的墙」，改回软渲染 + 3DS 抗锯齿开关

**23.1 试过什么**

目标是 Q3：把 NDS 侧换成 melonDS 的 `GLRenderer`，用 `RendererSettings{ScaleFactor,HiresCoordinates,BetterPolygons}` 做 2x 内部渲染，读回同样复用 EGL 离屏那一套（`gl_context_nds.cpp` 已写好，ES3 pbuffer，ES3 拿不到就放弃 GL）。

**23.2 结果：编不过，而且不是缺一个头文件那么简单**

- 先把 `ENABLE_OGLRENDERER` 打开，另外补了 vendor 里缺的 `cmake/MakeEmbed.cmake`（把 `.glsl` 嵌成 `const char* k<名字>`）。
- 编译报出的缺口清单（都是 **GLES 里不存在** 的桌面 GL 接口）：
  - 着色器全部是 `#version 140`（桌面 GLSL），ES 要 `#version 300 es` + 精度限定符，且 `in/out`、`texture()` 采样写法要逐条校对；
  - `glFramebufferTexture`（桌面/EXT）→ ES 只有 `glFramebufferTexture2D`/`glFramebufferTextureLayer`；
  - `glDrawBuffer`（桌面）→ ES 只有 `glDrawBuffers`；
  - `glColorMaski`（按 draw buffer 单独开通道）→ ES 没有，只能自己按「当前目标 FBO」模拟；
  - `glClearDepth`（double）→ ES 只有 `glClearDepthf`；
  - `GL_UNSIGNED_SHORT_1_5_5_5_REV`（A 在最低位）→ ES 只有 `5_5_5_1`（A 在最高位），位序相反，直接替换会把颜色通道打乱；
  - 全树共 71 处命中。
- 结论：这是**源码级 GLES 移植**（GPU2D_OpenGL/GPU3D_OpenGL/GPU_OpenGL + 22 个 shader），不是打开一个 CMake 选项。官方 melonDS 的 Android 版也只跑软渲染，正是这个原因。

**23.3 本轮怎么处理**

- `ENABLE_OGLRENDERER` 改回 OFF，NDS 维持软渲染 256×192，`libdualpane.so` 只多出 2,920 字节（EGL 骨架编进去了）。
- `gl_context_nds.cpp` + `jni_bridge.cpp` 里的 `DP_HAS_GL` 分支（GL 渲染器选择、`SetRenderSettings`、FPOutputTex 分层 `glReadPixels` + 上下翻转 + RGBA→ARGB）全部保留。移植完成后只要把 CMake 那个开关打开，这条路径就会自动生效，不用再写一遍。
- 顺带补了 `cmake/MakeEmbed.cmake`（melonDS 顶层文件，vendor 时漏了），以后编 GL 目标不会再卡在 shader 嵌入。

**23.4 这版里真正能看到的改进：3DS 抗锯齿**

- `jni_3ds.cpp` 新增 `g_aa` 与 `nativeSetAA`：0=关 / 1=MSAA 2x / 2=MSAA 4x，`ApplyQuality()` 里一并写进 `Settings::values.antialiasing`。
- 主界面「3DS 画质」旁边多一颗「抗锯齿：关 / 2x / 4x」，`dp_pref.aa3ds` 持久化，重载 ROM 生效。
- MSAA 只削多边形边缘，2D 文字/UI 仍是硬边像素，不会糊。

**23.5 交付**

`dist\DualPane-0.1.24.apk`，49,123,992 字节，versionCode 24 / 0.1.24。
`libdualpane.so` 5,313,184（EGL 骨架）；`libdualpane3ds.so` 36,097,472（含 AA 开关）。

**23.6 待真机验**

- 3DS 2x + MSAA 2x 的帧率（tile GPU 上 MSAA 主要吃带宽，2x+2x 是第一个要盯的组合）；
- NDS 侧确认仍走软渲染（`native-stage.txt` 应出现「渲染：软 256×192」——注意这条是在 GL 开关打开后才有，现在 OFF 不会有）。

## 24. 0.1.25：内置「设备诊断」（S4 / NPU 路线的第一步，零依赖）

动机：在下载 QNN SDK 之前，必须先弄清主机上有什么。S4 规格（`docs/sr-lab/S4-超分后端-技术规格.md`）把探测定为 M1 阶段，而 M1 的第一个动作就是把设备指纹与后端库存在性打出来。

主机已确认为 **OPPO K12s（PLD110）**：高通第四代骁龙 6（SM6650）、Adreno 810、2400×1080、RAM 为 **LPDDR4X**（8/12GB，带宽约 17 GB/s 级，不是 LPDDR5x 25.6 GB/s）、ColorOS 14 / Android 14。由此修订两条前提：

- 内存带宽比我上一版规格估的低一档 → 神经超分输出上限继续卡 1600px 宽，不做 2160×720。
- 国行无 GMS → LiteRT 经 Play Services 的 NPU delegate（规格里的 B1）大概率不可用，后端顺序改为 QNN delegate → NNAPI → GPU EASU → CPU → 关闭。

实现（新增 `DeviceProbe.java`，主界面加「设备诊断」按钮）：

- 采集项：`Build` 全字段（含 API 31 的 `SOC_MODEL` / `SOC_MANUFACTURER`）、Android 版本与补丁、ABI、CPU 核数、内存总量、GLES 版本；`getprop` 全量过滤 soc/chip/board/hardware/dsp/npu/hexagon/qti/msm/sm6/adreno（最多 40 行）。
- 库存在性：扫 `/vendor/lib64`、`/vendor/lib`、`/vendor/{lib,lib64}/rfsa/adsp`、`/vendor/dsp`、`/odm/lib*`、`/system/lib*`、`/system_ext/lib64`、`/product/lib64`，名字命中 qnn/snpe/hexagon/adsp/cdsprpc/tflite 的条目连大小一起列出（每类截断 20 条）。
- NNAPI：统计 `/vendor/etc/vintf/manifest.xml`、`/odm/etc/vintf/manifest.xml` 里 `neuralnetworks` 的声明次数。应用内无法枚举驱动，这一点在输出里明写「需 adb dumpsys」。
- GMS：`com.google.android.gms` 版本；无则直接判定 B1 路径不可用。
- 自动结论段：QNN 后端库 / delegate so / HTP / NNAPI 声明 / GMS 五项各给「有 / 无 / 需打包」，供 M1 打表时一行看完。

工程实现要点：

- 全部只读，不申请任何权限；每一步 try/catch，列目录不可读返回 null，绝不抛异常（探测本身不能变成新的崩溃源）。
- 探测跑在 `device-probe` 线程，结果写 `外部私有目录/diag-device.txt`，界面用 `ACTION_CREATE_DOCUMENT` 导出（沿用崩溃记录的导出通道，文件名 `dualpane-device.txt`）。
- 导出提示语从「去下载目录找 dualpane-crash.txt」改为「已保存到刚才选择的位置」，因为同一通道现在服务两种文件。

产物：`dist\DualPane-0.1.25.apk`，49,128,088 字节（较 0.1.24 +4,096），versionCode 25 / 0.1.25。

## 25. 0.1.26：真机探测结果落地 + 两处 bug 修正

真机 `dualpane-device.txt`（OPPO PLD110，2026-11-28 11:34）关键结论：

- SoC 字段 `SM6650` / 厂商 `QTI`，与「第四代骁龙 6」一致；**Android 16 / SDK 36**（正式版推送已到位）。
- 内存总量 **7.21 GB，可用仅 1.93 GB** → 这是 8GB 版本，内存是硬约束（3DS 2x + MSAA + 任何模型都要按这个预算算）。
- QNN 后端库位于 **`/odm/lib64`**：`libQnnHtp.so`(1.7MB)、`libQnnHtpPrepare.so`(30MB)、`libQnnHtpV73Stub.so` + `V73CalculatorStub` → **HTP 架构 V73**；另有 Cpu/Gpu/System/Saver。SNPE 同套齐全（相机侧在用），说明 HTP 是活的。
- **缺 `libQnnTFLiteDelegate.so`**（delegate 必须自带），**未见 V73 的 Skel**（需打包并按 `skel_library_dir` 指过去，否则 graph finalize 会报找不到 Skel）。
- **VINTF 里 `neuralnetworks` 声明次数 = 0** → NNAPI 这条路彻底不可用，规格里的 B2 划掉。
- GMS 存在（26.18.33）→ 修正上一轮「国行无 GMS」的判断；但本机无 NNAPI HAL，Play Services 的 NPU delegate 无处落，仍以 QNN 为准。

结论：QNN 是这台机器唯一可行的 NPU 路线，且属于「系统内已有 HTP 后端库」的最理想情况——只需自备 delegate + Skel + V73 编译的模型；`libQnnHtpPrepare` 30MB 只在 PC 端离线转换用，不进 APK。

本轮代码改动：

1. `WebRtcBridge.feed()`：补 `s.capturer != null` 判断。崩溃日志里 0.1.19 的 `NullPointerException`（frame-producer 线程）就是会话对象存在但 capturer 尚未初始化时被 push；原代码只判了 `src` 没判 capturer。
2. `jni_3ds.cpp`：`d3stage()` 加时间戳（`MM-DD HH:MM:SS`）。`dp3ds-stage.txt` 是跨运行追加的，之前没有时间戳，导致无法区分「这次」与「上个版本留下的」——上一轮的 .cia 失败结论就因此无法定年。
3. `jni_3ds.cpp` 载入前探针：改为打印**文件字节数 + 头部 8 字节的十六进制**。原先按字符打印，`.cia` 的 `20 20 00 00` 会显示成「两个空格 + NUL」，看起来像空字符串，被误读成「读不到文件头」。同时 GetLoader 那一行改注明「CIA 分支已编译」。

真机上另有两条已验证事实：`dp3ds-stage.txt` 出现「渲染器：OpenGL(GLES)，EGL pbuffer」「画质：内部倍率 x2，无 AA」→ 0.1.23 的 EGL 离屏上下文与 0.1.24 的画质开关在真机成立，可从待验收项划掉。

产物：`dist\DualPane-0.1.26.apk`，49,132,184 字节，versionCode 26 / 0.1.26。

## 26. 0.1.27：冻结看门狗 + CIA 载入器卡点定位

真机现象（2026-11-28 11:50 之后）：NDS FF3 运行一段时间后画面定住、帧号停在 4138；3DS `.cia` 仍报「找不到载入器」。

`.cia` 已有硬证据（0.1.26 新探针）：

- `文件 468771904 字节，头部 20 20 00 00 00 00 00 00` → 文件**完整**且是合法 CIA 头，不是拷贝截断，也不是「读不到文件头」。
- `GetLoader 返回空` 依旧。`Loader::GetLoader()` 只有一处会提前返回空：内部 `FileUtil::IOFile` 打不开文件（loader.cpp:161-165）。而我们自己的 `std::fopen` 对同一路径是成功的 → 卡点就在 IOFile 这一层，不是扩展名、不是类型识别。

本轮改动：

1. `MjpegServer` 加 `emu-watchdog` 线程：模拟时钟 **3 秒没推进**就写一份 `crash-*.txt`（stage=`emu-stall`），内容含内核帧号、在线客户端数、堆占用，并附带 **emu-clock 线程的完整栈**。之前「画面定住」只能靠猜是线程死了、卡 JNI 还是被 GC 拖住，现在卡住就有栈。
2. `emuClock` 单帧耗时 > 800ms 时记一次（`emu-slow`，5 秒限频）：区分「掉帧」与「这一步卡死」。
3. `CrashLog.watch()`：新增「无异常现场快照」入口（可带指定线程的栈）。导出崩溃记录时会自动挑最新那份，所以看门狗写的东西和真崩溃走同一条导出通道。
4. `jni_3ds` 载入探针再补三项：`access(R_OK)` 与 errno、`FileUtil::IOFile` 是否打得开 + 大小、`GuessFromExtension(".cia")` 的判定值。下一份 `dp3ds-stage.txt` 就能把 CIA 卡点钉死。

另：截图里「只有一块屏」不是布局 bug——上屏是 FF3 开场天空、下屏全黑，双屏合成后右半是黑，与背景连成一片。底部 `St art` / `Se le` 换行截断是软键宽度问题，记在待办（键宽按文字长度自适应）。

产物：`dist\DualPane-0.1.27.apk`，49,132,184 字节，versionCode 27 / 0.1.27。

## 第 27 节：0.1.28 —— .cia 载入真因（「!」路径前缀）+ 看门狗单调时钟

**1. .cia「找不到能处理这个文件的载入器」的真因（已修）**
`common/android_utils.cpp` 的 `TranslateFilePath()` 约定：路径以 `!` 开头 = 已经是 POSIX 真实路径，直接去掉 `!` 用；否则一律当成相对路径，拼上 `GetUserDirectory()`。
我们传的是 `/storage/emulated/0/Android/data/io.dualpane.app/files/roms/xxx.cia`（绝对路径，带 `/` 但没 `!`），被拼成 `<userDir>/storage/emulated/0/...` 这种不存在的路径 → `IOFile` 打不开 → `loader.cpp` 的 `GetLoader()` 提前 `return nullptr` → 「找不到能处理这个文件的载入器」。
这也解释了 0.1.27 探针里 `std::fopen` 成功而 `IOFile` 失败、改名成短 ASCII 名也同样失败——问题从来不在路径字符/长度/权限。
**修法**：`jni_3ds.cpp` 里构造 `loader_path = path`，若首字符为 `/` 就在前面插入 `!`，之后 `GetLoader(loader_path)`、`Sys().Load(*g_window, loader_path)` 全用带标记的路径。探针同时打 `IOFile(!前缀)` 打开结果便于复验。

**2. 冻结看门狗改用单调时钟**
`emu-stall` 那次显示「已 6086ms 没有推进」，但线程栈停在 `Thread.sleep`（正常节拍点）、堆仅 4MB——说明 java 层在正常跑。`lastTickAt` 原来用 `System.currentTimeMillis()`（墙钟，会被 NTP/系统校时跳变），改为 `SystemClock.elapsedRealtime()`（单调），顺带把单帧耗时测量也换成同一个时钟，避免假告警。

**产物**：`dist\DualPane-0.1.28.apk`，49,132,184 字节，versionCode 28 / 0.1.28，MD5 2C6F7AC00EE7E83B90E4066BC188D61B；`libdualpane3ds.so` 36,100,080 字节（APK 内一致）。

## 第 28 节：0.1.29 —— .cia 解析逐步留痕（定位「Load 返回状态 3」）

**真机回执（0.1.28）**：`!` 前缀修对了 —— `IOFile(!前缀) 打开=成功 大小=468,771,904`、`GetLoader 非空`，卡点从「找不到载入器」推进到 `Load 返回状态 3`。

**状态 3 的语义**：`Core::ResultStatus` 里 `Success=0, ErrorNotInitialized=1, ErrorGetLoader=2, ErrorSystemMode=3`。`core.cpp:404` 只在 `app_loader->LoadKernelMemoryMode()` 抛出**无法归类的** Loader 状态时才回落到 3（Encrypted→5、InvalidFormat→4、GbaTitle→7、Artic→13 都被单独映射过）。所以 3 说明 `base_ncch.Load()` 返的是 `Error` / `ErrorNotFound` / `ErrorNotImplemented` 这一类，具体哪一行不知道。

**这一版的改法**：新增 `src/dualpane_agent/dualpane_stage.h`（`namespace dphook { void Stage(const std::string&); }`），实现在 `jni_3ds.cpp` 全局作用域里转发给 `d3stage`（放匿名 namespace 里别的 .cpp 链不到；名字不能叫 `DualPane`，会和渲染窗口那个 namespace 撞歧义）。`src/core/file_sys/ncch_container.cpp` 在 `.cia` 与 NCCH 的每一步都埋了 checkpoint：
- 认出 0x2020 头 → 容器解析成功（打 content 数量）→ 选中 content（打 index/偏移/大小）→ content type（明文/加密）→ ticket ConsoleID；
- LoadHeader 失败（状态码）→ content_size 与文件大小 → 偏移 0 读不到 0x200 头 → 魔数不对（打实际十六进制）→ 加密分支/解密读取器就绪 → 扩展头读到（打 system_mode 与 program_id）→ 读扩展头失败。

**产物**：`dist\DualPane-0.1.29.apk`（49,136,280 字节，versionCode 29 / 0.1.29，MD5 171AE46B60000CFF33C1C93ABEE4156C）。

## 第 29 节：0.1.30 —— 状态 3 的真因（AutoOpenNCCHNCSD 不认 .cia，CIA 分支从未执行）

**真机回执（0.1.29）**：`IOFile(!前缀) 打开=成功`、`GetLoader 非空`、`Load 返回状态 3`，但整份日志里**一条 `CIA:` checkpoint 都没有**。这本身就是结论：`OpenCIAContent()` 压根没被调用。

**根因**：`NCCHContainer::NCCHContainer(const std::string& filepath, u32 partition)` 里
```cpp
file = AutoOpenNCCHNCSD(filepath);
if (file != nullptr && file->IsOpen()) cia_open_failed = OpenCIAContent() != Success;
```
`AutoOpenNCCHNCSD()` 只认 `NCCH`/`NCSD` 魔数（以及 bundle/crypto/Z3DS 包装），`.cia` 的头部是 `0x2020`，一律判成 `NullIOFile` → `IsOpen()` 为假 → `.cia` 专用分支被跳过。于是 `base_ncch` 里躺着空文件，`LoadHeader()` 第一句 `if (!file || !file->IsOpen()) return Error` 直接失败，`LoadKernelMemoryMode()` 拿到 `Error`（未归类）→ `core.cpp` 回落到 `ErrorSystemMode = 3`。
`OpenFile()` 那条路径也有同样问题（`if (!file->IsOpen()) return Error` 提前返回）。

**修法**：两处都在 `AutoOpenNCCHNCSD` 之后补一步——若返回空/未打开，就用 `FileUtil::IOFile(filepath, "rb")` 直接开原始文件（路径已带 `!` 前缀），再交给 `OpenCIAContent()` 判断是不是 CIA；不是 CIA 的话 `OpenCIAContent` 会因为 `header_size != 0x2020` 原样放行，不影响 .3ds/.cci。

**同时补的观测能力**（这一轮就算还失败也不用再瞎猜）：
- `jni_3ds.cpp` 新增 `CIA 探针`：直接拆开 CIA 头（type/cert/tik/tmd/meta/content 大小）、TMD content 列表（存在/大小/类型/偏移）、选中的 content 是否加密、ticket ConsoleID、内层 NCCH 头（magic/内容大小/no_crypto/exefs/romfs/extheader/program_id）。扩展名 `.cia` 时在载入前自动跑一遍。
- `ResultText()` 增加 `ErrorSystemMode` 分支：状态 3 现在会把 `NCCHCryptoLastError()` 的具体原因拼进提示，不再只有「载入失败（状态码 3）」。

**产物**：`dist\DualPane-0.1.30.apk`，49,144,472 字节，versionCode 30 / 0.1.30，MD5 6657300CE862C437BE59F6098C220BF2；`libdualpane3ds.so` 36,112,000 字节。

## 第 30 节：0.1.31 —— .cia 通了容器层，卡点推进到「Init/装载」阶段

**真机回执（0.1.30，12:55:25）**：CIA 探针全绿 —— 容器解析=0、CIA 头 type=0/cert=2560/tik=848/tmd=2964/meta=15040/content=468742144、TMD 3 块 content、`content[0] 大小=437231616 类型=0x0000 偏移=14720`、`加密=否 ticket ConsoleID=0`、内层 `magic=0x4843434E`（NCCH）`no_crypto=1` `exefs=22/9146` `romfs=9168/844800` `extheader=1024` `program_id=000400000018A400`；随后 `CIA: 选中 content 0（明文）`、`NCCH: LoadHeader 通过`、`NCCH: 扩展头读到了 system_mode=0`。

**核算自证**：`exefs 22 + exefs 9146 + romfs 前缀` 用 0x200 单位折算——`(9168 + 844800) * 0x200 = 437,231,616`，与 content[0] 的文件大小**完全相等**。说明偏移/大小/kBlockSize(0x200) 全对，这是块真正的游戏 NCCH（ExeFS 约 4.7MB、RomFS 约 432MB），不是手册或别的东西。

**新卡点**：日志到「扩展头读到了」就断了 —— 再没有 `Load 返回状态 N`，`LOAD-END ok` 只是 Java 侧拷贝步骤结束。同时 `native-crash.txt` 为空（3DS 侧此前没有信号处理器），所以既可能是 `Sys().Load` 内部某步硬崩，也可能是卡住。`dp3ds-stage.txt` 一个时间戳就结束，无法区分。

**这一版补的两件事**：
1. **3DS 原生崩溃捕获**（`jni_3ds.cpp`）：装 `SIGSEGV/SIGBUS/SIGABRT/SIGILL/SIGFPE` 处理器，写 `[CRASH] 信号名(编号) 故障地址=` + 最多 24 层回溯 PC 到同一个 `dp3ds-stage.txt`，写完恢复默认并重抛（系统 tombstone 也留）。信号上下文里不能用 `std::string`，所以另存了一份 `g_diag_dir_c`。
2. **`core.cpp` 装载全链路 checkpoint**：`Core: 系统模式确定` → `Init: 内存/内核已建` → `Init: CPU 核心已建` → `Init: DSP 已建` → `Init: 开始注册系统服务(title=)` → `Init: 系统服务注册完成` → `Init: GPU 已建` → `Init: 完成` → `Core: AM 标题表已载入` → `Core: 开始 app_loader->Load` → `Core: app_loader->Load 返回 N`。

**产物**：`dist\DualPane-0.1.31.apk`，49,148,568 字节，versionCode 31 / 0.1.31，MD5 85CC7368535ADC12FE729CA2F911A92B；`libdualpane3ds.so` 36,116,424 字节。

## 第 31 节：0.1.32 —— 「unordered_map::at: key not found」= lle_modules 表在安卓精简 JNI 里是空的

**真机回执（0.1.31，13:06:24 那次）**：checkpoint 把卡点钉死在 `Init: 开始注册系统服务（title=1125899908457472）` 之后、`Init: 系统服务注册完成` 之前 —— 即 `Service::Init(*this, loading_title_id, lle_modules, !app_loader->DoingInitialSetup())` 里抛异常。Toast 显示 `3DS 内核初始化异常: unordered_map::at: key not found`，说明不是信号崩溃，是个正常的 C++ 异常被我们 JNI 的 catch 接住了（`native-crash.txt` 因此为空）。顺带确认：`mode=6 cores=4`（6=Application，4 核）、`title=0x000400000018A400` 与 NCCH 扩展头的 program_id 一致。

**根因**（`src\core\hle\service\service.cpp:205`，`AttemptLLE`）：

```cpp
if (!Settings::values.lle_modules.at(service_module.name) && ...
```

`Settings::values.lle_modules` 是 `std::unordered_map<std::string,bool>`，**由前端配置加载流程灌满**：Qt 在 `citra_qt/configuration/config.cpp:544`、安卓官方在 `src/android/app/src/main/jni/config.cpp:375`、libretro 在 `citra_libretro.cpp:80` 都按 `service_module_map` 的 41 个名字逐个 `emplace(name, false)`。我们的 `dualpane_agent/jni_3ds.cpp` 是自建精简 JNI，**从来没走过 config.cpp**，这张表从空开始 → 第一个模块（`FS`）就 `.at()` 抛 `std::out_of_range`。全仓扫描确认这是唯一一处对 Settings 容器用 `.at()` 的代码，改完不会有第二颗雷。

**修法**（等价改写，不改语义）：前端的语义是「表里没有这个名字 = 该模块禁用 LLE」，所以：

```cpp
const auto lle_it = Settings::values.lle_modules.find(service_module.name);
const bool lle_enabled = lle_it != Settings::values.lle_modules.end() && lle_it->second;
if (!lle_enabled && (!enable_recommended_lle_modules || !service_module.is_online_recommended))
    return false;
```

这样表空/缺键都按「HLE 实现」处理，与官方前端缺省行为一致（而且我们本来就只用 HLE，不加载任何 LLE 系统模块）。

**产物**：`dist\DualPane-0.1.32.apk`，49,148,568 字节，versionCode 32 / 0.1.32，MD5 EB0A884EE7CA8A194586B7F96EC2970E（与 0.1.31 字节数相同是 zip 对齐巧合，MD5 不同）。

## 第 32 节：0.1.32 真机复验 —— lle_modules 异常消失，注册阶段改成了硬崩

**真机回执（13:19:00 / 13:19:08 两次）**：`Settings::values.lle_modules` 的 `out_of_range` 不再出现（Toast 不再报「unordered_map::at: key not found」，`native-crash.txt` 仍空），但日志仍停在 `Init: 开始注册系统服务（title=1125899908457472）`，进程直接消失 —— 从「抛异常」变成了「信号级崩溃或被杀」。因为 `dp3ds-stage.txt` 里没有 `[CRASH]` 行，暂时分不清是「崩溃处理器没生效」还是「栈溢出/被系统杀」。

**一处日志异常值得记一下**：13:19:00 那段里 `内层 NCCH magic=...` 这一行没有时间戳前缀，说明那次有两个载入流程在同时写同一个 `dp3ds-stage.txt`（时间轴上 13:06:00/06/13/19/24 每 6~7 秒一次载入，属于反复点选）。**如果两次 nativeInit 并发，会共用全局 g_window/g_gl，互相踩踏就会直接崩**——这条留作待验假设，先靠下一版日志区分。

**0.1.33 加的两处观测**：
1. `service.cpp` 的 `Service::Init` 循环里每个模块打一行 `Service: 注册模块 <NAME>`（41 个模块，严格按 `service_module_map` 顺序），崩在哪个模块一目了然。
2. `nativeInit` 开头 `InstallCrashHandler()` 之后补一行 `3DS: 原生崩溃处理器已安装`——这行出现了就证明信号处理器确实挂上了，之后若仍闪退且无 `[CRASH]`，就是栈溢出或被系统杀（不是我们漏装）。

**产物**：`dist\DualPane-0.1.33.apk`，49,148,568 字节，versionCode 33 / 0.1.33，MD5 14D0CE11CA7C0EC9584DA0CC49187713。

## 第 33 节：0.1.33 真机回执 —— 卡在 CECD 模块，真凶是 assert 走 __builtin_trap（SIGTRAP，之前没接）

**真机回执（13:32:22）**：逐模块日志把范围压到极窄：

```
Service: 注册模块 AM        ← OK
Service: 注册模块 BOSS      ← OK
Service: 注册模块 CAM       ← OK
Service: 注册模块 CECD      ← 打到这里就没了
```

即崩在 `CECD::InstallInterfaces` → `std::make_shared<Module>(system)` 里。

**为什么之前一条崩溃记录都没有**：`src\common\common_funcs.h:48` 里 `Crash()` 的定义是 `__builtin_trap()`，ARM64 上是一条 `brk`，对应信号是 **SIGTRAP**；而我们的处理器只挂了 `SIGSEGV/SIGBUS/SIGABRT/SIGILL/SIGFPE`，**没挂 SIGTRAP**，默认动作直接杀进程、不留 tombstone、也不进我们自己的日志 —— 这就是「闪退且日志停在半句」的机制。另外 `ASSERT_MSG` 先 `LOG_CRITICAL` 再 `Common::Log::Stop()` 再 trap，所以 Azahar 自己的日志也断在那里。

**CECD 构造里会 trap 的地方**（`cecd.cpp:1392` 起）：打开系统存档 `0x00010026`，失败且不是 `ResultNotFound` 就 `ASSERT_MSG(archive_result.Succeeded())`；`NotFound` 则 `Format()` 后重开，再 `Unwrap()`（Unwrap 失败同样走 `UNREACHABLE` → trap）；之后 `eventlog.dat`、`MBoxList` 两处 `OpenFile().Unwrap()` 也一样。

**0.1.34 的改法**：
1. 崩溃处理器补 `SIGTRAP`，并 `sigaltstack` 建 256KB 备用信号栈（栈溢出也能落记录）；`SignalName` 里 SIGTRAP 标注为「__builtin_trap/断点」。
2. `ApplySaveDir` 之后补一行 `3DS: 诊断日志就绪（<dir>）`，这样能确认处理器确实拿到了可写目录（0.1.33 那行「处理器已安装」写在 ApplySaveDir 之前，目录还是空的，所以它没落盘 —— 不是处理器没装）。
3. `CECD::Module` 构造改为**不 trap**：打开失败 / 格式化后重开失败 / eventlog 或 MBoxList 打不开，都只记 `dphook::Stage` 并把 `cec_data_ready=false` 直接返回；`InstallInterfaces` 见到 false 就跳过 CECD 注册（三个 `cecd::*` 端口不注册，游戏问就说没有）。新增 `Module::CecDataReady()`。
4. 保留 `Service: 注册模块 <NAME>` 逐模块日志。

**预期**：这一版 CECD 不会再打死进程，日志应能继续 `DLP / DSP / FRD / ...` 一路到 `Init: 完成` 和 `app_loader->Load`；同时能看到 `CECD: 打开系统存档 0x00010026 → 成功/失败` 这一行，从而知道 CECD 到底卡在打开还是格式化。

**产物**：`dist\DualPane-0.1.34.apk`，49,152,660 字节，versionCode 34 / 0.1.34，MD5 5C31D078D2A023AEFC0A45B6527E60D5。

## 第 34 节：0.1.35 —— 按对齐报告落实第一档（设置最小集 + 前端注册 + early loader）

依据 `docs\3DS-载入对齐调查报告.md` 第一档，改动全在 `dualpane_agent\jni_3ds.cpp`，未动 core 里的模块实现：

1. **LLE 模块表填满**：`EnsureLogAndSettings()` 里遍历 `Service::service_module_map`，把 41 项 `lle_modules` 全 `emplace(name,false)`（与 libretro `retro_init()` 完全一致），并打印 `设置：LLE 模块表已填 N 项`。与 0.1.32 把 `.at()` 改成 `find` 形成双保险。
2. **设置补四项**：`enable_required_online_lle_modules=false`（否则每个 online 推荐模块都去 NAND 找系统 title）、`use_disk_shader_cache=false`（默认是 true，原型不写缓存，也少一条 Load 期失败路径）、`custom_textures=false`（Q5 纹理包不接）。
3. **`FileUtil::SetCurrentRomPath(path)`**：放在 `ApplyQuality()` 之后、`PrecheckImage` 之前，对齐 native.cpp:293。
4. **`Frontend::RegisterDefaultApplets(Sys())`**：进程内只做一次（`g_applets_ready`），注册 DefaultKeyboard + DefaultMiiSelector 桩 —— 官方 native.cpp:352 也在 Load 前做。
5. **early loader**：原来只在探针块里 `GetLoader` 看一眼就丢；现在读到非空就 `ReadProgramId(program_id)` 并 `Sys().RegisterAppLoaderEarly(app_loader)`，Load 复用它（对齐 native.cpp:294-298、libretro:562）。日志新增 `program_id=...`、`Loader：已 early 注册给内核`。
6. **Load 成功后补两步**：`Sys().GPU().ApplyPerProgramSettings(program_id)`（program_id≠0 时）与 `Sys().RegisterCoreLoopThreadId()`。
7. **跑帧线程登记**：`nativeRunFrame` 首帧时若未登记过，再 `RegisterCoreLoopThreadId()` 覆盖成真正跑 `RunLoop` 的线程（我们的载入线程和跑帧线程不是同一个，这点与官方 emulation-thread 模型不同）。

**新增全局**：`g_applets_ready`、`g_core_loop_thread_registered`。

**产物**：`dist\DualPane-0.1.35.apk`，49,164,952 字节，versionCode 35 / 0.1.35，MD5 397CB45F481BC8A68CFC3AD99E083E71。

## 第 35 节：0.1.35 真机回执 —— 卡到 NEWS，并且抓到了 SIGTRAP；根因是 TranslateFilePath 返回空串

**真机回执（13:59:08）**：0.1.35 的新增观测全部生效：

```
3DS: 诊断日志就绪（/storage/emulated/0/Android/data/io.dualpane.app/files）
设置：LLE 模块表已填 41 项（全 false）
前端：DefaultApplets 已注册（软键盘 + Mii 选择器桩）
program_id=1125899908457472
Loader：已 early 注册给内核
```

服务注册一路过 FS/PM/LDR/PXI/ERR/AC/ACT/AM/BOSS/CAM，然后在 CECD：

```
CECD: 打开系统存档 0x00010026 → 失败
CECD: 存档不存在，开始格式化
CECD: 格式化后重开 → 失败
CECD: 格式化后仍打不开，跳过 CECD
CECD: 数据未就绪，跳过注册
```

0.1.34 的「不 trap」生效了（CECD 自己没打死进程）。继续 CFG/DLP/DSP/FRD/GSP/HID/IR/MIC/MVD/NDM/NEWS，在 **NEWS** 上：

```
[CRASH] SIGTRAP（__builtin_trap/断点）(5) 故障地址=0x72286a52c4
#00 pc=0x72283f156c ...
```

**SIGTRAP 处理器这次真的落盘了**，0.1.34 补的 `SIGTRAP` + `sigaltstack` 是对的。

**根因锁定**：`Format` 只做一件事 —— `FileUtil::CreateFullPath(系统存档目录)`，然后 `Open` 用 `FileUtil::Exists` 判断。两者都走 `AndroidUtils::TranslateFilePath()`：

```cpp
if (filepath.front() == '!') return filepath.substr(1);
auto userDirLocation = GetUserDirectory();
if (userDirLocation) return *userDirLocation + "/" + filepath;
return "";                       // ← 上游这里返回空串
```

我们的精简 JNI 没注册 `NativeLibrary.getUserDirectory()` 静态方法表，`GetUserDirectory()` 返回 `nullopt`，于是**所有非 `!` 路径都被翻译成空字符串**：`stat("")` / `mkdir("")` 必然失败。后果就是 NAND、SDMC、系统存档的建目录与存在性检查**一律"打不开"**——CECD 打开 `0x00010026` 失败、格式化后重开仍失败，NEWS 里同样的系统存档路径再 assert 一次，就是这次 SIGTRAP。

（之前 `.cia` 能读是因为给 `IOFile` 传的参数带了 `!` 前缀，走了第一分支；其他所有走 FileUtil 的路径都没有前缀。）

**修法（0.1.36）**：`TranslateFilePath` 在没有 JNI 用户目录时**退回「原样使用路径」**（我们的路径本来就是绝对的 POSIX 私有目录路径）。`!` 前缀语义保持不变。这一处修掉，NAND/SDMC/系统存档的建目录、存在性检查、读写全部落到真实路径上。

**产物**：`dist\DualPane-0.1.36.apk`，49,164,952 字节，versionCode 36 / 0.1.36，MD5 EFA19D77C963AFCDF76A6367CA00AC28。

## 第 36 节：0.1.36 真机回执 —— 系统存档打通，41 个服务全部注册完，崩在 GPU 构造

**回执（`dualpane-crash_7.txt`，14:07:46 段）**：

```
CECD: 打开系统存档 0x00010026 → 失败
CECD: 存档不存在，开始格式化
CECD: 格式化后重开 → 成功        ← 上一版这里是"失败"
Service: 注册模块 CFG … SPI（一路全过）
Init: 系统服务注册完成           ← 41 个模块全过，第一次到这一行
[CRASH] SIGSEGV(11) 故障地址=0x0
  #00 pc=0x721be915ac  #01 pc=0x721c626c70  #02 pc=0x72c9f730b8  #03 pc=0x730aadf860
```

对比 13:59 那次回执（0.1.35 跑的），同一份 .cia、同一段日志，唯一差别就是 CECD 从「格式化后重开失败」变成「成功」——**`TranslateFilePath` 返回空串那个根因确认了**。而且失败点从第 20 个模块直接推到了「服务注册完成之后」，一次性跨过 21 个模块，说明这条修的是系统性坑，不是单个 assert。

**新崩溃形态变了**：`SIGSEGV`、故障地址 `0x0`、只 4 帧——典型的**空指针解引用**，不是 `__builtin_trap` 的 assert。位置在 `core.cpp` 的 `Service::Init` 之后、`Stage("Init: GPU 已建")` 之前，也就是第 689~706 行这段：

```cpp
registered_image_interface ...            // 无所谓
custom_tex_manager = make_unique<...>     // 无所谓
auto gsp = GetService<GSP_GPU>("gsp::Gpu");
gpu = std::make_unique<VideoCore::GPU>(...);   // ← 最可能
```

**怀疑点**：`VideoCore::GPU` 构造里 `CreateRenderer` → `RendererOpenGL` → 成员 `Driver driver`，`Driver::Driver()` 第一件事就是 `ReportDriverInfo()`/`glGetIntegerv` 等真实 GL 调用。这条链要求 **当前线程有 current 的 GL context**。我们 `nativeInit` 里在 `System::Load` 之前调了 `g_window->MakeCurrent()`（第 632 行），理论上满足；但 `glGetString` 返回 null 时上游直接 `std::string((const char*)nullptr)` 也会读到 0。

**0.1.37 改动（为了下一轮一枪定死）**
1. `CrashHandler` 每帧改用 `dladdr`，打印 `off=0x… base=0x… 模块名`。之前只有绝对 PC，so 基址随机导致没法符号化；现在偏移是相对文件偏移，可以直接 `llvm-symbolizer --obj=<unstripped so> -f 0x<off>`。
2. `core.cpp` 在 684~707 之间加三处 checkpoint：`ImageInterface 就绪` / `CustomTexManager 就绪` / `已取 gsp::Gpu 服务，开始构造 GPU` / `GPU 构造返回`。下一份回执能直接看出是「构造 GPU 时崩」还是「构造完紧接着崩」。

**产物**：`dist\DualPane-0.1.37.apk`，49,164,952 字节，versionCode 37 / 0.1.37，MD5 7B89729A2CF6D8CD5254AE41276EF6E1。

## 第 37 节：0.1.37 回执符号化 —— 真凶是 glad 没加载，所有 gl* 函数指针都是 null

**回执（`dualpane-crash_8.txt`，14:17:19 段）**：

```
Init: 系统服务注册完成
Init: ImageInterface 就绪
Init: CustomTexManager 就绪
Init: 已取 gsp::Gpu 服务，开始构造 GPU（渲染器将在这里初始化）
[CRASH] SIGSEGV(11) 故障地址=0x0
  #00 off=0x147c6f0 base=0x722511e000 …libdualpane3ds.so
  #01 off=0x1c11f98 base=0x722511e000 …libdualpane3ds.so
  #02 off=0x60b8 base=0x72c9f6d000 /apex/com.android.art/lib64/libsigchain.so
  #03 off=0x860 base=0x730aadf000 [vdso]
```

**dladdr 偏移符号化结果**（`llvm-symbolizer --obj=libdualpane3ds-unstripped.so -f -j -i`）：

- `#00` → `(anonymous namespace)::CrashHandler(int, siginfo*, void*)`，`jni_3ds.cpp`
- `#01` → `Dynarmic::Backend::(anonymous namespace)::SigHandler::SigAction`

也就是说：**这 4 帧全是信号处理链本身**（我们的 handler → Dynarmic 的 handler → libsigchain → vdso），真正的故障指令没进回溯。SIGSEGV 处理链在 Android 上是 libsigchain 代理 + Dynarmic 的 JIT 换页处理器链到我们，链式调用导致 `_Unwind_Backtrace` 停在处理链上。

**结论（不依赖回溯也能定死）**：`故障地址=0x0` + checkpoint 恰好停在「开始构造 GPU」+ 上游渲染器全部通过 **glad 函数指针表**调 GL，而我们的自建 `EmuWindow_DualPane::InitGL()` 只建了 EGL context，**从没调过 `gladLoadGLES2Loader`**。官方 Android 前端是在 `emu_window_gl.cpp:122` 做这一步的（`gladLoadGLES2Loader((GLADloadproc)eglGetProcAddress)`），我们照搬了 `EmuWindow` 的接口却漏了这一句 —— 所以 `glGetIntegerv/glGetString` 全是空指针，`RendererOpenGL` 的 `Driver` 构造第一步就跳 0。

这也解释了为什么之前"渲染器看起来就绪"：日志里那句「渲染器：OpenGL(GLES)，EGL pbuffer」只说明 EGL context 建起来了，**没说明 GL 入口点加载好了**。

**0.1.38 改动**
1. `emuwindow_dualpane.cpp`：`eglMakeCurrent` 成功后立即 `gladLoadGLES2Loader(eglGetProcAddress)`，失败则打日志并退回软件渲染（`ReleaseGL()` + 返回 false，`HasGL()=false`，jni 侧自动切软件渲染器，不再崩）。
2. 加载成功后打印 `GLAD 已加载：<GL_VERSION> / <GL_RENDERER>`——下一份回执里这一行能直接确认走上 GL 且拿到的是哪颗 GPU 驱动。
3. `CMakeLists.txt`：`glad` 加入 `dualpane3ds` 链接（`video_core` 对 glad 是 PRIVATE 链接，不传递）。
4. `CrashHandler`：新增从 `ucontext_t` 取 **现场 PC**（`uc_mcontext.pc`）并打 `off=`。以后跳空指针这类崩溃不用再靠猜——回溯只看到处理链时，现场 PC 才是真凶。

**产物**：`dist\DualPane-0.1.38.apk`，49,169,048 字节，versionCode 38 / 0.1.38，MD5 FAF4AF358F46FDDC5EAA1082F245A9FB。

## 第 38 节：0.1.39 —— 把「确定缺的」一次补完（不等回执）

0.1.38 修的是 glad 空指针。这一版不等真机回执，先把**对照官方序列能确定缺的**三项补上：

1. **`LoadDefaultDiskResources` 缺失（确定缺口）**。官方 `native.cpp:388` 在 `ApplyPerProgramSettings` 之后立刻调用：
   ```cpp
   system.GPU().Renderer().Rasterizer()->LoadDefaultDiskResources(stop_run, &LoadDiskCacheProgress);
   ```
   这一步才真正建内置着色器/默认纹理资源。不调用的话，第一帧绘制路径上才发现资源没有，表现是全黑或绘制中崩，极难归因。我们按 libretro 的写法传 `false, nullptr`（不开磁盘缓存时的最小形式），并加了进入/完成两条 stage。
2. **EGL context 线程交接（确定隐患）**。EGL 的 current 是「绑定线程」的，一个 context 同时只能在一个线程 current。之前：`nativeInit`（载入线程）建好 context 后一直 current 到返回、**从不 DoneCurrent**；而 `RunLoop` 跑在 Java 模拟线程上，`nativeRunFrame` 里**从没 MakeCurrent** 过。也就是说首帧开始所有 GL 调用（含 RequestScreenshot 的 glReadPixels）都在「无 current context」状态下执行 —— 这是必炸的坑，只是被前面更早的崩溃挡着还没暴露。
   修法：`nativeInit` 末尾（载入 + 磁盘资源都做完）`DoneCurrent()`；`nativeRunFrame` 首帧 `MakeCurrent()` 并置 `g_frame_ctx_current`；`nativeInit` 开头清标记（支持重载）。
3. **`RasterizerInterface` 头文件**加入 include（`LoadDefaultDiskResources`/`DiskResourceLoadCallback` 需要完整类型）。

**产物**：`dist\DualPane-0.1.39.apk`，49,169,048 字节，versionCode 39 / 0.1.39，MD5 FE84ECD63CD5D1E86445ACDCD53F47B4。

**真机复验看点**（按顺序，缺哪条就停在哪）：
- `GLAD 已加载：…/…`
- `Init: GPU 构造返回` → `Init: 完成`
- `Core: 开始载入 AM 标题表` → `Core: 开始 app_loader->Load` → `Core: app_loader->Load 返回 0`
- `GPU：默认磁盘资源加载完成`
- `GL：载入线程已释放 current` → `GL：跑帧线程已接管 current`

## 第 39 节：0.1.39 真机回执 —— 载入彻底打通，进到运行阶段，但画面全黑

**回执（`dualpane-crash_9.txt`，14:36:59 段）**：整条载入链路第一次走完：

```
Init: GPU 构造返回
Init: GPU 已建，服务齐备
Init: 完成
Core: 开始载入 AM 标题表
Core: AM 标题表已载入
Core: 开始 app_loader->Load（读 ExeFS/建进程）
Core: app_loader->Load 返回 0        ← 首次 Success
Load 返回状态 0
GPU：per-program 设置已应用
GPU：默认磁盘资源加载完成
GL：载入线程已释放 current（交还给跑帧线程）
GL：跑帧线程已接管 current
```

**载入问题到此结束**。`TranslateFilePath`、`glad`、`LoadDefaultDiskResources`、EGL 线程交接四处修完全部生效。

**新问题：黑屏，且 Java 侧报了一个 NPE**：

```
NullException: Bitmap.compress on null
  at MjpegServer.compress(MjpegServer.java:298)
```

`MjpegServer.encodeFrames` 里 `compress(c.frame(sid))` 直接吃了 null。根因是 `Emulator3DS.stepFrame()` 在 `nativeFrameCopy <= 0` 时返回 -1、位图还没被 `syncSize` 建出来，而推流线程已经按 `isReady()` 拿到 CoreSource 并开始取帧。这个 NPE 把 **frame-producer 线程一次性打死**（线程死了不会自动重启），副屏推流从此停摆 —— 顺带解释了「黑屏」里至少副屏那一路是完全没图像的。已在 Java 侧加 null 判空，取不到位图就跳过这一次，不吞异常。

**黑屏本身还没定死在哪一段**，因为它有四种完全不同的可能，日志里现在没有任何一项能区分：
1. CPU 根本没推进到帧边界（卡在某个等待上，比如 applet/服务同步）
2. CPU 在跑但游戏还没提交第一帧（开场还在读资源）
3. 出了帧但 `RequestScreenshot` 的请求没被 `SwapBuffers` 消费（截图路径问题）
4. 读回了像素但内容确实全黑（渲染管线没画东西）

**0.1.40 加的观测（专门为这四种可能设计）**
1. `gpu.cpp::VBlankCallback`：每次 VBlank 计数，第 1/2/3 帧与每 60 帧打 `GPU: VBlank 第 N 帧（截图仍待处理=是/否）`。**VBlank 是「时间在走、且真的在出帧」的唯一硬指标**。
2. `nativeRunFrame`：每帧计数，打 `帧 #N RunLoop=<状态码> 截图=成功/未完成 待处理=是/否 亮度=上屏avg/非黑% 下屏avg/非黑%`。
3. `RequestCapture` 增加 `g_cap_pending`：上一帧请求没被消费时不再重复申请（上游重复申请会直接忽略并刷 error）。
4. `CapBrightnessSummary()`：抽样统计两屏平均亮度与非黑像素占比 —— 区分「读回纯黑」「读回有内容」。
5. Java：`MjpegServer` 取帧加 null 判空。

**判读表（下一份回执直接对着看）**：
- 无 `GPU: VBlank` 行 → 情况 1，卡在 CPU/服务等待
- 有 VBlank、`待处理=是` 一直不变 → 情况 3，截图请求没被消费
- 有 VBlank、`截图=成功` 但亮度 `0/0%` → 情况 4 或 2（渲染没画/还没画）
- 有 VBlank、`截图=成功` 且亮度非零 → 画面其实有内容，问题在 Java 取帧/上屏

**产物**：`dist\DualPane-0.1.40.apk`，49,173,144 字节，versionCode 40 / 0.1.40，MD5 873C5BB3F184269541031B04152D22D0。

## 第 40 节：0.1.41 —— 黑屏取证升级（线程快照 + 上游内核日志落盘）

第 39 节判读的结论是「VBlank 只有 3 次/30 秒，几乎没有真实出帧」，但缺两样证据：
① 到底哪个线程卡在哪；② 内核自己有没有报「未知服务 / 未实现函数 / 同步超时」。
0.1.41 只补观测，不改渲染路径。

1) 线程快照（jni_3ds.cpp::ThreadDumpSummary）
   - 每 60 帧打一行 `线程：名字[状态@PC] ...`（最多 10 个）。
   - 状态取自 Kernel::ThreadStatus（注意命名空间是 Kernel 不是 Core）；PC 取 `thread->context.GetProgramCounter()`，
     仅对「运行/就绪」打，等待态打状态名（等IPC回包 / 等对象(任一) / 睡眠 / 等地址仲裁 …）。
   - 用途：游戏线程长期停在同一个 PC 且状态是「等对象」→ 它在等一个我们没实现或没被唤醒的内核对象，
     这跟「模拟时间不推进」是同一种病，且能直接指向具体服务。

2) 上游内核日志落盘
   - 之前 `Common::Log::Initialize()` 两个问题：不传文件名时落点变成目录本身；`Settings::values.log_filter` 没设，
     `Start()` 也没调 → 后端线程根本没跑，日志全丢。
   - 现在：`log_filter = "*:Warning"` → `Initialize("dualpane3ds_log.txt")` → `Start()`，
     文件在 `<存档目录>/log/dualpane3ds_log.txt`（Android 侧即 `files/saves/log/dualpane3ds_log.txt`）。
   - Java `exportCrashLog()` 增加一段「3DS 内核日志尾部」，用 `readTailFile(..., 400KB)` 只取尾部，
     避免文件很大时导出卡死。这是第一次能拿到「内核自己说的话」。

产物：`dist\DualPane-0.1.41.apk`，versionCode 41，49,177,240 字节，MD5 `63340CAB277E7A7A719132BBA1662FA5`。

## 第 41 节：0.1.41 回执判读 —— 三个观测各自的问题，以及 0.1.42 的修法

回执（dualpane-crash_11.txt，15:09 段）读出来的事实：

1) 线程快照全是「（无）」。这是**观测代码的问题**，不是结论。
   `Kernel::GetCurrentThreadManager()` 返回的是 `thread_managers[current_cpu->GetID()]`，
   而线程是按 CPU 核分开存的（`Process::Run` 按 exheader 的 ideal_processor 落到某个核）。
   从 JNI 线程里调它，大概率读到的是当前 CPU 那个空核。→ 0.1.42 改成遍历 core 0..N-1，
   输出 `核c(数量)：名字[状态@PC]`。

2) 时钟推进速率（这次没打，靠 VBlank 反推）：VBlank 计数从 1 到 900 用了约 12 分钟，
   即 ~1.3 次/秒，而正常应是 ~59.83 次/秒。同期截图只完成了十来次（每 50~90 秒一次），
   且每次亮度都是 `上屏0/0% 下屏0/0%`。两者合起来说明：**模拟时钟推进极慢，出的是纯黑帧**。
   → 0.1.42 每 60 帧直接打 `时钟：累计tick=…`，两次采样相减即可得到真实推进速率
   （正常 1 秒 ≈ 268,111,856 tick）。

3) 内核日志整段是「（空）」。根因找到了：`Common::Log::Initialize()` 在**那一刻**就按
   `Settings::values.log_filter` 解析过滤表，而我们的默认值是空串 → 所有类都被置为 Level::Count
   （全关）；Initialize 之后再改 Settings 完全没用。
   → 0.1.42 改为 Initialize 之后直接 `Common::Log::SetGlobalFilter(Filter(Level::Warning))`，
   并把 `FileUtil::GetUserPath(LogDir) + "dualpane3ds_log.txt"` 的真实路径打进阶段日志。
   Java 侧导出时同时尝试 `files/saves/log/` 与 `files/log/` 两个候选。

另外：这次打包出现一次异常（app-debug.apk 85MB、条目表却只有 49MB，疑似增量打包残留），
`gradle clean assembleDebug` 后恢复为 49,181,336 字节，已用 clean 产物交付。

产物：`dist\DualPane-0.1.42.apk`，versionCode 42，49,181,336 字节，MD5 `7C5046F1ECA1AAC3EBB6205566618B0C`。

## 第 42 节：0.1.42 回执判读 —— 跑是跑起来了，但只跑到 4% 速度；日志路径粘字

回执（dualpane-crash_12.txt，15:19～15:20 段，0.1.42）读出来的事实：

1) 线程快照这次有效了：核0 上 `app-main` 真实存在，状态在
   `运行@0028B89C → 等IPC回包 → 等HLE事件 → 睡眠` 之间循环，线程数从 3 涨到 15
   （`app-0012A788` 一排服务线程：等对象(任一) / 等地址仲裁）。
   → **内核在跑、服务在创建、游戏进程在启动**，不是「没线程 / 没执行」。

2) 时钟速率：15:19:49 `3,588,441,234` → 15:20:07 `3,770,355,953`，18 秒推进 181.9M tick
   ≈ **10.1M tick/秒，只有 3DS 实际速率（268.1M/s）的 3.8%**。VBlank 也相应只有 ~1 次/秒。
   → 黑屏的直接原因是「模拟时间几乎不往前走」，而不是「出帧了但画不出来」。

3) 截图在 #240 成功了一次，亮度 `上屏0/0% 下屏0/0%` —— 截图链路本身是通的，
   只是那一帧确实全黑（开机阶段本来就没有画面）。

4) 日志路径粘字根因：`FileUtil::SetUserPath(dir)` 的 dir 不带结尾斜杠时，
   上游 `GetUserPath(LogDir)` = user_path + "log/" 会拼成 `files/saveslog/`。
   回执里打出来的就是 `.../files/saveslog/dualpane3ds_log.txt`。
   → `ApplySaveDir` 现在强制补齐结尾斜杠，日志落到正常的 `files/saves/log/`。

## 第 43 节：0.1.43 —— 吞吐修复（每帧循环跑到凑够一帧的模拟时间）

结构性问题：之前 `nativeRunFrame` 每次只调**一次** `Sys().RunLoop()`。
单次最多推进 `MAX_SLICE_LENGTH ≈ 1,145,777` tick，60 次/秒的硬上限就是 ~68.8M tick/秒，
而 3DS 需要 268.1M/s → **哪怕每次跑满 slice，也只能到 25% 速度**；实测每次只推进 ~170k
（线程频繁进入等待），于是只剩 3.8%。
官方前端不是这么跑的：它在一个专用线程里死循环 RunLoop。

0.1.43 改成「一次 Java 帧调用内循环 RunLoop，直到累计推进够一帧模拟时间（4,481,136 tick）」：
- 上限 64 次迭代 + 25ms 墙钟，慢机上不会把一帧拖成长卡顿；
- GL context 归属不变（仍在跑帧线程 current），不引入跨线程 GL；
- 每帧日志增加 `迭代=`，可直接看出每帧实际调了几次 RunLoop。

预期：每帧推进 ≈1 个模拟帧，模拟速度回到接近 100%（受机器性能上限），
VBlank 恢复到 ~60 次/秒，开机阶段能真正走完并出画面。

产物：`dist\DualPane-0.1.43.apk`，versionCode 43，49,181,336 字节，MD5 `BF8906EDF9BA8F21D3A231D272325CD4`。

## 第 44 节：0.1.43 回执判读 —— 速度从 3.8% 修到 ~98%，黑屏仍在；下一层是「GPU 有没有收到东西」

回执（dualpane-crash_13.txt，15:29:25～15:29:35 段，0.1.43）：

1) 吞吐修复生效：`迭代=14/17/41/43`（每 Java 帧内调 14~43 次 RunLoop）。
   时钟：15:29:26 `4,308,377,758` → 15:29:35 `6,676,063,434`，9 秒推进 2,367.7M tick
   ≈ **263M tick/秒，约 98% 全速**（0.1.42 是 10.1M/s = 3.8%）。VBlank 也从 ~1 次/秒回到 ~40 次/秒。
2) 但所有截图依旧 `上屏0/0% 下屏0/0%`。也就是说：**模拟在跑、在出帧、帧读得回来，但画面内容全黑。**

结论：黑屏已经和「速度」无关了。下一层要分清两种完全不同的病因：
A. 游戏根本没往 GPU 提交东西（还卡在开机/服务）→ 修服务或启动流程；
B. 提交了、也执行了绘制，但结果黑 → 修渲染管线（FBO / 纹理缓存 / 着色器 / 屏幕合成）。

0.1.44 的探针（只加计数，不改逻辑）：
- `dphook::gpu_exec / gpu_submit / gpu_fill / gpu_dt / gpu_texcopy / gpu_draw`
  分别统计 GSP 命令、SubmitCmdList、MemoryFill、DisplayTransfer、TextureCopy 和
  `RasterizerOpenGL::Draw` 实际执行次数；
- 每 60 帧打一行 `GPU流量：命令= 提交= 填充= 显示传输= 纹理复制= 绘制=`。
判读：命令/提交为 0 → A 类；命令与绘制都在涨但画面黑 → B 类。

坑：计数器一开始写在 jni_3ds.cpp 的匿名 namespace 里，静态库引用链接不到（`undefined symbol`），
必须定义在匿名 ns 之外。

产物：`dist\DualPane-0.1.44.apk`，versionCode 44，49,181,336 字节，MD5 `89955CCABC9DDE6AEDD9038B6ED015A3`。

## 第 45 节：0.1.44 回执判读 —— B 类确诊（游戏在画，输出还是黑）

回执（dualpane-crash.txt，15:44:13～15:44:42，0.1.44）关键行：

- `GPU流量：命令=8 提交=1 填充=0 显示传输=1 绘制=0`（最初两秒，开机末尾）
- 之后 30 秒内稳定增长到：`命令=15000 提交=4499 填充=2998 显示传输=2999 绘制=50838`
- 每帧大约：SubmitCmdList 10、MemoryFill 1、DisplayTransfer 1、绘制 31 次。
- 截图几乎每帧成功，亮度仍全部 `上屏0/0% 下屏0/0%`。

结论：**A 类排除。** 游戏在正常提交 PICA 命令、每帧 31 次绘制、每帧一次清屏 + 一次显示传输，
GPU 后端全部照单执行，但最终合成出来是纯黑。也就是说问题在渲染管线本身（源纹理内容 or 合成），
不在输入。

同时内核日志终于有了内容（0.1.42 那条 SetGlobalFilter 修对了），当前只有符合预期的告警：
`Unknown IPv4 ""`、`sysdata/00010017/config 不存在`、`NWM_UDS Network isn't initalized`、
`DecryptClCertA NormalKey 0x0D missing`、一堆 SRV/NDM STUBBED。没有 GLSL 编译失败、没有未知服务报错
—— 这进一步佐证：不是「服务缺一半」，而是渲染输出。

## 第 46 节：0.1.45 —— 读源纹理，把「源黑」和「合成错」分开

合成路径（renderer_opengl.cpp）：`PrepareRendertarget` → 每块屏 `LoadFBToScreenInfo`
（走 `rasterizer.AccelerateDisplay`，把 PICA framebuffer 的 GPU 纹理直接当 display_texture）
→ `DrawScreens` → 截图 FBO。

所以黑屏只有两种：
A) 源纹理（screen_infos[i].display_texture）本来就黑 → PICA 着色/纹理缓存写不出正确颜色；
B) 源纹理有内容，但 DrawScreens 合成/布局错 → 合成层问题。

0.1.45 在 `RenderScreenshot` 收尾处加探针 `ProbeTextureBrightness()`：
把每块屏的 display_texture 挂到临时 FBO 上 `glReadPixels` 整块读回，稀疏抽样统计
「均值（0~765）/ 非黑像素占比」，每 60 次截图打一行 `源纹理：上屏 tex=… WxH (均值=/非黑=%) 下屏 …`。
判读：源纹理非黑 → B 类，去查 DrawScreens/布局；源纹理黑 → A 类，去查 PICA 颜色写入
（framebuffer_config 地址、纹理缓存写入、颜色掩码/混合）。

产物：`dist\DualPane-0.1.45.apk`，versionCode 45，49,181,336 字节，MD5 `EBAAD36EEFBCEE0713BEB795C3E4C312`。

## 第 47 节：0.1.45 回执判读 —— 源纹理有画面，黑在「读回」这一步

回执（dualpane-crash_1.txt，15:50:58～15:51:10，0.1.45）关键行：

```
源纹理：上屏 tex=39 240x400(均值=361/765 非黑=95%) 下屏 tex=39 240x400(均值=361/765 非黑=95%)
帧 #660 RunLoop=0 迭代=43 截图=成功 待处理=否 亮度=上屏0/0% 下屏0/0%
```

- 源纹理（DrawScreens 用的 display_texture）**均值 361/765、非黑像素 95%** → 画面明明在那儿；
- 同一个时刻的合成截图 **均值 0、非黑 0%**。

**根因**（`renderer_opengl.cpp::RenderScreenshot`）：
`glReadPixels(..., GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV, ...)` —— 这两个都是桌面 GL 的枚举，
GLES3 上非法。驱动会置 `GL_INVALID_OPERATION` 且**一个字节都不写**，于是
`settings.screenshot_bits` 保持全 0。

更要命的是我们自己的架构：EmuWindow 的 `SwapBuffers()` 是空实现，**用户看到的那块屏幕本来就只由
这条读回路径供应**（`nativeFrameCopy` 从 `g_cap` 拷进 Bitmap）。所以读回一废，画面就永远是黑，
跟渲染有没有成功完全无关 —— 这也解释了为什么「源纹理有内容、日志里截图=成功」却全黑。

0.1.46 修复：
- `glReadPixels` 改 `GL_RGBA` + `GL_UNSIGNED_BYTE`（GLES/桌面通吃）；
- `nativeFrameCopy` 的通道处理按 RGBA 重新对齐（GL 的 R,G,B,A → Bitmap ARGB_8888 的 B,G,R,A，一次 R/B 交换）；
- `CapBrightnessSummary` 不受影响（它只做三通道求和）。

副产品：源纹理上下两块屏 `tex=` 相同、数值相同，说明 `AccelerateDisplay` 对两块屏返回了同一个 surface。
这是下一步要盯着看的地方（等画面出来后再判断是否真的有双屏错位），现在先不动。

产物：`dist\DualPane-0.1.46.apk`，versionCode 46，49,181,336 字节，MD5 `470AFC6A270E30CFDCD11424DA6C8BC2`。

## 第 48 节：画面出来了 —— 黑屏四层全部拆完

0.1.46 上机后画面出现（游戏开场画面 + 对话框）。黑屏问题到此闭环，链条是：
1. 载入链路（0.1.27～0.1.39）；
2. 模拟时钟推进速率（0.1.43，3.8% → 98%）；
3. GLES 非法读回枚举导致「渲染成功但输出全 0」（0.1.46）。
三个坑任意一个存在都会表现为「全黑」，所以之前每一版看起来都像没进展。

## 第 49 节：0.1.47 —— 纵向 framebuffer 要转 90°，音频缓冲加厚

用户回执：画面出来了，但 ① 显示方向不对 ② 字体像乱码 ③ 声音卡顿。

1) 方向/乱码其实是同一个原因：游戏把 framebuffer 配成了 **240x400（纵向）**（0.1.45 探针打出的
   `上屏 tex=39 240x400` 就是证据）。上游 `DrawScreens` 只按窗口横竖（`layout.is_rotated`）决定
   要不要转，源纹理是纵向的时候没人管 → 240x400 被硬塞进 400x240 的横向区域，
   横向压扁 + 文字变竖排挤在一起，看起来就是「乱码」。
   修法：新增 `PickOrientation(layout_rotated, source_portrait)`，
   **只要源纹理高>宽就按 Portrait 旋转 90° 画**（`Portrait` 分支会交换 texcoord 并 swap w/h）。
   注意：旋转方向用了上游的 Portrait（逆时针）。若上机后是「头朝下」，改用 PortraitFlipped。

2) 声音卡顿：模拟是「一帧一帧往前推」，音频成块冒出来，供给天然有抖动；
   AudioOut 原来按 `max(minBuf, FRAMES*16)` 配硬件缓冲太薄，某帧跑 25ms 就断供 → 咔咔声。
   改：FRAMES 1024→512（块更小更连续），硬件缓冲提到 ~120ms 吸收抖动。

3) 副屏推流此前一直被 60 帧一次的整屏 `glReadPixels` 拖着走（1440x480≈2.7MB/帧），
   这是帧率抖动的一个来源，先记录，后面按「副屏推流超采样/降频」单独处理。

产物：`dist\DualPane-0.1.47.apk`，versionCode 47，49,181,336 字节，MD5 `B0C7C1CD6415D7481DE31985958C012E`。

## 第 50 节：0.1.48 —— 内置 ACG 共用字库（修「文字变问号」）

用户回执：旋转之后文字不再是竖排糊，但变成了「?」，并指出实机上同一游戏也是这样，
装了 ACG 字库才正常。这个判断是对的：3DS 的汉字不是贴图字模，是游戏向系统要
「共用字库」（APT:GetSharedFont）现画。字库缺字 → 落到 '?'。

核心代码里的取字库顺序（apt.cpp:211-294）：
1. `LoadSharedFont()` —— 从 NAND 标题 `0x0004009B00014002` 打开 RomFS，
   按 CFG 区域挑文件（中国区 = `cbf_zh-Hans-CN.bcfnt.lz`），LZ11 解压写进共享内存 0x80 之后，
   头部 0x80 写 status=2/region/decompressed_size，并把 0x83 的 'T' 改成 'U'（CFNT→CFNU）。
2. `LoadLegacySharedFont()` —— 退化路径：读 `<user>/sysdata/shared_font.bin`，
   格式 = 0x80 头 + 解压后的 CFNU 字体。

我们 NAND 是空的，第 1 条永远失败，所以走第 2 条。做法：
- 字库来源 `https://github.com/dnasdw/SharedFontTool` 的 `romfs/font/cn/cbf_zh-Hans-CN.bcfnt`
  （就是社区那份 ACG 简体中文字库，2,937,484 字节，magic=CFNT）。
- 转成模拟器要的格式：128 字节头（status=2, region=2=CHN, decompressed_size=2937484）
  + 字体本体且第 4 字节 'T'→'U'，产物 2,937,612 字节，MD5 `660CF999C3418ECA7D9CC75233D6A965`，
  放 `app/src/main/assets/font/shared_font.bin`。
- `MainActivity.installSharedFont()`：启动时铺到 `<外部私有目录>/saves/sysdata/shared_font.bin`，
  用 `.fontver` 记版本（当前 `acg-cn-1`），换字库只改常量即可重铺；先写 .tmp 再 rename，避免半截文件。
- 共享内存容量 0x332000 = 3,354,624 字节，与实机同尺寸；2.94MB 装得下。
  顺手在 LuaLegacy 里加了尺寸上限判断，超过容量就拒绝（否则 ReadBytes 会越界写），
  这是原来上游代码没有的隐患。

诊断（本版关键自证）：内核日志（Warning 以上）新增三行——
- `DualPane: 游戏请求 APT:GetSharedFont（首次），开始找字库`
- `DualPane: 共用字库命中 NAND 标题 0x0004009B00014002` 或
- `DualPane: 共用字库已载入（2937612 字节，上限 3354624）`

判读：如果回执里**没有**「游戏请求 GetSharedFont」这行，说明这个游戏压根不用系统字库，
「?」另有原因（游戏自带字模缺字/文本编码），方向要改；如果有这行且载入成功但仍出「?」，
那才是字形索引/编码问题。

产物：`dist\DualPane-0.1.48.apk`，versionCode 48，50,580,673 字节，
MD5 `AEFD8373A4806BC292C4E1EBF1CB31FB`（assets/font/shared_font.bin 压缩后 1,395,111 字节）。

版权备注：字库本体源自任天堂字体，SharedFontTool 仓库是 MIT 但只覆盖工具代码。
内置 = 随 APK 分发字体，自己测试没问题，公开开源发布建议改成「用户导入」或构建开关。

## 第 51 节：0.1.49 —— 旋转方向搞反了：上游 Portrait 是给竖屏窗口写的，塞横向框会镜像

0.1.48 上机后：字库起作用了（部分文字出中文），但画面「还是竖屏布局、两个屏幕的长宽搞反、变形」。
这个现象说明上一版的旋转**方向/映射**不对，不是没转。

根因：`DrawSingleScreen` 里上游 `Portrait` 分支的 texcoord 是这么铺的
（TL←(bottom,right)、TR←(top,right)、BL←(bottom,left)、BR←(top,left)），横纵两个轴同时反向，
映射行列式是 -1——**它是镜像，不是旋转**。它能对上是因为配套的是「竖屏窗口矩形」
（此时矩形自身的 w/h 也被 swap）。我们把它塞进 400x240 的横向矩形，就变成
「转了 90° 又左右翻了一次」：文字继续保持竖排（看起来像没转），画面还横向错位/压扁。

实测对照：`Landscape` 分支里屏幕 x ↔ 纹理 v 轴、屏幕 y ↔ 纹理 u 轴（3DS framebuffer 存储本身是
转过的）。所以真旋转必须把这两条轴对调回来：
- Rotate90CW：TL←(bottom,left)、TR←(top,left)、BL←(bottom,right)、BR←(top,right)
- Rotate90CCW：TL←(top,right)、TR←(bottom,right)、BL←(top,left)、BR←(bottom,left)
两者差 180°，到底哪个对取决于游戏的 framebuffer 旋转约定，靠推理容易再绕一圈，
所以做成**运行时开关**：主界面「旋转」按钮循环 自动 / 顺时针 / 逆时针 / 不转，点了立刻生效，
不用重载 ROM（每帧从 `dphook::screen_rotate` 原子变量读一次）。默认「自动」= 纵向源走逆时针。

改动清单：
- `core/frontend/framebuffer_layout.h`：DisplayOrientation 增加 `Rotate90CW` / `Rotate90CCW`
- `renderer_opengl.cpp`：`PickOrientation` 改成按 `screen_rotate` 选；两个新分支的 texcoord；纵向源不再走 Portrait
- `dualpane_stage.h` / `jni_3ds.cpp`：`dphook::screen_rotate`（原子，默认 3=自动）+ `nativeSetScreenRotate`
- `Emulator3DS.java`：`setScreenRotate/screenRotate` + native 声明，loadRom 时也同步一次
- `MainActivity.java`：第三颗按钮「旋转：…」，`dp_pref.rot3ds` 持久化，启动恢复

产物：`dist\DualPane-0.1.49.apk`，versionCode 49，50,580,673 字节，
MD5 `3EC51289A06A4F8DA123C6769A9B8126`。

下一步判读：四个方向里只有一个是正的（画面里的人物应站直、文字横排）。
选对之后把 `screen_rotate` 的默认值改成那个，按钮留着当兜底。

---

## 52. 0.1.51：主界面「主页 + 设置」两层 + 推流信息页 + 3DS 摇杆

### 52.1 为什么改结构

旧主界面是「11 颗按钮平铺 + 右栏二维码」，两件事都不成立：

1. 没有「打开就是游戏」的路径——开机先要在一堆按钮里找「打开游戏画面」；
2. 二维码和网址被塞在右栏，扫码扫得到但看不到 IP，电视端想手输地址无处可敲。

改成两层：**主页**（双屏预览 + 4 个入口）与**设置页**（把原按钮按用途分组）。
用 `FrameLayout` 叠两页、靠可见性切换，没有引入 Fragment，也不用改生命周期。

### 52.2 主页

- 标题 `DualPane` + 一行 ROM 状态（`refreshRomText()` 同步刷新）
- 双屏预览：两个灰框按 400x240 / 320x240 的原宽高比画出来，上下摆放（和真机一致），
  载入后主屏槽位显示内核名；这是后续 `LayoutSpec` 可调布局的着陆点，本期只是把
  「两块屏是两块屏」画出来，不可拖拽
- 4 个入口：**开始游戏** / **游戏库** / **设置** / **日志**
- 底部状态行（原 `status`）：内核、网址、帧数、在线副屏、触摸、按键位图

### 52.3 设置页（原 11 颗按钮的去向）

| 分组 | 原有按钮 |
|---|---|
| 游戏与存储 | 选 ROM 文件 / 选 ROM 目录 / 从目录选择 / 重载 ROM / 自动载入 / 打开游戏画面 / 副机模式 |
| 视频 | 3DS 画质 / 抗锯齿 / 旋转 |
| 高级：密钥与种子库 | 导入密钥 / 导入种子库 |
| 诊断与日志 | 导出崩溃记录 / 设备诊断 |
| 副屏与推流 | （新增）二维码 / 网址 / 端口 / 在线设备 |

说明：本期只做「重新分组 + 层级」，按钮功能一行没动，`autoLoadBtn/qualityBtn/aaBtn/rotBtn`
仍是原来的引用，文案刷新逻辑不变。真正表单化（滑杆、开关、下拉）排在 P1。

### 52.4 副屏与推流页的三件事

- 网址用**真实网卡地址**：`localIp()` 遍历 `NetworkInterface`，只要 `isUp()` 且非回环、
  IPv4、非 127.x，`wlan*` 优先返回；一个都没有就显示「未连 WiFi」。绝不再显示 0.0.0.0，
  否则电视手输必然连不上。
- 二维码由现有 `makeQr()` 生成（zxing，360px 位图），只在网址变化时重画一次
  （`qrFor` 去重），避免每 500ms 重建位图。
- 在线设备数取 `server.clientCount()`，进设置页时刷新一次；`refreshStreamInfo()`
  在 `showSettings()` 里调，二维码失败不会崩，只会把提示文字改成失败原因。

端口仍是 `MjpegServer.PORT = 8080`（`public static final`），本期只显示不可改；
可改端口要等 P1 把它从常量改成字段（改字段会牵动 `MjpegServer` 建 socket 的位置）。

### 52.5 3DS CirclePad 摇杆

- `EmulatorActivity.StickView`：自绘底盘（圆 + 十字线 + 摇杆帽），`onSizeChanged` 定圆心与半径，
  `onTouchEvent` 把触摸点归一化到 [-1,1] 后调 `setCirclePad(dx/max, -dy/max)`——
  屏幕 y 向下、内核 y 向上，所以 y 取负；松手回中。
- 只有 `core instanceof Emulator3DS` 才创建，NDS 不显示。
- 位置：左下，104dp，`margin bottom=96dp` 避开底部软键；`onPause` 调 `reset()`，
  避免退到后台时内核里留着一个按住的摇杆。
- 死区与低通滤波沿用 `StickTuning`（和网页端共用同一套参数），摇杆本身不做滤波，
  避免两层滤波叠加导致手感发黏。

### 52.6 「?」还没结案

0.1.48 的字库链路是：`assets/font/shared_font.bin`（128 字节头 + CFNU 本体，2,937,612 字节）
→ `MainActivity.installSharedFont()` 铺到 `saves/sysdata/shared_font.bin` → 内核
`LoadLegacySharedFont()` 读它。代码上是通的（`apt.cpp` 里 `GetSharedFont()` 首次调用会先
`LoadSharedFont()` 走 NAND，失败才走 legacy）。

但「图形上是问号」有两种完全不同的原因，靠看画面分不出来：

1. 字库没载入 → 内核日志里不会有 `游戏请求 APT:GetSharedFont`；
2. 载入了，但游戏根本不用系统字库（自带字模缺字）→ 日志有那三行，问号照旧。

所以 0.1.51 不改字库，改成**让你能一眼判读**：主页「日志」按钮（原「导出崩溃记录」）导出的
包里带内核日志尾部，搜 `DualPane:` 就能看到
`游戏请求 APT:GetSharedFont（首次）` / `命中 NAND 标题 0x0004009B00014002` /
`共用字库已载入（2937612 字节，上限 3354624）` 三行。三行都在 → 是第 2 类，得换方向
（去看该游戏 romfs 里自带的字模）；只有第一行、没有第三行 → 是第 1 类，继续查落盘路径。

### 52.7 产物

`dist\DualPane-0.1.51.apk`，versionCode 51，50,663,243 字节，MD5 `CA983CF4B395A9EB85A60078728CC817`。
本次只改 Java（`MainActivity.java`、`EmulatorActivity.java`），`.so` 沿用 0.1.50 的产物，
未重新编 native。

---

## 53. 0.1.52：「?」根因（字库顺序）+ 方向改成右转 90°

这两条都不是猜出来的，是 0.1.51 的日志回执直接给出来的。

### 53.1 「?」的真因：内置字库被「内存替代字库」抢先

回执里的内核日志（`dualpane3ds_log.txt` 尾部）逐行是：

```
[1.920830] Service.APT <Warning> apt.cpp:GetSharedFont:314: DualPane: 游戏请求 APT:GetSharedFont（首次），开始找字库
[1.921220] Service.FS  <Warning> archive_ncch.cpp:OpenFile:190: Shared Font file missing. Loading open source replacement from memory
[1.930846] Service.APT <Warning> apt.cpp:GetSharedFont:317: DualPane: 共用字库命中 NAND 标题 0x0004009B00014002
```

三段连起来读就明白了：游戏**确实**请求了共用字库；`LoadSharedFont()` 打开 NAND 标题时因为
没有真实字库文件，`archive_ncch.cpp` 从**内存里塞了一份上游的开源替代字库**
（`SHARED_FONT_DATA`）；`LoadSharedFont()` 于是返回成功。我们的 `shared_font.bin`
走的是 `LoadLegacySharedFont()`，只有在前一步失败时才会被调用——所以它永远轮不到，
2937612 字节躺在那儿一点没用上。那份内存替代字库没有整套汉字字形，画出来就是「?」。

**结论：不是落盘失败，不是文件损坏，是顺序错了。**

修法（`apt.cpp::APTInterface::GetSharedFont`，只改调用顺序）：

```
if (LoadLegacySharedFont())        // 先读内置简体字库
else if (LoadSharedFont())         // 再走 NAND/内存替代
else -> ErrorSystemFiles
```

新日志里会看到 `DualPane: 共用字库用内置文件（非内存替代字库）`；
若还看到 `命中 NAND 标题`，那说明内置文件没铺上（回去查 `font: 内置字库已铺` 那行）。

> 顺带记一笔：`archive_ncch.cpp` 里对 CHN/KOR/TWN 三个标题还会打一条
> `<Error> CHN/KOR/TWN shared font file missing ... text will not display properly`——
> 上游自己就知道这份替代字库撑不起中日韩字形。

### 53.2 方向：auto 从 CCW 改成 CW

0.1.51 截图（2400x1080）里两屏内容整体 180° 倒立：标题徽章上的字全是朝下的，
下屏的日期列也是反的。CW 与 CCW 的 texcoord 在 (u,v) 两轴上同时相反，
正好差 180°，所以把 `PickOrientation()` 的 `default`（3=自动）从 `Rotate90CCW`
改成 `Rotate90CW` 就正过来了。按钮四档保留，真机上若某个方向仍不对可以手切。

布局本身没动：`Landscape` 里上屏在左、下屏在右，已经就是「并排」。

### 53.3 一个之前被我误判的点（纠正）

0.1.45 起日志里「上屏 tex=N … 下屏 tex=N」两行数值总是一样，我曾据此怀疑
「两块屏共用同一个 surface」。查代码：那段探针循环的是 `screen_infos[0]` 和
`screen_infos[1]`——0 和 1 是上屏的**左眼/右眼**（3D 的两路），下屏是 `screen_infos[2]`，
探针根本没读它。所以「同 surface」是探针标签写错造成的错觉，不是渲染 bug。
以后要看下屏应改读 `screen_infos[2]`。

### 53.4 产物

`dist\DualPane-0.1.52.apk`，versionCode 52，50,584,769 字节，
MD5 `E4D440CAFB843865D561C4C5F52D3498`。本次重编了 native（`apt.cpp`、`renderer_opengl.cpp`），
`libdualpane3ds.so` 36,147,936 字节，APK 内已核对为该新产物（未压缩存储）。

---

## 54. 0.1.53：主页预览接上真画面（最后一帧）

主页那两个灰框原来只是占位条。现在接上了「上一次退出游戏画面时的最后一帧」：

- `EmulatorActivity.onPause` → `saveLastFrame(core)`：用 `CoreSource.snapshot(topSid/bottomSid)`
  各拿一张，**立刻 `copy()`**（注释写明内核会原地改同一张 Bitmap，直接异步写盘会写出半张新半张旧），
  再在 `preview-save` 线程里各写一张 PNG 到 `files/preview/top.png` / `bottom.png`。
  失败全部吞掉——存预览绝不该影响退出。
- `MainActivity.buildHomePage` 的预览槽从 TextView 换成 FrameLayout（ImageView + 左下角小字），
  比例仍是 400×240 / 320×240；`loadLastPreview()` 读两张 PNG，`onCreate` 与 `onResume` 各调一次
  （从游戏画面退回来立刻换成刚玩过的画）。
- 没有文件就保持灰框，不弹错、不崩——首次安装就是这种情况。

局限（明确写下来）：这是**静止图**，不跟随布局变化，也不会在主页停留时更新。
真正的活动预览要等 `LayoutSpec` 把「帧来源」和「布局」解耦后再做（排 P1 尾，0.1.55~0.1.56），
届时主页预览、布局设置、副屏推流共用同一条帧链路。

产物：`dist\DualPane-0.1.53.apk`，versionCode 53，50,584,769 字节，
MD5 `192257F3DEE6F19BB12C267BAA50AC46`。只改 Java，`.so` 沿用 0.1.52。

---

## 55. 0.1.54：游戏库页（P1 第一项）

主页原来那颗「游戏库」是弹一个系统对话框（`AlertDialog.setItems`），只能记住名字，别的什么都看不到。
现在做成第三层页面，和主页 / 设置并列：

- 列表一行一个 ROM：`文件名` + `3DS/NDS · 大小 · 直接运行（不进 NAND）`；
  上次载入的那个前面带 `▶`，描边换成绿色，一眼能找到。
- 点一下 = 存下 URI 并载入，然后回主页（预览会跟着换成这局的最后一帧）。
- 长按 = 详情：文件、大小、内核（Azahar / melonDS）、运行方式、存档位置、
  以及**「更新包 / DLC 暂未接入（排 P1.5）」**——这句必须写在明面上，
  不然「我装过更新包怎么没生效」会变成一个假 bug。
- 顶部：目录状态（找到几个 ROM）、换目录、刷新、返回。
- 主页「开始游戏」改成 `startGame()`：选过 ROM 直接进游戏画面，没选过就先跳到游戏库。

技术细节：
- 目录仍然靠 SAF（`DocumentsContract` + `RomStore.listRoms`，只扫一层、不递归），
  `大小` 取 `COLUMN_SIZE`，拿不到显示「大小未知」。
- 列表在主线程重建。目录里 ROM 数量正常是几十个，可接受；真到几百个再挪到后台线程。
- 「换目录」直接复用设置页的 `pickRomTree`，选完 `showLibrary()`，不再弹旧对话框。

产物：`dist\DualPane-0.1.54.apk`，versionCode 54，50,588,865 字节，
MD5 `B01C3BD83A415336A3EA4DDC9558D34F`。只改 Java，`.so` 沿用 0.1.52。

---

## 56. 0.1.55：LayoutSpec 落地（主机侧摆放 + 副屏自动切）

P1 第二项。之前「双屏怎么摆」是写死在 `EmulatorActivity.onCreate` 里的
（`LinearLayout.HORIZONTAL` + 两个 weight 1 的 ScreenView），主页预览只是示意条，
两边各说各话。现在抽成 `LayoutSpec` 一处定义，三处（游戏画面 / 主页预览 / 设置页文案）都读它。

### 56.1 数据

`LayoutSpec.java`（新增）：`mode`（左右 / 上下 / 仅下屏 / 仅上屏）、`fitHeight`、`autoOnRemote`，
存 `dp_pref`（`layoutMode` / `layoutFitHeight` / `layoutAutoOnRemote`）。
`effectiveMode(clients)` 是唯一入口：`autoOnRemote && clients>0` 时强制落成「仅下屏」，
这样「接上电视就把上屏投出去」是默认行为，不用每次手点。

### 56.2 游戏画面

`EmulatorActivity.applyLayout(force)`：

- 上下 → `screensBox` 竖排；左右 → 横排；仅下屏 → 上屏 `GONE` 且 weight 0；仅上屏 → 反过来。
- `ScreenView.setFitHeight()`：单屏模式按**高度**铺满（`s = sy`），
  若算出来比视口宽再退回 `sx`；这就是「保持比例、高度铺满、左右留黑边」的做法。
  黑边空着不动（后面 P1 尾要把虚拟按键搬进去，现在按键仍浮在底部条上）。
- 副屏状态每 60 帧查一次（`MjpegServer.current().clientCount()`），
  连上/断开就地切；设置页改了布局，进游戏后一秒内也会自动跟上（`applyLayout(false)` 里重读 `LayoutSpec`）。
- 底部提示行加 `布局:左右/上下/仅下屏/仅上屏`，一眼能看出当前生效的是哪种。

### 56.3 主页预览

预览区跟着 `mode` 变：左右时横着并排（两块槽各占半宽，按 4:3/16:9 算高），
上下时竖着堆叠，仅下屏/仅上屏时只显示对应那块。尺寸计算抽成 `sizePreviewSlot()`，
横排按半宽、竖排按可用宽，不再只按宽度算。

### 56.4 设置页

新增「界面布局」分组三颗按钮：`布局：左右/上下/仅下屏/仅上屏`（循环）、`铺满高度：开/关`、
`副屏自动切：开/关`。文案由 `applyHomeLayout()` 统一回填，点了立刻改主页预览。

### 56.5 已知局限（写清楚）

- 「有没有副屏」只认 `MjpegServer.clientCount()`，也就是 HTTP/MJPEG 网页端；
  WebRTC 那条通路是否计入没验证，若电视走 RTC 可能不会触发自动切。
- 自动切只看连接数 > 0，不区分「连的是电视还是手机浏览器」，也不做防抖；
  断线后要等下一次 60 帧检查才切回来。
- 主机的黑边还没放按键（按键仍在底部横条上），这是 P1 尾的事。
- 副屏仍在收**合成好的整幅画布**，没有按 `mode` 只发上屏——单屏流也是 P1 尾。

产物：`dist\DualPane-0.1.55.apk`，versionCode 55，50,592,961 字节，
MD5 `0DC91C2BE603A07097F4BF14B1181FB2`。只改 Java，`.so` 沿用 0.1.52。

## 57. 0.1.57：单视口（把三份尺寸合成一份）

### 57.1 动机

0.1.56 之前「尺寸」有三份各算各的：内核纹理（游戏给）、`CaptureLayout()`（写死 720×240）、
`nativeFrameCopy`（写死 400f/320f 切片偏移）、Java `ScreenView`（又按 `LayoutSpec` 摆一遍，
还对纵向位图额外转 90°）。三处任一处对不上就是「竖屏 + 镜像」。本版把三处收敛成一份。

### 57.2 一份几何：ComputeCanvas

- `RendererBase` 新增虚函数 `QueryScreenSourceSize(sid, w, h)`，默认给 400×240 / 320×240；
  `RendererOpenGL` 复写为读 `screen_infos[0]`（上屏）/ `screen_infos[2]`（下屏）的真实纹理尺寸。
- `jni_3ds.cpp` 新增 `ScreenGeom` / `CanvasGeom` + `ComputeCanvas()`：
  - 源尺寸 → 内部倍率 f → 若需转 90° 则交换宽高 → 得到 dst 尺寸；
  - 两块屏并排：上屏 x=0、下屏 x=上屏宽，各自垂直居中；画布 = 两块宽之和 × 最大高。
- `CaptureLayout()`、`nativeFrameCopy`（切片偏移 x_off/y_off/total_w 全部来自几何）、
  `nativeScreenDims`、`CapBrightnessSummary` 全部改读 `ComputeCanvas()`，不再出现 400/320 字面量。

### 57.3 旋转判定统一

`PickOrientation()` 重写成与 `ComputeCanvas` 完全同一规则：
- 0 不转 → Landscape（原样铺，纵向源就保持躺倒）
- 1 顺时针 / 2 逆时针 → 不管源横竖都转（与 geometry 交换宽高一致）
- 3 自动 → 只有纵向源（240×400）转顺时针，横向源原样
顺带修掉老问题：横向源在 `is_rotated=false` 时上游默认给 Portrait，现在给 Landscape。

### 57.4 Java 不再猜方向

- `ScreenView.portraitSource()` 删除；`destRect()` 直接用位图宽高；`onDraw` 只做一次 `drawBitmap`。
  （原来「内核已转正 + Java 再转 90°」会二次旋转，这本身就是一档潜在错误。）
- 底部提示行改成显示内核自检行 `nativeGeometry()`：
  `上屏240×400→400×240@0,0 下屏320×240→320×240@400,0 画布720×240 旋转自动 镜像关`，
  每秒刷新一次。以后方向问题不用猜，看这一行就知道内核认为它画的是什么。

### 57.5 产物

`dist\DualPane-0.1.57.apk`，versionCode 57，50,592,961 字节，
MD5 `BBC2801F694702F866DC4E2A9091A2D8`。native 重编（新增 `QueryScreenSourceSize` 虚函数，
video_core/core 全量重链）。

### 57.6 未做（下一步）

- canonical present pass（每屏先转正进自己的 FBO）还没做，当前仍是一次抓帧合成。
- 黑边虚拟按键、副屏单屏流、去每帧 `glReadPixels` 都还在后面。
- 真机复验项：geometry 行是否与肉眼所见一致；8 组合中哪一组字正。

## 58. 0.1.58：自动档不再转屏（纵向源按纵向呈现）

### 58.1 真机证据

0.1.57 截图的自检行：`上屏240×400→800×480@0,0 下屏240×320→640×480@800,0 画布1440×480 旋转自动`。
说明几何已经统一（源识别为纵向、按倍率算、并排偏移全对），但画面里的字是**躺着的**：
这说明 240×400 源里的画面本身是正立的，把它转 90° 塞进 800×480 横框，字必然侧躺。
所以「转成横屏」不是修 bug，是把竖构图硬扭进横框。

### 58.2 改法

- `ComputeCanvas()`：`rotate90 = (rotate == 1 || rotate == 2)`，
  **自动档（3）与不转（0）都保持源方向**；只有用户显式点顺/逆时针才交换宽高。
- 布局：纵向屏（`dst_h > dst_w`）在画布里**上下串**（上屏在上、下屏在下，水平居中），
  横向屏仍左右并排。`nativeFrameCopy` 的 y 偏移本来就是从几何取的，无需再改。
- `PickOrientation()`：自动/不转 → Landscape（原样铺），只有 1/2 才走 Rotate90。
- Java `applyLayout()`：`MODE_SIDE` 且上屏位图是纵向时自动改 `MODE_STACK`，
  避免两块竖屏并排被挤成两根窄柱；`ScreenView.isPortrait()` 供此判断。

### 58.3 产物

`dist\DualPane-0.1.58.apk`，versionCode 58，50,592,961 字节，
MD5 `6B9DC316BA6F2583E84A2B029B8C8BBE`。

### 58.4 待验

- 自检行应变成 `上屏240×400→480×800@0,0 下屏240×320→480×640@0,800 画布480×1440 旋转自动`；
- 画面应正立、两块竖屏上下排；若变成倒立，点「逆时针」一次即可（180° 差）。
- 若某款游戏确实是横置 framebuffer（源 400×240），自动档不转、并排，与之前一致。

## 59. 0.1.59：把「布局」定义成四种窗口排法

### 59.1 定义（写进规格，后续都按这套口径）

- **窗口方向**：竖持 = 竖屏窗口（高>宽），横持 = 横屏窗口（宽>高）。
- **单屏画幅**：硬件事实，3DS 400×240（5:3 横）、NDS 256×192（4:3 横）。
- **内容朝向**：framebuffer 里画面自己的方向；横屏与竖屏之间有 90° 差异。

四种排法（主机、副屏共用同一套名字）：
1. 横屏 —— 两屏左右并排，**高度铺满**、宽度按比例（手机横拿）。
2. 竖屏 —— 两屏上下堆叠，**宽度铺满**、高度按比例（手机竖拿，3DS/NDS 惯例）。
3. 单上屏 —— 只画上屏，等比塞进视口。
4. 单下屏 —— 只画下屏（带触摸），等比塞进视口。

### 59.2 内核改动

- `dphook::layout_landscape`（原子 bool）+ `nativeSetLayoutLandscape`，Java 每次重排都下发。
- `ComputeCanvas`：`rotate90 = (rotate==1|2) ? true : (rotate==0 ? false
  : portrait && layout_landscape)`。即自动档只在「横屏布局 + 纵向源」时转 90°，
  竖屏布局保持原样——这就是「横屏与竖屏差 90°」的落地方式。
- 画布排布跟着布局走：纵向 dst → 上下串；横向 dst → 左右并排。`nativeFrameCopy` 的
  `y_off` 已在 0.1.58 支持，无需再改。
- `PickOrientation` 同步同一规则（自动档 = 横屏布局 + 纵向源才 Rotate90CW）。

### 59.3 主机 UI

- 游戏画面左上多一颗「布局：横屏/竖屏/单上屏/单下屏」按钮，点一下四种一轮，立刻重排并通知内核。
  接副屏且开自动切时，手动点按钮会先把自动切关掉，避免一直停在「单下屏」。
- `ScreenView` 填充规则换成三档：`FILL_WIDTH`（竖屏，宽铺满）、`FILL_HEIGHT`（横屏，高铺满）、
  `FILL_CONTAIN`（单屏，等比居中）。像素整数倍只在 `FILL_CONTAIN` + 像素缩放时生效。
- 设置页「界面布局」按钮改成四种轮换；「副屏自动切」按钮语义不变。

### 59.4 副屏页面

`assets/web/index.html` 四个按钮：单上屏 / 单下屏 / 竖屏（上下堆叠）/ 横屏（左右并排），
`#wrap.dual.land` 用 `flex-direction: row` + `max-width:49%` 实现横排。

### 59.5 产物

`dist\DualPane-0.1.59.apk`，versionCode 59，50,593,133 字节，
MD5 `C991F3BD4509D93A1545A210ADE25B2D`。

### 59.6 待验

- 竖屏：两屏上下、左右铺满；横屏：两屏左右、上下铺满；单上/单下：等比居中。
- 横屏布局下自检行应变成 `上屏240×400→800×480`；竖屏布局下应保持 `480×800`。
- 若横屏下字仍侧躺，说明该游戏的 90° 方向相反，点「旋转：逆时针」兜底（下一版固化）。

## 60. 0.1.60：布局决定画幅，旋转档只决定方向

### 60.1 真机暴露的 bug

0.1.59 截图：按钮写着「布局：横屏」，但自检行是
`上屏240×400→480×800@0,0 下屏240×320→480×640@0,800 画布480×1440 旋转不转`。
即布局是横屏、画幅却仍是竖条。原因：`screen_rotate == 0`（「不转」档）把布局意图直接压掉了——
0.1.59 的计算里 `rotate == 0 → rotate90 = false`，与 `layout_landscape` 无关。

### 60.2 改法：单一判定入口

`dualpane_stage.h` 新增两个 inline 函数，jni 与 GL 渲染器都用它：
- `ScreenRotate90(portrait)`：显式顺/逆时针 → true；否则 `portrait && layout_landscape`。
  即**横屏布局 + 纵向源一定转 90°**，旋转档停在「不转」也不影响。
- `ScreenRotateCCW()`：只有旋转档 = 2（逆时针）时为 true，其余默认顺时针。

`ComputeCanvas()` 用 `ScreenRotate90`，`PickOrientation()` 也用它——画幅与真实旋转不可能再分家。
`nativeGeometry()` 打印「实际生效」的旋转（`转90顺` / `转90逆` / `不转`），不再打印档位本身。

### 60.3 期望结果

横屏布局下自检行应为
`上屏240×400→800×480@0,0 下屏240×320→640×480@800,0 画布1440×480 转90顺`，
即你说的「上屏 400×240、下屏 320×240」的 2 倍尺寸；竖屏布局下仍是 `480×800 / 480×640`。

### 60.4 产物

`dist\DualPane-0.1.60.apk`，versionCode 60，50,593,133 字节，
MD5 `D85C37B1150C940FDA832400CB5197E9`。

### 60.5 待验

- 横屏布局：两屏左右、各 5:3 横画幅、高度铺满。
- 若横屏下字仍侧躺/倒立 → 点「旋转：逆时针」，那说明该游戏的 90° 方向相反，下一版固化。

## 61. 0.1.61：参考系落定（左转 90° / 竖屏贴顶 / 按键上下两带）

### 61.1 会议结论（用户定稿的规格）

- 参考系：**手机竖持不动**，App 锁竖屏；横屏只是布局参数，不靠手机旋转。
- 竖屏：两块横画幅上下堆叠、**宽度铺满、贴顶**，剩余空间整块留给按键（按键正立）。
- 横屏：两块各**向左（逆时针）转 90°** → 竖条，上下串、居中，两屏合计 3:1，**短边吃满**。
- 单上屏 / 单下屏：同样左转 90°，等比最大、居中。
- 按键（横屏 / 单屏）：**上带 = L + X/Y/A/B**；**下带 = R + 十字 + 摇杆**；**右侧竖直居中 = Start 在上、Select 在下**；
  以上按键本身全部**左转 90°**，且**允许压在画面上**（用户会接手柄，届时隐藏虚拟键）。
- 竖屏按键保持一条正立底带（十字 · Start/Select · XYAB + 左上 L / 右上 R + 左下摇杆）。

### 61.2 内核改动

- `ScreenRotateCCW()`：默认方向改为**逆时针**。布局驱动与自动档都走左转，只有显式档 1（顺时针）才反过来。
  0.1.60 默认顺时针，真机上汉字躺在另一侧——这次按用户「左转 90°」的口径固化。
- `layout_landscape` 语义扩展为「要不要竖画幅」：横屏 / 单上屏 / 单下屏 三种都为真。
- 新增 JNI `nativeRotation()` → `0 不转 / 1 顺 / 2 逆`，判定与 `ComputeCanvas()` 同源。
  Java 触摸换算与自检行都读它，不再各自猜。

### 61.3 Java 改动

- 屏幕摆放改为 `screenLayer`(FrameLayout) + `layoutScreens()` 精确算矩形：
  竖屏 `tH=W/arTop` 贴顶、横屏共用宽 `w=min(W,(H-gap)/(1/arTop+1/arBot))` 上下串居中、单屏 `min` 缩放居中。
- `ScreenView.destRect()` 去掉「整数倍缩到刚好」：1080 宽配 240 位图会缩成 960 两边留黑边，
  正好违背「短边吃满」。像素风改由最近邻（关 filterBitmap）保证。
- 两套按键层：`portraitKeys`（竖屏，正立一条）、`rotKeys`（横屏/单屏，全部 `setRotation(-90)`）。
- 触摸换算：`rot=2 → (1-ny, nx)`；`rot=1 → (ny, 1-nx)`；之后按 `screen_flip` 再反 u。
- 画幅变化（换 ROM / 宽屏游戏）由 `geomSignature()` 比对触发重排，不每帧 setLayoutParams。

### 61.4 产物

`dist\DualPane-0.1.61.apk`，versionCode 61，50,597,229 字节，
MD5 `FA9C0BBA6EDD81F1567958806A7B9842`。

### 61.5 待验 / 已知

- 竖屏：两屏贴顶、1080×648 + 1080×810（缝 9px），下面整块是按键区。
- 横屏：1080×2400 下每条 720 宽（720×1200 + 720×960），上下按键带各约 270px 压在画面上。
- 单上屏 1080×1800、单下屏 1080×1440，居中。
- 按键左转后：按 ▲ 应该响应「画面里的上方」，即手机上的左侧；触摸命中要准。
- 未做：按键隐藏开关（接手柄时用）；副屏布局仍与主机各选各的。
- 若真机上仍是反方向侧躺，把 `ScreenRotateCCW()` 的默认反过来即可（只一层）。

## 62. 0.1.62：三级调整面板 + 拖动摆放 + 按键编辑

### 62.1 用户新增的两块需求

- 游戏界面（主机与副屏）都要一个三级菜单：一级「布局调整」→ 二级「上屏 / 下屏」→ 三级「长宽大小 / 方向 / 镜像」；
  调完还要能**直接拖动摆放屏幕位置**。
- 按键设置：每个按键可拖动自定义位置、可调旋转方向；十字与摇杆临时标「上/下/左/右」用来核对方向。

### 62.2 新增数据源 AdjustBus

`AdjustBus` 是「手动调整」的唯一状态，主机和副屏共读共写：
- 每屏：`scale`（30~150%）、`rot`（0/90/180/270）、`flip`、`dx/dy`（视口比例，换分辨率不跑位）
- 每键：`dx/dy`（dp）、`rot`（旋转增量）
- 所有 setter 都 bump `version`；主机每帧比对版本号，变了立刻重排 → 副屏改完主机也跟着变
- 落盘 `dp_pref`（`dp_adjust`），下次进游戏沿用

### 62.3 屏幕：矩阵化方向/镜像

`ScreenView` 不再用「矩形缩放」表达方向，改成 Canvas 矩阵：
`translate(-bw/2,-bh/2) → scale(s×flip) → rotate(extraRot) → translate(中心)`。
好处：旋转/镜像/缩放只在一个矩阵里，**触摸用同一个矩阵的逆映射**回位图坐标，不会再各算一遍。
布局按 `displayAspect()`（含旋转）决定视口，再由 `place()` 叠加用户大小与拖动偏移。

### 62.4 三级面板（主机）

- 一级：横屏 / 竖屏 / 单上屏 / 单下屏；上屏 / 下屏；按键设置；关闭
- 二级：大小（小/百分比/大）、方向（0/90/180/270）、镜像（开/关/复位）、拖动摆放（画面出绿框即可拖）
- 三级：按键编辑（拖动摆位置、轻点选中后 +90°、全部复位、方向标记开关）

### 62.5 按键编辑与方向标记

- `keyViews` 注册表：名字 + 视图 + 基础旋转（横屏层 −90°、竖屏层 0°）
- 编辑模式下按键的触摸改走拖动：移动改偏移、原地松开选中
- `DirLabels` 是自绘层，编辑时把「上/下/左/右」画在十字四个键与摇杆四周

### 62.6 副屏

- 新增 `GET/POST /api/adjust`（mode + 每屏 scale/rot/flip/dx/dy）
- 网页每 0.9s 轮询，用 CSS `transform: translate() rotate() scale()` 实时跟随
- 网页「调整」按钮给同一套三级面板，可反过来改主机（主机按版本号立刻响应）
- 已知：副屏只做跟随显示，位置细调走主机拖动；带 transform 时网页触摸点换算会偏，后续按逆矩阵修

### 62.7 产物

`dist\DualPane-0.1.62.apk`，versionCode 62，50,611,225 字节，
MD5 `67B99E9AB02396982DA5AFCDBEBA8E0F`。

### 62.8 待验

- 三级面板逐级进入/返回，布局切换即时生效
- 拖动摆放：绿框出现后能拖，松手后位置保留；重启后仍在
- 按键拖动/旋转：位置与方向都对，方向标记能看出对应关系
- 副屏跟随：主机改完 1 秒内副屏变化
- 若某游戏方向仍不对：三级里直接 90/180/270 修正，比全局旋转档更可控

---

## 63. 0.1.63：布局参数改成上游 CustomLayout 同构 + 布局模式 + 导出

### 63.1 为什么换模型

0.1.62 的参数是「宽% / 高% / dx·dy 比例」，是自造的；而上游本来就有整套自定义布局参数，
两边字段对不上，导出数据也逐项比不了。核对 `E:\Refs\azahar` 得到的上游事实：

- `src/core/frontend/framebuffer_layout.h`：`FramebufferLayout{width,height,top_screen,bottom_screen,is_rotated,…}`；
  工厂函数 `DefaultFrameLayout / PortraitTopFullFrameLayout / PortraitOriginalLayout /
  SingleFrameLayout / LargeFrameLayout / HybridScreenLayout / SeparateWindowsLayout /
  AndroidSecondaryLayout / CustomFrameLayout`
- `src/common/settings.h`：
  `layout_option{Default,SingleScreen,LargeScreen,SideScreen,HybridScreen,CustomLayout}`（Android 裁掉 SeparateWindows）、
  `portrait_layout_option{PortraitTopFullWidth,PortraitCustomLayout,PortraitOriginal}`、
  `custom_top_x/y/width/height`（默认 0,0,800,480）、`custom_bottom_x/y/width/height`（默认 80,500,640,480）、
  `custom_portrait_*`、`screen_gap`、`upright_screen`、`large_screen_proportion`、
  `small_screen_position{TopRight…BelowLarge}`、`aspect_ratio{Default,16:9,4:3,21:9,16:10,Stretch}`
- 结论：上游自定义布局就是「逻辑画布 800×980 里，每屏一个 x/y/w/h 矩形」，默认上屏 800×480（400×240 的 2 倍）、
  下屏 640×480（320×240 的 2 倍）水平居中。**上游没有虚拟按键布局**（只有 input mapping），按键只能自建。

### 63.2 `AdjustBus` 重构

- `LOGIC_W=800 / LOGIC_H=980`；`rx/ry/rw/rh[2]`（就是 custom_* 那 8 个数）、`gap`、`aspect`、`upright`
- 保留每屏 `rot/flip`（本项目扩展：内容朝向微调，上游只有全局 upright）与按键 `dx/dy/rot`
- 落盘 `dp_adjust` 加版本键 `v=2`；旧版百分比参数读到时直接回默认（避免把 100 当成 100 像素宽）
- API：`setX/setY/setW/setH/setRect/setGap/setAspect/nextAspect/aspectName/setUpright/resetScreen/resetAll`

### 63.3 `layoutScreens()` 重写（比例问题的正解）

逻辑画布 → 视口只做一次映射：

- `aspect=Default`：`s=min(W/cw, H/ch)` 等比吃满
- `aspect=Stretch`：`sx=W/cw, sy=H/ch` 双轴吃满（想强行填满时的官方语义，会拉伸）
- `16:9 / 4:3 / 21:9 / 16:10`：先夹出该比例的目标框再等比
- `upright`：画布宽高互换，矩形按 `(LOGIC_H-(y+h), x, h, w)` 转置
- 摆放锚点：竖屏贴顶、横屏/单屏居中；`logicSx/logicSy/logicOx/logicOy` 留给拖动折算

矩形宽高比 = 屏上看到的宽高比，不再由「谁铺满谁」推出，`place()` 已删除。

### 63.4 版式预设（对应上游工厂函数）

切布局时写入初始矩形：竖屏 800×480 / 640×480@(80,500)（=上游默认）；
横屏 400×667 + 400×533 左右并排；单上屏 588×980@(106,0)；单下屏 735×980@(32,0)。
面板另有「按版式重排」随时复位。

### 63.5 布局模式（独立按钮）

- 左上「布局模式」按钮，开着时按钮变绿、画面出绿框、方向标记一起显示
- 屏幕与按键都改为**长按 420ms 后才能拖**（自己算长按，避免 OnTouchListener 吞掉 long-click）
- 屏幕拖动按 `像素位移 / logicSx(Sy)` 折成逻辑像素写进 `rx/ry`；按键拖动改 dp 偏移
- 布局模式下短按不往游戏传触摸/键值，避免误操作

### 63.6 导出布局参数

一级面板「导出布局参数」→ JSON 落到
`/storage/emulated/0/Android/data/io.dualpane.app/files/layout-export.json`：

```
viewport{w,h} / layout / canvas{logic_w,logic_h,upright,aspect_ratio,screen_gap,scale_x,scale_y,origin_x,origin_y}
custom_top_x/y/width/height / custom_bottom_x/y/width/height
screens[{sid,src_w,src_h,display_aspect,rot,flip,box_px[x,y,w,h],box_aspect,visible}]
keys[{name,dx_dp,dy_dp,rot}]
```

字段名与上游同名，可直接对着 `CustomFrameLayout` 逐项比差。

### 63.7 副屏

- `/api/adjust` 改成 `{mode,cw,ch,gap,aspect,aspectName,upright,top{x,y,w,h,rot,flip},bot{…}}`
- POST 收 `mode/gap/aspect/upright` 与 `sid=top|bot` 的 `x/y/w/h/rot/flip`，改完 `bump()` 让主机立刻重排
- 网页去掉旧的 `scale`，改成 `placeBox()` 绝对定位：`#wrap.free` + 每屏 `left/top/width/height`（按 cw×ch 折算），
  90/270° 时把未转的图按转置尺寸摆放再 rotate

### 63.8 产物

`dist\DualPane-0.1.63.apk`，versionCode 63，50,616,137 字节，MD5 `7F6E188E911581502F5700587C973024`。
（Java 编译通过；APK 内已核对含 `layout-export.json`、`custom_top_x`、新版 `assets/web/index.html`）

### 63.9 待验

- 竖/横/单屏三套默认矩形上机观感，`比例 Default` 是否已不再「反」
- 布局模式：长按屏幕能拖、短按不误触；长按按键能拖、轻点能选中
- Stretch 档是否能把画面强行填满（比例会变形，属预期）
- 导出 JSON 取出后与上游 `CustomFrameLayout` 逐项比对

---

## 64. 0.1.64：导出改单布局单文件 + 整组按键旋转 + 按键不再被裁/改实心

### 64.1 导出：一个文件一套布局

- 布局：`files\layout-export-<key>.json`，key = `portrait` / `landscape` / `single_top` / `single_bottom`
  内容仍是上游同名 `custom_top_*` / `custom_bottom_*` 8 个数 + `canvas` + `screens`（含 `src_w/src_h/display_aspect/box_px/box_aspect`）+ `native_geometry/native_rotation`
- 按键：`files\keys-export-<key>.json`，`keys[]` 给 `name/base_rot/dx_dp/dy_dp/rot/w_px/h_px`
- 用法：切横屏 → 调好 → 导出；切竖屏 → 调好 → 导出；按键调完 → 导出按键。三份文件互不覆盖
- 面板位置：一级「导出布局参数 / 导出按键布局」；按键设置里也有一份「导出按键布局」

### 64.2 按键旋转改成整组

- 按键设置里不再是「选中某个键转 90°」，改成 **全体 −90° / 全体 +90° / 全部归零**
  （`rotateAllKeys()` 把每个键的旋转增量统一加减），十字与摇杆的方向标记跟着转
- 单键只负责位置（布局模式长按拖动），不再单独调方向

### 64.3 修「按键拖到某处会消失」

根因：按键是 LinearLayout / GridLayout 的子项，`setTranslationX/Y` 挪出父容器边界后
被父容器 `clipChildren=true` 裁掉，表现就是「被遮挡/不见」。
修法：`noClip()` 递归关掉整棵视图树的 `clipChildren` / `clipToPadding`；
同时 `bringToFront()` 把两套按键层提到最上层（屏幕 → 顶栏 → 按键 → 方向标记 → 面板 → 自检行）。

### 64.4 按键改实心

`KEY_BG=#FF1B2129`、`KEY_BG_DOWN=#FF3E6B4A`，摇杆底盘同样实心；
顶栏三个按钮（像素缩放 / 布局调整 / 布局模式）也从 `#33000000` 改成 `#FF171C22` + 描边。

### 64.5 屏幕默认矩形改为按实际画幅反推

`seedLayout()` 不再写死 800×480 / 400×667，改用 `ScreenView.displayAspect()`（内核位图 + rot 后的真实比例）反推，
超高时整体缩放并留缝。这样即使内核给的位图与假设不符，也不会再出现「长宽颠倒」的初始值。

### 64.6 产物

`dist\DualPane-0.1.64.apk`，versionCode 64，50,620,233 字节，MD5 `1E55CC552297C20D37F144DEDE5675B4`。

### 64.7 待验

- 横屏/竖屏分别调整后各导出一份，确认文件名按布局区分
- 整组转 90° 后所有按键方向一致、方向标记对得上
- 按键拖到屏幕任意角落都不消失、不被画面盖住

---

## 65. 0.1.65：只改「宽/高」的叫法（不动几何）

用户口径：长宽的位置对调，但文字映射不变；确认选「只改标签」。

- 面板二级：存 `rw` 的那一维显示成「高」，存 `rh` 的显示成「宽」（`stepRow("高", rw)` / `stepRow("宽", rh)`）
- 导出 JSON：`custom_top_width` 取 `rh`、`custom_top_height` 取 `rw`（下屏同理），让名字和用户看到的叫法一致
- **未动**：`layoutScreens()` 的映射、`ScreenView` 的矩阵、`seedLayout()` 的基准、触摸逆映射、
  按键文字（L/R/XYAB/Start/Select）与 上/下/左/右 方向标记、副屏 `/api/adjust` 字段（仍发 x/y/w/h = rw/rh）

产物：`dist\DualPane-0.1.65.apk`，versionCode 65，50,620,233 字节，MD5 `ACC873D2F2A3AEB60065B2BA6CCB39E2`。

---

## 66. 0.1.66：布局与按键设置全部清空（回出厂默认）

用户反馈 0.1.65 仍「参数和实际长宽不对应」，且按键拖动出现「往下拖往左跑」，要求先别继续调、把布局与按键清空重来。

- `AdjustBus.FMT` 由 2 改为 3：`load()` 见到 `v < 3` 直接 `resetAll()` 并 return，**矩形、画布参数、按键偏移全部丢弃**，回到上游默认（上屏 0,0,800,480 / 下屏 80,500,640,480，gap 20，aspect 0，upright false）
- 0.1.65 的「宽/高」标签对调保留未撤回（避免又一次观感变化）；导出字段仍按 0.1.65 口径
- **两个已知 bug 未修**：①面板参数与实际屏尺寸对不上（疑似逻辑画布↔像素换算 + displayAspect 口径）；②按键旋转后拖动轴被转 90°（位移取自被旋转视图的局部坐标）

产物：`dist\DualPane-0.1.66.apk`，versionCode 66，50,620,233 字节，MD5 `A2556F742FEFF149C30B7141F15C8A31`。

---

## 0.1.68：暴露 program id + 默认横屏朝向（2026-11-29）

**native 源码位置**：`E:/Refs/azahar/src/dualpane_agent/`（jni_3ds.cpp / dualpane_stage.h）。构建目录 `E:/Refs/azahar/build-android-core`，目标名 `dualpane3ds`。注意：此前工作区 `E:/DualPane` 内**没有**这份源码，只有编好的 so——排查变形时别再误判"只能 Java 绕"。

**改动**：
1. `jni_3ds.cpp`：`g_program_id`（文件级 u64）替代 nativeInit 内局部变量 `program_id`（原 929 行），`nativeInit` 里改为 `u64& program_id = g_program_id;`；新增 JNI：
   ```
   JNIEXPORT jstring JNICALL Java_io_dualpane_app_Emulator3DS_nativeProgramId(JNIEnv* env, jclass)
   ```
   返回 `%016llX`（未载入全 0）。JNI 没有无符号 64 位，所以用字符串。
2. `dualpane_stage.h`：`ScreenRotate90()` 去掉 `source_portrait && layout_landscape` 规则，改为仅 `mode==1||mode==2` 才转（默认横屏不转）；`ScreenRotateCCW()` 改为仅 `mode==2`。这修掉了「横屏游戏被强转 90° 侧躺」——0.1.47–0.1.61 反复调不对的根因。

**重编命令**（增量约 1m45s，只重编 11 个对象）：
```
cd E:/Refs/azahar/build-android-core
E:/DevKit/android-sdk/cmake/3.31.6/bin/ninja.exe dualpane3ds -j3
llvm-strip.exe --strip-unneeded src/dualpane_agent/libdualpane3ds.so -o src/dualpane_agent/libdualpane3ds-stripped.so
```
`llvm-nm -D` 核对 `Java_io_dualpane_app_Emulator3DS_nativeProgramId` 在 so 中（T 符号）。strip 后 36,150,792 字节，MD5 `cb80368841b839fcd5ab18448f385a5a`，已拷到 `E:/DualPane/app/src/main/jniLibs/arm64-v8a/`。旧 so（36,150,936）备份在 `E:/DualPane/build-backups/libdualpane3ds.so.bak-0.1.67`。

**坑**：`nativeRotation()`（jni_3ds.cpp ~1165）里那段 `QueryScreenSourceSize`/portrait 判定在 ScreenRotate90 忽略 portrait 后变无用但无害（mode=3 时返回 0=不转），未删。Java `Emulator3DS.nativeScreenRotate` 档位 0/1/2/3 语义不变，默认从偏好读 `rot3ds`（历史默认 3，现等同不转）。

## 0.1.89：切换内核必闪退（未初始化堆 + sink 释放顺序）

真机：先载 NDS 再切 3DS，SIGABRT(6)，栈
`nativeRunFrame → vector<unsigned char>::assign(jni_3ds.cpp:490) → __cxa_throw → std::terminate → abort`。
重开进程单独载 3DS 正常。

**改了三处上游副本（E:/Refs/azahar）：**
- `src/video_core/renderer_opengl/renderer_opengl.h:111`
  `std::array<ScreenInfo, 3> screen_infos;` → `screen_infos{};`
  `TextureInfo::width/height` 没有默认初始化器，不写 `{}` 就是未初始化堆。首帧
  `QueryScreenSourceSize` 把垃圾当纹理尺寸 → 画布上亿像素 → `g_cap.assign` 抛 length_error。
- `src/dualpane_agent/jni_3ds.cpp` `ComputeCanvas()`：`sw/sh` 钳到 1..2048，越界回落 400×240。
- `src/dualpane_agent/jni_3ds.cpp` `RequestCapture()`：画布 0 或 >256MB 跳过本帧并记日志；assign 包 try/catch。
- `src/dualpane_agent/jni_3ds.cpp` `nativeRunFrame()`：整帧 try/catch，异常只记日志不再 terminate。
- `src/dualpane_agent/jni_3ds.cpp` `nativeStop()` / `nativeInit()` 重载分支：先 `g_sink=nullptr` 再
  `Sys().Shutdown()`。sink 所有权在 `DspInterface` 的 `unique_ptr` 里，`dsp_core.reset()` 会析构它，
  旧代码在其后调 `g_sink->Clear()` 是对已析构对象加锁 + 清 vector。

重链：`ninja dualpane3ds -j3`（6 个对象，23s）→ strip 36,152,616 字节 → `app/src/main/jniLibs/arm64-v8a/`。

## 0.1.144+lib26：内部分辨率支持热切换

真机现场：3DS 投影到车机 + 后台连拍照片后热降频，内核单帧 26ms → 160ms，内部分辨率还停在 x3，
掉到 6~10fps 且不会自愈。为了做「掉帧自动降档」，倍率必须能运行中改。

改动只有一处（`src/dualpane_agent/jni_3ds.cpp`）：

```cpp
JNIEXPORT void JNICALL Java_io_dualpane_app_Emulator3DS_nativeSetQuality(JNIEnv*, jclass, jint scale) {
    g_quality = std::max(1, std::min(4, static_cast<int>(scale)));
    Settings::values.resolution_factor = static_cast<u32>(g_quality);   // 新增：立即生效
}
```

为什么运行中改是安全的：`video_core/rasterizer_cache/rasterizer_cache.h` 的 `TickFrame()` 每帧比
`renderer.GetResolutionScaleFactor()` 与缓存里的值，一旦不等就 `UnregisterAll()` 重建纹理；
`RendererBase::GetResolutionScaleFactor()` 每次都现读 `Settings::values.resolution_factor`。

重链：`ninja dualpane3ds -j3`（本次 5 步，约 1 分钟）→ `llvm-strip --strip-unneeded` →
36,200,560 字节 → `app/src/main/jniLibs/arm64-v8a/libdualpane3ds.so`。

## 0.1.223：马里奥 3D 大陆标题卡死（链式命令列表被 0.1.189 的越界保护误杀）

真机现场：`superland3d.cia` 从新游戏开始 → 约 5 秒到标题 → 画面逐像素静止、60fps、帧号持续涨、
全键无反应；`IPC累计 2405` 与 `GPU命令/提交/绘制` 全部冻结；主线程 tid1 每秒只做一次 vsync 仲裁。

`PICA 越界：地址=20A902E0 长度=12 索引=13 已处理=6 回退=1` —— `current_index > length` 在
`while (current_index < length)` 里不可能出现，只可能是循环途中 `length` 被换过。查上游：
`pica_core.cpp` 的 `HandleSpecialReg` 在命令写 `pipeline.command_buffer.trigger[0/1]` 时会
`cmd_list.Reset(addr, head, size)` **原地换段**（SM3DL 的「链式列表」，返回偏移硬编码在列表里）。
0.1.189 的保护拿的是**进入时**的 `list_entries` 快照，换段后必然误判 → `break` 掉整条列表 →
末尾 `irq_request` 没执行 → P3D 中断没发 → 渲染线程等一个永不到来的中断。

**改上游副本（E:/Refs/azahar）：**
- `src/video_core/pica/pica_core.cpp`：`list_entries` 去掉 const；新增 `snap_addr` / `seg_count`；
  循环每轮比对 `cmd_list.addr`，换段即同步 `list_entries`/`head_words` 并打
  `PICA 链式换段：地址=A → B 新段长度=N 段=k`（每段最多 4 行）；越界判断只针对当前段。
- `src/core/hle/service/hid/hid.cpp`：HID 探针（`UpdatePadCallback` 里统计 更新/非零/变化 + 末态 + 触屏），
  每秒由 `jni_3ds.cpp` 打一行；变化时立刻落 `HID 按键变化 XXXXXXXX → XXXXXXXX`。
- `src/core/hle/kernel/svc.cpp`：`DpSvcProbe` 从「只记 tid1」放开到全线程 16 槽，输出加 `/t%u`。
- `src/dualpane_agent/jni_3ds.cpp`：每秒新增 `IPC最近：…`（`IpcTail(6)`，服务名+命令+返回值一行读完）、
  `HID探针：…`。
- `src/dualpane_agent/dualpane_stage.h`：新增 `IpcTail(int)`、`HidProbeDumpAndReset()` 声明。

重链：`ninja dualpane3ds -j3`（pica 改动后 3 步，≈20s）→ `llvm-strip --strip-unneeded` →
36,259,808 字节 → `app/src/main/jniLibs/arm64-v8a/libdualpane3ds.so` → `assembleRelease`（12s）。

真机回归：标题不定格，按 A 进开场 CG（雪夜城堡）→ Bowser 抓公主过场；
`PICA 越界` 归零、`链式换段` 正常刷、`IPC累计` 与 `GPU绘制` 持续增长；重场景 38~60fps（内核 13~26ms）。

## 0.1.286：#179 崩点取证「累计 4096」换成「1 秒内同一 PC 爆发 ≥512」

真机现场：MM4 跑 30~40 分钟后核心停机，`note-20261217-140711.txt` 记
`3ds-fatal / Unmapped Read / PC 0x002232C0 / LR 0x002291EC / R1 0x00387CA4 / SP 0x0FFFD2E8`；
`dp3ds-stage.txt` 未映射累计从 13:32 的 1273 一路爬到 14:07:11 的 4095，同一秒停机。
`PC=002232C0@3F000114` 累计 4068 次，即每秒约 1 次良性读 —— 上游对这种访问只返回 0，游戏本身没受影响，
是我们自己的判据把它当成了「空指针打转」。

**改上游副本（E:/Refs/azahar）：**
- `src/core/memory.cpp`：`MemorySystem::UnmappedAccess` 里删掉 `UnmappedTotal() >= 4096` 的停机判据，
  换成 `constexpr uint32_t kAbortBurstHits = 512;` + `dphook::UnmappedBurstHits() >= kAbortBurstHits`；
  `abort_dump == 0`（未显式开取证）时仍按上游「每条都报」。
- `src/dualpane_agent/jni_3ds.cpp`：`UnmappedNote()` 里维护爆发窗口 `g_unm_win_start_ms` / `g_unm_win_pc` /
  `g_unm_win_hits`，换 PC 或窗口满 1000ms 就重开计数；新增 `UnmappedBurstHits()`、`UnmappedBurstPc()`
  （窗口过期分别返回 0 / `0xFFFFFFFF`）。
- `src/dualpane_agent/dualpane_stage.h`：补两个声明，注释里写清 4096 误杀的真机现场。

**重链：** `ninja -C build-vk dualpane3ds -j3`（26 步，EXIT=0）与 `ninja -C build-android-core dualpane3ds -j3`
（24 步，EXIT=0）→ `llvm-strip --strip-unneeded` → `45,027,240` 字节（VK）/`36,299,152` 字节（GL）→
`app/src/main/jniLibs/arm64-v8a/libdualpane3ds_vk.so` 与 `libdualpane3ds.so` → `assembleRelease`（0.1.286 / vc305）。
旧 so 留在 `build-backups/*.bak-0.1.285`。

**回归口径（待设备重连后执行）：** MM4 挂机到未映射累计 > 4096，画面与 60fps 不掉、`files/` 下不新增
`stage : 3ds-fatal`；真打转（动森空指针那类）仍要在爆发窗口内落现场，不能因为放宽而丢取证。
## 0.1.287：#179 收口 —— 未映射取证彻底不再停机

0.1.286 的「1 秒内同 PC 爆发 ≥512」上机照样误杀：15:39:50 核心停机时累计才 2099，
现场 `PC 0x00246F4C / R0 0x0012803E / R1 0x800 / SP 0x0E009E88`，`Code at PC` 是
`EF000018`（SVC 0x18）后面跟 `E3100102` 的返回检查 —— 一次 2048 字节的批量读，
一秒内单 PC 轻松过 512。爆发次数分不清「打转」和「批量拷贝」，粒度没救。

**改动（只动 `src/core/memory.cpp` 的 `MemorySystem::UnmappedAccess`）：**
- 删掉两处 `Core::LogException(...)`（一是 `abort_dump == 0` 分支、二是爆发分支）；
  这句就是 Java 侧「内核致命错误，停止跑帧」的开关。
- 换成只读观测：`burst_hits >= 512` 且 PC 与上次不同 → `dphook::Stage("3DS 未映射爆发：PC=… 1 秒内 N 次（仅取证，不停机）")`，
  同一个 PC 只落一条。
- `UnmappedNote` / `UnmappedBurstHits` / `UnmappedBurstPc` 与每秒一行的「3DS 未映射：累计=N 前3=[...]」保持不变，
  证据链没丢。

**重链：** `ninja -C build-vk dualpane3ds -j3`（3 步）+ `ninja -C build-android-core dualpane3ds -j3`（3 步），
均 EXIT=0 → strip → `45,027,648` 字节（VK）/`36,299,432` 字节（GL）→ jniLibs → `assembleRelease`（0.1.287 / vc306）。

**真机回归（OPPO PLD110 / Android 16）：** MM4 开场 CG 下未映射累计 39 → 13699 越过 4096，
`3ds-fatal` 零新增，爆发行只 1 条，`emu_tick` 10 秒差值 60.4 fps、`stuck=0`。
代价是真空指针打转不再自动停机，改由 `dp3ds-stage.txt` 的累计增速 + 爆发行 PC 判定。
**追加（16 分钟挂机复测）：** 累计 39 → 2115 → 24013 → 63637 → 119621 → **134155**，`emu_tick` 57,924（均值 60.3fps），
`stuck=0`；`3ds-fatal` 零新增，爆发行只有 1 条且不重复。累计第一名 `PC=00246F4C@00B290E0` 命中 13.2 万次也未停机。