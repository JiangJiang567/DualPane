# DualPane

把手机 / 平板变成一台"双屏掌机"：主机跑 NDS / 3DS 模拟器，浏览器（电视、平板、另一台手机）打开副屏地址就变成第二块屏幕，画面、触摸与按键都跟着走。

当前版本 `1.0.0`（首个公开发布版），要求 Android 7.0（API 24）及以上、arm64 设备。

## 能做什么

- **NDS**：melonDS 内核，上下双屏、触摸、存档自动回写；另带 FC / SFC / GBA 复古内核。
- **3DS**：Azahar（Citra 衍生）内核，GLES / Vulkan 双后端，上屏 3D + 下屏触摸。
- **副屏**：WebRTC（默认，低延迟）或 MJPEG 两种协议；浏览器端自带虚拟按键、键盘 / 手柄遥控、抽屉菜单，扫主机页二维码即连。
- **布局**：双屏并排 / 一大一小 / 单上屏 / 单下屏 / 掌机单屏 + 两侧按键，游戏内可拖动微调；拖歪了用「恢复初始布局」一键把按键与上下屏框拉回默认。
- **输入**：屏幕虚拟键、蓝牙手柄、键盘三套都能用，主机菜单、副屏页、游戏内面板都可方向键导航 + A 确认 / B 返回。
- **工具**：即时存档、金手指、内存查看、加速、画质档、存档槽、存储管理、崩溃日志导出；3DS 侧支持补丁 / DLC 识别与 `.cci` 直读。

## 构建

需要 JDK 17、Android SDK 34、NDK `26.3.11579264`（仅 arm64-v8a）。

```bash
# 3DS 内核为预编译 so；NDS 与复古内核源码在 app/src/main/cpp/
./gradlew :app:assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`。

仓库不含任何 keystore。自建时在 `gradle.properties` 里配置自己的签名：

```properties
DUALPANE_STORE_FILE=/absolute/path/to/your.jks
DUALPANE_STORE_PASSWORD=...
DUALPANE_KEY_ALIAS=...
DUALPANE_KEY_PASSWORD=...
```

沿用官方 APK 升级必须使用同一签名，换签名只能卸载重装。

## 使用

1. 设置页「游戏与存储」选 ROM 文件或目录（需自备合法 dump）。
2. 点「打开游戏画面」进模拟器。
3. 副屏：设置页「副屏与推流」里有二维码和地址，同一局域网内用另一台设备浏览器打开。
4. 首次使用默认「简单模式」，只露日常项；密钥库、输入分工、界面布局等进阶项在「高级设置」里。

## 不包含

- 任何 ROM、BIOS、3DS 密钥、title key 或种子库；均需用户自备。
- 商业授权：SFC 内核（Snes9x）为非商业许可，商用前需替换。

## 许可

**GPL-3.0**，跟随上游 Azahar / melonDS。第三方组件及各自许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

想参与改进看 [CONTRIBUTING.md](CONTRIBUTING.md)；项目维护者发布新版本前照 [docs/发布前检查清单.md](docs/发布前检查清单.md) 走。

## 已知限制（1.0 前）

- 只支持单副屏客户端接入，多客户端后续再做。
- 部分 NDS 界面小字在非整数放大下偏软，整数倍方案仍在验证。
- 3DS 部分重负载场景（如马里奥 3D 大陆投屏）帧率仍偏低。