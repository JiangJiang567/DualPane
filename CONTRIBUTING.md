# 参与 DualPane

先读 [README.md](README.md)（能做什么 / 不包含什么）、[docs/现状说明.md](docs/现状说明.md)（当前能力与已知问题）、[docs/BUILD.md](docs/BUILD.md)（怎么把包编出来）。

## 提 Issue 前

- 说明设备型号、Android 版本、App 版本（设置页底部）、玩的是哪个内核（NDS / 3DS / 复古 / PS1）。
- 画面类问题附截图；崩溃附「诊断与日志」里导出的日志。
- 副屏问题说清协议（WebRTC / MJPEG）、副屏那台设备的浏览器与版本。
- **不要**贴 ROM、BIOS、密钥、title key、种子库，或它们的下载地址；这类 Issue 直接关。

## 提 PR

- 一个 PR 一件事，别把重构和功能混在一起。
- 改到 3DS 内核（Azahar 侧）必须同时说明改了哪几处上游补丁——清单见 `docs/BUILD.md` §5，那里列了必须维持生效的三条（软件渲染开关、`constexpr std::string`、链接顺序）。
- UI / 行为改动请在 PR 描述里写清「什么问题 / 怎么改的 / 真机怎么验的」，附截图或日志。
- 提交信息用中文或英文都行，写清做了什么，别只写「fix」。

## 本地构建

```bash
# 前置：仓库不含 .so，必须先把 native 编出来（见 docs/BUILD.md §2.0）
# JDK 17 + Android SDK 34 + NDK 26.3.11579264 + CMake ≥ 3.25（仅 arm64-v8a）
./gradlew :app:assembleRelease
```

直接 `assembleRelease` 而不先编 native，产出的包装上去一开模拟器就 `UnsatisfiedLinkError`。

- 3DS（Azahar）：以上游源码为工作副本、打本地补丁后编成静态库，细节见 `docs/BUILD.md` §5。
- NDS（vendored melonDS）与复古内核（nes / snes / gba / md / ps1）：源码在 `app/src/main/cpp/`，改了要手工重编并覆盖 `jniLibs`，gradle 不会自动重编。

## 真机自测清单（合 PR 前至少跑一遍）

- 冷启 → 载入 NDS ROM → 双屏正常、触摸正常
- 载入 3DS 标题（GLES 与 Vulkan 各一次）
- 副屏连一台（WebRTC），确认帧率与按键
- 游戏内面板 →「恢复初始布局」，屏幕框与按键都能回默认

## 许可

提交即表示同意以 GPL-3.0 授权。不要提交来源不明或与 GPL 不兼容的代码/素材。
