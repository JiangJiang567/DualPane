# DualPane 3DS 探针（第一步：带宽测量）

这条不是客户端，是个**判据工具**：在 3DS 上只做一件事——连上 `/stream`，把收到的字节数和帧数报出来。

画面一帧都不解、不显示。因为它要回答的问题是"这台机器的 Wi-Fi 到底能拉多少"，而不是"能不能画出来"。带宽不够，后面双屏、输入、手柄映射全是空谈。

**产物已经编好了**：`dist/dp3dsprobe.3dsx`（189,272 B，MD5 `1F4B4F9BD32AD9C2CB0B807C7D740E42`）。不用装 devkitPro，拷进 SD 卡就能跑。

---

## 一、怎么用（三步）

前提：3DS 已经在 **CFW** 上（boot9strap + Luma3DS），能用 Homebrew Launcher（hbmenu）。没做过得先做，这跟本项目无关，但跳不过。

1. 把 `dp3dsprobe.3dsx` 拷到 SD 卡 `sd:/3ds/` 目录（hbmenu 默认扫这里）。
2. 把 `dp-probe.ini` 拷到 **SD 卡根目录**（`sd:/dp-probe.ini`），把 `ip=` 改成主机（跑 DualPane 的那台设备）的局域网 IP。主机 IP 在主机 App 状态栏那行「副屏打开浏览器访问：http://x.x.x.x:8080/rtc-page」里就能看到。
3. 3DS 上用 hbmenu 启动 `DualPane 3DS probe`。

没有 `dp-probe.ini` 也能跑，会退回内置默认（`192.168.1.8:8080`、上屏、10fps）。

### 配置文件

```
# sd:/dp-probe.ini
ip=192.168.1.23      # 主机局域网 IP
port=8080            # 副屏服务端口，主机设置页里的「端口」
sid=top              # top=上屏，bottom=下屏
fps=10               # 让主机把这一路压到 10fps
```

`sid` 只认服务端那四个名字：`top` / `bottom` / `main` / `touch`。写别的（比如 `3ds.top`）会被服务端当成真实 sid，取不到帧。

---

## 二、看什么

界面每 500ms 刷一次：

```
DualPane 3DS probe
192.168.1.23:8080  top

total  : 1843200 B (1800.0 KB) in 20.0 s
avg    : 736.1 kbps  (92.0 KB/s)
window : 500 ms  ->  752.0 kbps  12 frames  24.0 fps
frames : 240 total (--dpframe)
```

重点看三个数：

| 数 | 含义 | 参考线 |
|---|---|---|
| `HTTP:` 第一行 | 必须是 `HTTP/1.1 200 OK` | 4xx/5xx 说明 `/stream` 没命中或 sid 写错 |
| `window fps` | 实际到手的帧率 | **≥ 8** 单路才算能用；< 5 基本没戏 |
| `avg` | 实际吞吐 | **≥ 800 kbps** 才有戏；持续低于 300 kbps 说明 3DS 的 Wi-Fi 或主机侧被限了 |

`fps=10` 的情况下 `window fps` 应该接近 10。如果只有 2～3，说明**不是主机限的，是带宽卡住了**——这就是结论，不用再往下做。

按 START 或 B 退出。

---

## 三、三步验证路线（跑完这步再决定要不要往下）

1. **带宽**（本工具）：只验字节与帧数。**过不了这关，后面都不做。**
2. **解码**：同一路数据，用 libjpeg 解第一帧显示到上屏。3DS 的 GSP 有硬件 JPEG 解码单元，但 libctru 没有公开 API；软解在 268MHz 的 ARM11 上解 400×240 大约 10～30ms/帧，够 10fps。
3. **双屏 + 输入**：下屏接第二条 `sid=bottom` 连接；按键与 Circle Pad 通过 `/api/key` 回传，主机侧当一个虚拟手柄。

---

## 四、自己重新编（可选）

产物是这台机器上用下面这套工具链编出来的（`pkg.devkitpro.org` 在国内直连 403，devkitPro 官方源装不上，是从镜像站取的旧版包手工拼起来的）：

| 件 | 版本 / 来源 |
|---|---|
| 编译器 | devkitARM r55（gcc 10.2.0、binutils），`wii.leseratte10.de/devkitPro/devkitARM/r55 (2020-07-25)/devkitARM-r55-1-linux_x86_64.pkg.tar.xz` |
| 规则与 specs | `devkitarm-rules-1.2.3`（含 `3ds_rules`、`base_rules`）、`devkitarm-crtls-1.2.1`（含 `3dsx.specs`、`armv6k/fpu/3dsx_crt0.o`） |
| 库 | libctru **v2.0.0**（新版本要 newlib 的 `__SYSCALL` 宏，r55 的 newlib 没有，编不过） |
| 打包 | `devkitPro/3dstools` 的 `3dsxtool.cpp` + `romfs.cpp` + `lodepng`，用系统 g++ 编 |

```bash
export DEVKITARM=/opt/devkitpro/devkitARM DEVKITPRO=/opt/devkitpro
export PATH=$DEVKITARM/bin:$PATH

arm-none-eabi-gcc -march=armv6k -mtune=mpcore -mfloat-abi=hard -mtp=soft \
  -specs=$DEVKITARM/arm-none-eabi/lib/3dsx.specs \
  -I$DEVKITPRO/libctru/include -O2 \
  -o dp3dsprobe.elf source/main.c \
  -L$DEVKITPRO/libctru/lib -lctru -lm

3dsxtool dp3dsprobe.elf dp3dsprobe.3dsx
```

编 libctru v2.0.0 时需要两个小补丁：`Makefile` 的 `-Werror` 改成 `-Wno-error`；`data/default_font.bin` 手工生成 `source/default_font_bin.h`（机器上没有 `bin2s`）。

---

## 五、已知风险（先说清楚）

- **没在实机上跑过**。编译通过、3DSX 头校验通过（magic `3DSX`、headerSize 32、relocHeaderSize 8、code 段 147,732 B、rodata 31,908 B、bss 18,728 B），但 API 用法是否正确只有真机知道。第一次跑若黑屏或崩溃，把现象发我，我按报错改。
- **只有 802.11b/g**，2.4GHz，不支持 5GHz。homebrew 的 socket 栈实测吞吐常在 1～3 Mbps，双路 30fps 的 MJPEG（约 7 Mbps）**必然跑不动**，所以这个探针才先锁 10fps 单路。
- **`recv` 是阻塞的**：主机画面静止时（MJPEG 有整帧去重，静止不发帧）程序会卡在 `recv` 里，按 START 要等下一帧才响应。主机的 `KEEPALIVE_MS = 10 秒` 会兜底，最坏 10 秒退出。想更灵敏得自己改非阻塞 + 轮询。
- **3DS 双屏规格是上 400×240、下 320×240**，正好等于 3DS 模拟器的输出，1:1 不用缩放；投 NDS 画面要缩，会有黑边。
