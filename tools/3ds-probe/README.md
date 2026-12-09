# DualPane 3DS 探针（第一步：带宽测量）

这条不是客户端，是个**判据工具**：在 3DS 上只做一件事——连上 `/stream`，把收到的字节数和帧数报出来。

画面一帧都不解、不显示。因为它要回答的问题是"这台机器的 Wi-Fi 到底能拉多少"，而不是"能不能画出来"。带宽不够，后面双屏、输入、手柄映射全是空谈。

---

## 一、前提（用户侧的事，我们绕不过）

3DS 跑 homebrew 必须已经在 **CFW** 上（boot9strap + Luma3DS）。没做过的先做这一步，这跟本项目无关，但跳不过。

装好 CFW 后，`.3dsx` 放到 SD 卡 `sd:/3ds/` 下，用 hbmenu 或 FBI 启动。

---

## 二、构建

需要 devkitPro（`devkitARM` + `libctru` + `3dstools`）。Linux/macOS 上：

```bash
# 一次装好
sudo dkp-pacman -S 3ds-dev

# 每次开新终端
export DEVKITPRO=/opt/devkitpro
export DEVKITARM=$DEVKITPRO/devkitARM
export PATH=$DEVKITPRO/tools/bin:$DEVKITARM/bin:$PATH

cd tools/3ds-probe
make
# 产物：dp3dsprobe.3dsx
```

Windows 上用 devkitPro 的 msys2 发行版，命令一样（路径换成 `C:\devkitPro`）。

**Makefile 说明**：这是精简版，只做「编译 → 链接 → 3dsxtool 打包」。如果它在你机器上报错（模板版本差异），直接用官方模板覆盖，只保留我们的 `source/main.c`：

```bash
cp -r $DEVKITPRO/templates/3ds/. .
rm -f source/template.c
# 改 TARGET / APP_TITLE，然后 make
```

---

## 三、跑之前改两个常量

`source/main.c` 顶部：

```c
#define HOST_IP    "192.168.1.8"   /* 改成主机（跑 DualPane 的 Android）的 IP */
#define STREAM_SID "3ds.top"       /* 先只拉上屏这一路 */
#define MAX_FPS    10              /* 让主机压到 10fps，别拿 30fps 试，只会得出「不可能」 */
```

主机 IP 在主机 App 状态栏那行「副屏打开浏览器访问：http://x.x.x.x:8080/rtc-page」里就能看到。

---

## 四、看什么

跑起来屏幕上每 500ms 刷新一次：

```
DualPane 3DS probe
192.168.1.8:8080  3ds.top

total  : 1843200 B (1800.0 KB) in 20.0 s
avg    : 736.1 kbps  (92.0 KB/s)
window : 500 ms  ->  752.0 kbps  12 frames  24.0 fps
frames : 240 total (--dpframe)
```

重点看三个数：

| 数 | 含义 | 参考线 |
|---|---|---|
| `HTTP:` 第一行 | 必须是 `HTTP/1.1 200 OK` | 4xx/5xx 说明 `/stream` 路由没命中或 sid 写错 |
| `window fps` | 实际到手的帧率 | **≥ 8** 单路才算能用；< 5 基本没戏 |
| `avg` | 实际吞吐 | **≥ 800 kbps** 才有戏；持续低于 300 kbps 说明 3DS 的 Wi-Fi 或主机侧被限了 |

`MAX_FPS 10` 的情况下 `window fps` 应该接近 10。如果只有 2～3，说明**不是主机限的，是带宽或解码前的网络栈卡住**——这就是结论，不用再往下做。

---

## 五、三步验证路线（跑完这步再决定要不要往下）

1. **带宽**（本工具）：只验字节与帧数。**过不了这关，后面都不做。**
2. **解码**：同一路数据，用 libjpeg 解第一帧显示到上屏。3DS 的 GSP 有硬件 JPEG 解码单元，但 libctru 没有公开 API；软解在 268MHz 的 ARM11 上解 400×240 大约 10～30ms/帧，够 10fps。
3. **双屏 + 输入**：下屏接 `3ds.bottom` 第二条连接；按键与 Circle Pad 通过 `/api/key` 回传，主机侧当一个虚拟手柄。

---

## 六、已知风险（先说清楚）

- **只有 802.11b/g**，2.4GHz，不支持 5GHz。homebrew 的 socket 栈实测吞吐常在 1～3 Mbps，双路 30fps 的 MJPEG（约 7 Mbps）**必然跑不动**，所以这个探针才先锁 10fps 单路。
- **`recv` 是阻塞的**：主机静止时（MJPEG 有整帧去重，静止不发帧）程序会卡在 `recv` 里，按 START 要等下一帧才响应。主机的 `KEEPALIVE_MS = 10 秒` 会兜底，最坏 10 秒退出。想更灵敏得自己改非阻塞 + 轮询。
- **没编译验证过**：写这个文件的机器上没有 devkitPro，`main.c` 与 `Makefile` 都按 libctru 常规写法写的，第一次 `make` 若报错按报错改（最可能出问题的是 `connect` 的地址长度参数类型和 `osGetTime` 的单位）。
- **3DS 双屏规格是上 400×240、下 320×240**，正好等于 3DS 模拟器的输出，1:1 不用缩放；投 NDS 画面要缩，会有黑边。
