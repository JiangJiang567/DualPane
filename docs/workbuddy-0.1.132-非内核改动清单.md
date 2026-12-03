# workbuddy 0.1.132：非内核改动清单（UI / 功能）

对比基准：`master` = `41735b2`（0.1.111）；workbuddy 分支 = `wip/workbuddy-0.1.132`（`4c02c49`）。

```powershell
git -C E:\DualPane diff --stat master..wip/workbuddy-0.1.132
git -C E:\DualPane diff master..wip/workbuddy-0.1.132 -- app/src/main/java
```

全部改动 16 个文件、+2847 / -128。其中 **Java 与界面占 13 个文件**，其余是 `jni_bridge.cpp`、两个预编译 so 和两份方案文档。资源目录（`res/`）、`AndroidManifest.xml`、`assets/web` 都没有改动——所有 UI 都是代码里现搭的，没有布局 XML。

---

## 一、纯 UI（不碰内核，可安全搬回）

| 位置 | 改了什么 | 说明 |
|---|---|---|
| `MainActivity` 全局色板 | 黑底 + 绿/黄/白混用 → 深灰底 `#0E1116` + 琥珀强调 `#F0B429` + 一套描边/文字灰阶 | 新增 `UI_BG/UI_CARD/UI_ACCENT/UI_TEXT/UI_MUTED/UI_BORDER` 常量，按钮、卡片、底栏、设置页统一取色 |
| `MainActivity` 主页 | 标题左对齐、预览区从 `weight=1` 改成固定 `92dp`；「开始游戏」改琥珀实心主按钮（深色字），「游戏库/设置/安装包/日志」改成宫格图标按钮（▤ ⚙ ＋ ≡，字符图标用 Spannable 单独上色） | 目的：横屏下屏空间不足时不再把入口挤出屏幕；预览区不再被占位图撑爆 |
| `MainActivity` 底部导航 | 选中态描边由金色改成琥珀，底色换成卡片色 | 纯样式 |
| `EmulatorActivity` 帧率角标 | 上屏左上角内侧新增实时帧率文字，可开关；每 15 帧探一次、0.5s 节流、值不变不 setText | 数据来自 `PerfProbe`，位置随布局走 |
| `EmulatorActivity` 缩放档 | 三档循环：铺满（双线性）→ 像素精确（最近邻铺满）→ 整数倍（最近邻 + 像素严格等大，向下取整） | 新增 `integerScale` 逻辑 |
| `EmulatorActivity` ⚙ 面板 | 重排为「显示 / 性能 / 工具 / 布局」四组卡片，套限高 ScrollView；高度按"顶边到屏底"自适应，不再固定值 | 注释里记录了一次踩坑：ScrollView 会把子视图 margin 当内容偏移，导致最后一项"收起"永远滑不出来 |
| `EmulatorActivity` 新按钮 | 「重启游戏」（走 `dp_restart_rom` 回主页重载）、「加速档」（关→2x→3x，NDS/3DS 各记一份）、「工具三件套」入口 | |
| NDS 默认滤镜 | `FILTER_EDGE` → `FILTER_OFF`，并对老 `filternds` 做一次性迁移 | 理由：保边滤镜混合区间 0.10~0.38 太宽，低对比区域整片发虚，还会让"像素精确"失效 |

## 二、纯 Java 功能（逻辑独立，但多数要新内核符号才跑得起来）

