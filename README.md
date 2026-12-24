# DualPane · 双屏游戏，两块屏两台设备

3DS 和 NDS 的游戏是按上下两块屏设计的。单屏手机横过来只能显示一半——看地图就丢战斗，翻菜单就丢画面。

DualPane 不做"把两块屏塞进一块屏幕"的压缩，而是把两块屏真正分开摆：**上屏留在主机**（画面主体，本地出画、不走网络、没有延迟），**下屏推给身边第二台设备**（平板、旧手机、笔记本，浏览器打开一个地址就行）。画面、触摸、按键、存档都跟着走。

**1.1.0** ｜ Android 7.0（API 24）及以上 ｜ 仅 `arm64-v8a` ｜ GPL-3.0

<img src="docs/screenshots/nds-host-dual.png" width="880">

*「A 双屏并排」档：两块屏都摆在本机、左右铺开，右侧留出实体手感的空间。这是没有第二台设备时的兜底玩法。*

---

## 双屏怎么分工

主打的默认档是「**C 单上屏**」，连上副屏后自动生效：

- **上屏**留在主机，整块屏幕只给游戏画面——3DS/NDS 的上屏几乎都是画面主体，本地出画没有网络延迟。
- **下屏**自动投给副屏设备，地图、菜单、触摸板都在那上面。
- 想直接在副屏设备上点下屏，设置页打开「**副机接管下屏**」——扫描/点击映射回主机，与实体触摸同一条通路。
- 没有第二台设备也能玩：布局切「A 双屏并排」或「掌机」，两块屏都在本机。
- 主副屏想换边就换边，随手一点，「C 单下屏」是另一档。

首次启动会弹一次图文引导（2×2 四步：先放游戏 / 接第二块屏 / 连上怎么分工 / 没有副屏也能玩），勾上「下次不再提示」就不再打扰；设置页「副屏与联机」里留了「使用引导」入口，随时能重看。

实际连起来是这样（《口袋妖怪 白2》，NDS）：

<p>
<img src="docs/screenshots/nds-host-top.png" width="430">
<img src="docs/screenshots/nds-pad-bottom.png" width="430">
</p>

*左：主机只剩上屏，整块屏幕都是游戏画面（标题 logo、`PUSH START`）。右：第二台设备的浏览器里是下屏——白龙 CG 与字幕。两块屏各在各的屏幕上，谁也不压谁。*

想反着摆就把主机的档位切到「C 单下屏」，上屏推给副屏：

<p>
<img src="docs/screenshots/nds-host-bottom.png" width="430">
<img src="docs/screenshots/nds-pad-top.png" width="430">
</p>

*左：主机切成「C 单下屏」，下屏占满整块屏幕。右：副屏页换成上屏。哪块屏在哪台设备上，随手一点就换。*

副屏页本身也能切布局（快捷键 `1` 并排 / `2` 上屏 / `3` 下屏），一块平板同时看两块屏也可以：

<img src="docs/screenshots/nds-pad-dual.png" width="880">

## 支持机种

双屏机种是本项目的主线，其余是附加能力。

| 机种 | 扩展名 | 实现路线 |
| --- | --- | --- |
| **3DS** | `.3ds` `.cci` `.cxi` `.app` `.cia` `.3dsx` | 主机 native（Azahar）· GLES / Vulkan 双后端 · 上下双屏分投 |
| **NDS** | `.nds` `.dsi` | 主机 native（melonDS 内核）· 上下双屏分投 |
| **PS1** | `.cue` `.chd` `.pbp` `.iso` `.img` | 主机 native（PCSX-ReARMed，aarch64 dynarec）· 需自备 BIOS |
| **SFC / SNES** | `.smc` `.sfc` `.fig` `.swc` | 主机 Snes9x 投屏 ／ 副屏本地 EmulatorJS |
| **MD / Genesis** | `.md` `.gen` `.smd` `.32x` `.bin` | 主机 Genesis Plus GX 投屏 ／ 副屏本地 EmulatorJS |
| **Game Gear / SMS** | `.gg` `.sms` | 同上 |
| **GBA / GB / GBC** | `.gba` `.gb` `.gbc` | 主机 mGBA 投屏 ／ 副屏本地 EmulatorJS |
| **FC / NES** | `.nes` `.unf` `.unif` `.fds` | 主机 native ＋ 浏览器双实现 |
| **PCE / TG16** | `.pce` `.sgx` | **仅副屏本地**（Mednafen PCE），主机侧暂无 |
| 街机 | `.zip` | 未实现（需 ROM set 校验） |

「主机 native」= 内核跑在手机上，画面推到副屏。「副屏本地」= 内核在副屏浏览器里 WASM 跑，主机只负责送 ROM 和按键——老机器上反而更快，代价是主机屏不出画面。

单屏机种默认打包了轻量内核，装完即用；想要 PSP、PSV、PS2 这些本仓库没打包也没测过的，可以按 [docs/内核接入指南.md](docs/内核接入指南.md) 自己接。

3DS 的更新包、汉化补丁和 DLC 默认不进游戏列表，只在 3DS 分组底部折成一行「已隐藏 N 个补丁 / DLC」——点开照样能装、能直接试跑，跑起来就自动放行，表头像补丁、内容其实是本体的整合包不会被误杀。想看全列表，设置页「游戏」里把「显示补丁/DLC」打开。

## 副屏

