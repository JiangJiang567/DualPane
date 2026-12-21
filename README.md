# DualPane · 把手机变成双屏掌机

NDS 和 3DS 的游戏是按上下两块屏设计的。单屏手机横过来只能显示一半——看地图就丢战斗，翻菜单就丢画面。

DualPane 把上屏留在手机上，下屏推给身边任意一块屏幕：平板、电视、笔记本、另一台手机，浏览器打开一个地址就行。画面、触摸、按键、存档都跟着走。

**1.0.3** ｜ Android 7.0（API 24）及以上 ｜ 仅 `arm64-v8a` ｜ GPL-3.0

<img src="docs/screenshots/02-dual.png" width="880">

*「A 双屏并排」档：NDS 的上下屏在手机上左右铺开，右侧留出实体手感的空间，副屏与主机同步出画。*

---

## 支持机种

| 机种 | 扩展名 | 实现路线 |
| --- | --- | --- |
| **NDS** | `.nds` `.dsi` | 主机 native（melonDS 内核）· 上下双屏推流 |
| **3DS** | `.3ds` `.cci` `.cxi` `.app` `.cia` `.3dsx` | 主机 native（Azahar）· GLES / Vulkan 双后端 · 双屏推流 |
| **PS1** | `.cue` `.chd` `.pbp` `.iso` `.img` | 主机 native（PCSX-ReARMed，aarch64 dynarec）· 需自备 BIOS |
| **SFC / SNES** | `.smc` `.sfc` `.fig` `.swc` | 主机 Snes9x 投屏 ／ 副屏本地 EmulatorJS |
| **MD / Genesis** | `.md` `.gen` `.smd` `.32x` `.bin` | 主机 Genesis Plus GX 投屏 ／ 副屏本地 EmulatorJS |
| **Game Gear / SMS** | `.gg` `.sms` | 同上 |
| **GBA / GB / GBC** | `.gba` `.gb` `.gbc` | 主机 mGBA 投屏 ／ 副屏本地 EmulatorJS |
| **FC / NES** | `.nes` `.unf` `.unif` `.fds` | 主机 native ＋ 浏览器双实现 |
| **PCE / TG16** | `.pce` `.sgx` | **仅副屏本地**（Mednafen PCE），主机侧暂无 |
| 街机 | `.zip` | 未实现（需 ROM set 校验） |

「主机 native」= 跑在手机上，画面推到副屏。「副屏本地」= 内核在副屏浏览器里 WASM 跑，主机只负责送 ROM 和按键——老机器上反而更快，代价是主机屏不出画面。

## 副屏

副屏服务在主机上起一个 HTTP 服务，默认端口 **8080**（设置里可改，1024 以上任意）。设置页「副屏与推流」里有地址和二维码，同局域网另一台设备扫码或输入地址即可，形如 `http://<主机 IP>:8080/`。

<img src="docs/screenshots/03-substream.png" width="880">

*设置页的「副屏与联机」：二维码、局域网地址、协议与去重节流都在这里。*

两套协议，可切：

- **WebRTC**（默认）—— 低延迟、丢包隐藏，现代浏览器首选。
- **MJPEG** —— 兼容老浏览器和老 WebView，省心但带宽高。

副屏页按浏览器能力自动分派：现代浏览器进全屏画面页，老浏览器退到兼容页；另有独立的虚拟手柄页，可以把手机当手柄用、画面留给电视。

支持多端同时观看（上限 12 个连接，实测 2 端并存互不干扰）。但**输入是共享的一套掩码**，两端同时操作会互相覆盖。

## 输入

三条路都能用，随时混着来：

- **屏幕虚拟键** —— 半透明压在画面上，不参与画面几何计算，可拖动改位置。
- **蓝牙手柄** —— 走标准 Gamepad 映射（W3C standard layout），ABXY / 十字 / 肩键 / 摇杆全接，左摇杆有触发与归零迟滞，手柄断开时自动收键并把摇杆归零。
- **键盘** —— 副屏页里 `WASD`/方向键走十字，`ZXCV` 走 ABXY，`QE` 走 L/R，`1`/`3` 走 L2/R2。

主机菜单、副屏页、游戏内面板都支持方向键导航 + A 确认 / B 返回。

## 布局

五档，游戏内可切换、可拖动微调：

