# 参与 DualPane

先读 `README.md`（能做什么 / 不包含什么）和 `docs/继续开发-交接说明.md`（工程结构与进度）。

## 提 Issue 前

- 说明设备型号、Android 版本、App 版本（设置页底部）、玩的是哪个内核（NDS / 3DS / 复古）。
- 画面类问题附截图；崩溃附「诊断与日志」里导出的日志。
- **不要**贴 ROM、BIOS、密钥、title key、种子库，或它们的下载地址；这类 Issue 直接关。

## 提 PR

- 一个 PR 一件事，别把重构和功能混在一起。
- 改到 3DS 内核（Azahar 侧）必须同步更新 `docs/azahar-build-notes.md`（上游补丁清单、JNI 约定）。
- 改 UI / 行为要在 `docs/待办清单.md` 追加一节，写清「什么问题 / 怎么改的 / 真机怎么验的」，
  **只追加不覆盖**，旧记录留着当历史。
- 提交信息用中文或英文都行，写清做了什么，别只写「fix」。

## 本地构建

```bash
# JDK 17 + Android SDK 34 + NDK 26.3.11579264（仅 arm64-v8a）
./gradlew :app:assembleRelease
```

3DS 内核是预编译 `jniLibs/*.so`，改它要回 Azahar 源码树重链（见交接说明第 2 节）。
NDS（vendored melonDS）与复古内核源码在 `app/src/main/cpp/`。

## 真机自测清单（合 PR 前至少跑一遍）

- 冷启 → 载入 NDS ROM → 双屏正常、触摸正常
- 载入 3DS 标题（GLES 与 Vulkan 各一次）
- 副屏连一台（WebRTC），确认帧率与按键
- 游戏内面板 →「恢复初始布局」，屏幕框与按键都能回默认

## 许可

提交即表示同意以 GPL-3.0 授权。不要提交来源不明或与 GPL 不兼容的代码/素材。