主机上起一个 HTTP 服务，默认端口 **8080**（设置里可改，1024 以上任意）。设置页「副屏与联机」里有地址和二维码，同局域网另一台设备扫码或输入地址即可，形如 `http://<主机 IP>:8080/`。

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
| A 双屏并排 | 上下屏左右并排，画面最大（没有副屏时的主力档） |
| B 一大一小 | 主画面放大，另一块缩在角上，可指定哪块是主 |
| C 单上屏 | 本机只画上屏，下屏投出去（**默认档**） |
| C 单下屏 | 本机只画下屏，上屏投出去 |
| 掌机 | 单屏 + 两侧按键，最像真掌机 |

「副屏自动切」开着时，副屏一连上就切到「C 单上屏」；你手动选过 A / B / C 单上屏 / C 单下屏就不再干预。

拖歪了用「恢复初始布局」一键把按键与上下屏框拉回默认值。

## 扩展：把主机画面投到电视

DualPane 原本只想解决双屏掌机分投。后来发现推流通道本身就是通用的——把主机整块画面（或其中一块屏）投到电视、显示器、投影仪，就变成一台迷你游戏主机。

这条路是顺带长出来的扩展玩法，不是主线。用法照旧：电视端浏览器打开副屏地址，游戏内切到「投整屏」即可；有需要的话副屏也能跑本地内核当主机用。

## 工具

即时存档与多存档槽、金手指（NDS 走 `usrcheat.dat`）、内存查看、加速、画质档、存储管理（扫描 / 清理残留副本）、崩溃日志导出。

3DS 侧支持补丁与 DLC 识别、`.cci` 直读、加密镜像就地软解密。开发者菜单里另有画质实验室（离屏 GL 跑超分滤镜，NEAREST / BILINEAR / SGSR1 三档对比）。

## 安装

从 [Releases](https://github.com/JiangJiang567/DualPane/releases) 下载 APK 直接安装。覆盖升级必须使用同一签名，换签名只能卸载重装（存档在应用目录内，卸载即丢，先导出）。

<img src="docs/screenshots/01-home.png" width="880">

*主页：上次玩的游戏一键继续，下面是游戏库、设置、安装包、副屏入口。*

首次使用建议这样走：

1. 设置页「游戏」组选 ROM 文件或目录（**需自备合法 dump**）。
2. 点「打开游戏画面」进模拟器。
3. 设置页「副屏与联机」扫二维码，在另一台设备上打开副屏。
4. 默认「简单模式」只露日常项；密钥库、协议切换、输入分工、界面布局这些在「高级设置」里。

需要「所有文件访问」权限才能扫到共享存储里的 ROM；拒了会回落到应用专属目录，主页会有状态条提示。

## 构建

```bash
# 前置：jniLibs 不进仓库，必须先把 native 编出来
# 详见 docs/BUILD.md §2.0（CMake 配置 → 编 libdualpane.so → strip → 落 jniLibs）
./gradlew :app:assembleRelease
```

**直接 clone 就 `assembleRelease` 会得到一个装上去就 `UnsatisfiedLinkError` 的包**——仓库里没有 `.so`，这是 1.0.2 起为瘦身刻意为之。完整四步和 9 个必需库名见 [docs/BUILD.md](docs/BUILD.md)。

不想自己编 3DS 内核的，那两版 `.so`（`libdualpane3ds.so` / `libdualpane3ds_vk.so`）可从 [Releases](https://github.com/JiangJiang567/DualPane/releases) 的 `core-so.zip` 直接取，解压进 `app/src/main/jniLibs/arm64-v8a/`；其余 7 个库仍要按 BUILD.md 编。3DS 内核源码在 [azahar-dualpane](https://github.com/JiangJiang567/azahar-dualpane)（GPL-3.0），可自行改、自行编。

要一行命令搞定（自动走国内镜像，失败再直连 GitHub）：

```powershell
pwsh tools/fetch-core.ps1                 # 取最新版，已存在则跳过
pwsh tools/fetch-core.ps1 -Tag v1.1.0 -Force
```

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
- **3DS 密钥**：`boot9.bin` → `aes_keys.txt`，由你自己从自己的机器导出。内核按 `ENABLE_BUILTIN_KEYBLOB=OFF` 构建，**仓库和安装包里都不含任何密钥表**；没有这份文件，加密游戏与 CIA 安装会直接报缺密钥。
- **NDS 金手指**：`usrcheat.dat` 自行放入。

## 已知限制

- 街机未实现；PCE 只有副屏本地一条路，主机屏不出画面。
- 3DS 走 CPU 读像素取帧，重负载场景帧率偏低；Vulkan 后端在部分设备上不如 GLES 稳。
- NDS 小字在非整数倍放大下偏软，整数倍方案仍在验证。
- 多端观看时输入共用一套掩码，不支持各端独立输入。
- 副屏页面向现代浏览器与老 WebView 优化，iOS Safari 未做专门适配。
- 蓝牙手柄通路按 W3C 标准布局实现，但只验证过有限几款手柄；遇到不认的可以开副屏页右上角自检浮层看按键上报。
- 副屏投流依赖同一局域网，跨网段/跨路由需要自己打通。

## 许可

**GPL-3.0**，跟随上游 Azahar 与 melonDS。

第三方组件与各自许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。其中 **Snes9x 内核为非商业许可，商用前必须替换**。

想参与改进看 [CONTRIBUTING.md](CONTRIBUTING.md)。模拟器本身合法，ROM 的合法性取决于你所在地区的法律和你自己的备份行为——本项目只提供工具，不提供内容。

README 中截图里出现的游戏画面，其著作权归各自权利人所有，仅用于展示本软件功能，与作者及本项目无关。