| 档 | 说明 |
| --- | --- |
| A 双屏并排 | 上下屏左右并排，画面最大 |
| B 一大一小 | 主画面放大，另一块缩在角上，可指定哪块是主 |
| C 单上屏 / C 单下屏 | 只显示一块，另一块完全让给副屏 |
| 掌机 | 单屏 + 两侧按键（默认档），最像真掌机 |

拖歪了用「恢复初始布局」一键把按键与上下屏框拉回默认值。

## 工具

即时存档与多存档槽、金手指（NDS 走 `usrcheat.dat`）、内存查看、加速、画质档、存储管理（扫描 / 清理残留副本）、崩溃日志导出。

3DS 侧支持补丁与 DLC 识别、`.cci` 直读、加密镜像就地软解密。开发者菜单里另有画质实验室（离屏 GL 跑超分滤镜，NEAREST / BILINEAR / SGSR1 三档对比）。

## 安装

从 [Releases](https://github.com/JiangJiang567/DualPane/releases) 下载 APK 直接安装。覆盖升级必须使用同一签名，换签名只能卸载重装（存档在应用目录内，卸载即丢，先导出）。

<img src="docs/screenshots/01-home.png" width="880">

*主页：上次玩的游戏一键继续，下面是游戏库、设置、安装包、副屏入口。*

首次使用建议这样走：

1. 设置页「游戏与存储」选 ROM 文件或目录（**需自备合法 dump**）。
2. 点「打开游戏画面」进模拟器。
3. 设置页「副屏与推流」扫二维码，在另一台设备上打开副屏。
4. 默认「简单模式」只露日常项；密钥库、协议切换、输入分工、界面布局这些在「高级设置」里。

需要「所有文件访问」权限才能扫到共享存储里的 ROM；拒了会回落到应用专属目录，主页会有状态条提示。

## 构建

```bash
# 前置：jniLibs 不进仓库，必须先把 native 编出来
# 详见 docs/BUILD.md §2.0（CMake 配置 → 编 libdualpane.so → strip → 落 jniLibs）
./gradlew :app:assembleRelease
```

**直接 clone 就 `assembleRelease` 会得到一个装上去就 `UnsatisfiedLinkError` 的包**——仓库里没有 `.so`，这是 1.0.2 起为瘦身刻意为之。完整四步和 9 个必需库名见 [docs/BUILD.md](docs/BUILD.md)。

环境：JDK 17、Android SDK 34、NDK `26.3.11579264`、CMake ≥ 3.25、Gradle 8.5。

仓库不含任何 keystore。自建时在 `gradle.properties` 填自己的签名：

```properties
DUALPANE_STORE_FILE=/absolute/path/to/your.jks
DUALPANE_STORE_PASSWORD=...
DUALPANE_KEY_ALIAS=...
DUALPANE_KEY_PASSWORD=...
```

`gradle.properties` 和 `*.jks` 都在 `.gitignore` 里，别提交。

## 需要你自己准备的东西

- **ROM**：一个都没有。仓库不含任何游戏镜像。
- **BIOS**：PS1 需要，放 `files/ps1`。
- **3DS 密钥**：`boot9.bin` → `aes_keys.txt`，由你自己从自己的机器导出。
- **NDS 金手指**：`usrcheat.dat` 自行放入。

## 已知限制

- 街机未实现；PCE 只有副屏本地一条路，主机屏不出画面。
- 3DS 走 CPU 读像素取帧，重负载场景帧率偏低；Vulkan 后端在部分设备上不如 GLES 稳。
- NDS 小字在非整数倍放大下偏软，整数倍方案仍在验证。
- 多端观看时输入共用一套掩码，不支持各端独立输入。
- 副屏页面向现代浏览器与老 WebView 优化，iOS Safari 未做专门适配。
- 蓝牙手柄通路按 W3C 标准布局实现，但只验证过有限几款手柄；遇到不认的可以开副屏页右上角自检浮层看按键上报。

## 许可

**GPL-3.0**，跟随上游 Azahar 与 melonDS。

第三方组件与各自许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。其中 **Snes9x 内核为非商业许可，商用前必须替换**。

想参与改进看 [CONTRIBUTING.md](CONTRIBUTING.md)。模拟器本身合法，ROM 的合法性取决于你所在地区的法律和你自己的备份行为——本项目只提供工具，不提供内容。

README 中截图里出现的游戏画面，其著作权归各自权利人所有，仅用于展示本软件功能，与作者及本项目无关。
