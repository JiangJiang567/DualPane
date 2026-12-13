# 第三方组件与许可声明

DualPane 本体按 **GPL-3.0**（见 `LICENSE`）发布，跟随上游模拟器内核的许可。
下面列出随仓库/APK 一起分发的第三方组件及其许可，二次分发时请保留本文件。

## 模拟器内核

| 组件 | 用途 | 许可 | 位置 |
|---|---|---|---|
| Azahar（Citra 衍生） | 3DS 内核 | GPL-3.0（`LICENSE.txt` 原文在 `E:\Refs\azahar`） | 预编译进 `app/src/main/jniLibs/arm64-v8a/libdualpane3ds.so`、`libdualpane3ds_vk.so` |
| melonDS | NDS 内核 | GPL-3.0 | 源码 vendored 在 `app/src/main/cpp/melonds_src`，编入 `libdualpane.so` |
| libretro FCEUmm | NES/FC 复古内核 | GPL-2.0 | 编入 `libdualpane_nes.so` |
| libretro Snes9x | SFC 复古内核 | Snes9x License（**禁止商业分发**） | 编入 `libdualpane_snes.so` |
| libretro mGBA（或同类） | GBA 复古内核 | 见上游 `COPYING` | 编入 `libdualpane_gba.so` |

melonDS vendored 目录内还包含若干子组件，各有独立许可，原文保留在源码树里：

- `melonds_src/blip-buf/license.txt`（LGPL）
- `melonds_src/dolphin/license_dolphin.txt`
- `melonds_src/fatfs/LICENSE.txt`
- `melonds_src/teakra/LICENSE`
- `melonds_src/tiny-AES-c/unlicense.txt`

## Java / Android 依赖

| 依赖 | 用途 | 许可 |
|---|---|---|
| `org.webrtc:google-webrtc` | 副屏 WebRTC 推流 | BSD-3-Clause（WebRTC 项目） |
| `com.google.zxing:core` | 主机页二维码 | Apache-2.0 |
| `com.google.android.gms:play-services-litert` | M1 画质实验室的 LiteRT 桩类 | Android SDK 条款 / Apache-2.0 |

## 分发注意

1. **不含游戏内容**：仓库不包含任何 ROM、BIOS、3DS 密钥、title key 或种子库。用户需自备合法 dump 的文件。
2. **Snes9x 的非商业条款**：若要商业分发（含收费应用、应用商店付费版），需先替换 SFC 内核或取得授权。
3. **签名**：公开仓库不包含签名私钥。自行构建需在 `gradle.properties` 里配置自己的 keystore；沿用官方 APK 升级必须使用同一签名。
4. 修改后的源码分发需按 GPL-3.0 提供对应源码（本仓库即是）。