| 文件 | 新增能力 | 依赖 |
|---|---|---|
| `CheatStore.java`（新，138 行） | 金手指模型：按 ROM key 存 JSON（`saves/cheats/<key>.json`），导出成 Citra/Azahar gateway 文本（`[名字]` + `*citra_enabled` + 代码行） | 纯文件读写 |
| `MemTools.java`（新，89 行） | 内存工具的小工具函数（地址/数值解析、宽度换算等） | 纯 Java |
| `ToolPanels.java`（新，673 行） | 三个对话框：金手指编辑器（增删改/启停）、内存修改 + CE 风格扫描（首扫精确值/未知初值 → 再扫变大/变小/未变/已变）、即时存档 4 槽（存/读/删，独立 `states/` 目录，不覆盖游戏存档） | 调 `CoreSource` 扩展方法，最终落到 JNI |
| `PerfProbe.java`（新，39 行） | 帧率探针：0.5s 快照，角标和 logcat `DPPERF` 同源 | 纯 Java |
| `CoreSource.java`（+96） | 接口扩展：`setSpeed/speed`、`romKey`、`applyCheats`、`readMem/writeMem`、`scan*` 系列、`setFrozen`、`saveState/loadState`，全部带默认空实现 | 内核不支持时降级为无操作 |
| `Emulator3DS.java`（+213） | 接上金手指 `applyCheats/reloadCheats`、内存读写、扫描、冻结、即时存档（`nativeRequestState` + 30ms 轮询 `nativeStateResult`，最多约 9s）、`setSpeed`；金手指按 title id 命名 | **需要新 3DS so** |
| `EmulatorCore.java`（+202） | NDS 侧同名工具接口；`turbo>1` 时 `readAudio` 返回 0（加速时静音）；`bootFromData` 前 `UnbindCurrent()`（修"按路径载入黑屏"） | **需要新 NDS so** |
| `RomStore.java`（+116） | `files/roms` 本地目录兜底：SAF 查询为空时也列出本地 ROM；`rom_file` 与 `rom_uri` 二选一，记住上次载入的绝对路径 | 纯 Java，但改动了载入入口 |
| `MainActivity` 载入路径 | 选中本地文件时走 `saveLocalRom` + 直接按路径载入；重载优先走本地文件 | 纯 Java |

## 三、真正的内核改动（这部分不要搬）

- `app/src/main/cpp/jni_bridge.cpp`：+539 行，NDS 侧新增 `nativeSetSpeed / nativeSetCheats / nativeReloadCheats / nativeReadMem / nativeWriteMem / nativeScan* / nativeSetFrozen / nativeRequestState / nativeStateResult`；`nativeRunFrame` 改成 `while (i < turbo) { RunFrame(); ApplyFrozen(); }`；`readAudio` 在 turbo>1 时静音。
- `libdualpane.so`：5,536,352 → 5,556,632 B（NDS，仓库内有源码，可重编）。
- `libdualpane3ds.so`：36,168,208 → 36,189,864 B（3DS，源码在 `E:\Refs\azahar`，可重编，但 11-30 19:33 那次只重编了 `jni_3ds.cpp.o` 就链接，源码随后被回退，所以这只 so 现在不可复现）。
- NDS 默认画质 `qnds` 2→3（`MainActivity` 一行），单帧回读从 512×384 变 768×576，是"主机卡 + 副屏等不到首帧"的直接放大器。

## 四、和这次回归的关系

1. **NDS 载入不了**：重编 so + `bootFromData` 载入路径改动（GL 解绑时机、默认 3x）叠加，与 Java 改动无关。
2. **3DS 20 帧**：要么是重编 so 的帧循环，要么只是 `q3ds=4` / 4x MSAA 的持久化 prefs 没清。0.1.111-fix 已先复位 prefs，能排除后者。
3. **副屏一直连接中**：主机产帧变慢 → `MjpegServer` 的 60Hz 模拟时钟被 stepFrame 拖住 → 首帧出不来，客户端就停在"连接中"。传输层代码本身没改。

## 五、建议的搬回顺序（在 0.1.111 基线上）

1. 先搬纯 UI：色板、主页宫格、帧率角标、缩放三档、⚙ 面板分组 + ScrollView、重启按钮。风险最低，不依赖任何新符号。
2. 再搬 `RomStore` 的本地 `files/roms` 兜底（纯 Java，能解决"文件管理器选不到 ROM"）。
3. 工具三件套（金手指/内存/存档）**等内核 so 重编通过再搬**：`EmulatorCore`/`Emulator3DS` 里的 native 声明在没有符号的老 so 上会 `UnsatisfiedLinkError`，只能整体上，不能只搬对话框。
4. `jni_bridge.cpp` 的 turbo/冻结/扫描逻辑按需移植，不要整段覆盖——`nativeRunFrame` 的循环改动是 NDS 掉帧的嫌疑点之一。
