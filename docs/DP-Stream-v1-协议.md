# DP-Stream v1 · 副屏流协议

> 面向「非浏览器副屏客户端」的协议说明：Switch 自制软件、开源掌机、PSV，以及以后任何能发 HTTP/WebSocket 的东西。
> 目标：一个没参与过本项目的人，只看这份文档就能写出「能出画面、能点触摸」的最小客户端。
> 版本：v1.0-draft（2026-12-06，对应主机 0.1.140+lib22）

## 0. 角色与不变式

- **主机**：DualPane App（Android），跑模拟器/小游戏，产出画面与声音，接收输入。
- **客户端**：任何能发 HTTP/WS 的设备。**不需要浏览器**，也不需要 JS。
- **不变式**（改协议也不能破）：
  1. 主机不知道客户端能力时，一律按老默认走（`send=2`、双线性），绝不假设客户端能放大。
  2. 客户端必须容忍未知字段与未知帧类型，不许因为多了个字段就崩。
  3. 帧是「最新优先」，没有重传、没有序号回退；客户端落后就丢旧帧。
  4. 输入是尽力而为，主机可因本机优先策略丢弃（见 5.1、8）。

## 1. 接口总览

| 用途 | 路径 | 传输 | 状态 |
|---|---|---|---|
| 屏幕清单 | `GET /api/screens` | HTTP JSON | 已实现 |
| 性能/发帧参数 | `GET/POST /api/perf` | HTTP form+JSON | 已实现 |
| 视口自报 | `GET /api/viewport?w=&h=` | HTTP JSON | 已实现 |
| 能力协商 | `GET /api/caps` | HTTP JSON | 已实现（C-2） |
| 帧（二进制） | `WS /ws?sid=<sid>` | WebSocket | 已实现 |
| 帧（兼容） | `GET /stream?sid=&w=&h=` | MJPEG multipart | 已实现 |
| 帧（浏览器） | `POST /api/rtc/offer?cid=&sid=` | WebRTC | 已实现 |
| 声音 | `WS /ws-audio` | WebSocket | 已实现 |
| 触摸 | `POST /api/touch` | HTTP form | 已实现 |
| 按键 | `POST /api/key` | HTTP form | 已实现 |
| 摇杆 | `POST /api/stick` | HTTP form | 已实现 |
| 对时 | `GET /api/time` | HTTP JSON | 已实现 |
| 设备席位 | `/api/device/hello`、`/api/device/role`、`/api/devices`、`/api/device/kick` | HTTP | 已实现 |
| 共享资源 | `GET /asset/<name>` | HTTP | 已实现（仅 `assets/web/` 平铺文件名） |
| 协议自测页 | `GET /caps-page` | HTML | 已实现（C-2，浏览器里走一遍 caps → 帧） |

端口默认 8080，可在主机设置页改（1024~65535）。

## 2. 启动时序

```
1. GET  /api/screens                    → 选 sid（下屏带 touch=true）
2. GET  /api/caps?w=640&h=480&dpr=1     → 拿 send/scale/q/fps/mode（缺失时退回 /api/perf）
3. WS   /ws?sid=nds.bottom              → 收 JPEG 帧
4. WS   /ws-audio                       → 收 PCM（可不开）
5. POST /api/touch | /api/key           → 回传输入
6. 每 10 秒 GET /api/perf               → 自检实际 q/send，掉线则重连
```

## 3. 能力协商

### 3.1 `GET /api/screens`

```json
{"screens":[
  {"sid":"nds.top","w":256,"h":192,"name":"上屏","touch":false},
  {"sid":"nds.bottom","w":256,"h":192,"name":"下屏","touch":true}
]}
```

- 未加载内核时返回测试图案：`{"sid":"test","w":400,"h":240,"name":"测试图案"}`。
- 3DS 上屏 400×240、下屏 320×240；宽屏模式上屏 800×240。

### 3.2 `GET /api/viewport?w=<px>&h=<px>`

副屏自报「实际能显示画面的像素框」。主机据此算放大倍率，**这是画质的关键字段**。

```json
{"w":640,"h":480,"scale":2}
```

- `scale` = `ceil(视口宽 / 帧宽)`，钳在 1~3；总像素上限 90 万（USB 有线 200 万）。
- 不设过期：大屏客户端报一次就一直有效，避免 30 秒后回落 2 倍。

### 3.3 `GET /api/perf` / `POST /api/perf`

`POST` 用 form：`fps=30&q=88&scale=1`（`scale` 只接受 1 或 2）。

```json
{"fps":30,"q":88,"vw":640,"vh":480,"scale":2,"send":2,"wire":0,"qeff":88}
```

| 字段 | 含义 |
|---|---|
| `fps` | 目标帧率（15~60） |
| `q` | 请求的 JPEG 质量（40~95） |
| `vw`/`vh` | 主机记住的副屏视口 |
| `scale` | 主机按视口算出的放大倍率（1~3） |
| `send` | **主机发帧方式**：1 = 直发原生，2 = 主机先 2× 放大（默认，老行为） |
| `wire` | 1 = 判定为 USB/有线对端（画质优先 q≥92、像素上限 200 万） |
| `qeff` | 实际生效的 JPEG 质量 |

### 3.4 `GET /api/caps`（已实现，C-2）

```json
{
  "client": "switch-nro",
  "ver": "1.0",
  "w": 960, "h": 720, "dpr": 1,
  "max_fps": 30,
  "decoder": "jpeg",
  "audio": ["pcm_s16le_48k"],
  "sharp": ["nearest", "unsharp3x3", "fsr1"]
}
```

响应（主机建议值）：

```json
{"ok":true,"sid":"nds.bottom","send":1,"scale":3,"q":88,"fps":30,"mode":"nearest",
 "audio":"pcm_s16le_48k","wire":0,"vw":960,"vh":720,"frameW":320,"frameH":240,"applied":true}
```

| 字段 | 含义 |
|---|---|
| `send` | 声明了 `decoder` 的客户端回 1（主机直发原生）；未声明则沿用当前全局值（默认 2） |
| `scale` | 按这块屏的字面尺寸与视口算的倍率（`pickScale(frameW, frameH)`） |
| `mode` | `fsr1` / `unsharp3x3` / `nearest` / `bilinear`，按 `sharp` 声明与倍率挑一个 |
| `audio` | 声明 `audio` 后回 `pcm_s16le_48k`，否则空串 |
| `applied` | 只有带 `apply=1` 才为 true：主机顺手 `setSendScale` + `setPerf` |

规则：
- 字段缺失 = 不支持；主机不认识 `client` 就退回 3.3 的老参数，不报错。
- **默认只建议不落盘**（`apply` 缺省 0）——一块副屏不该改掉别的副屏的发帧方式。
- `sid` 支持别名：`bottom`/`touch` = 当前可触摸屏，`top`/`main` = 主屏（单屏模式用）。

## 4. 帧通道

### 4.1 WebSocket `/ws?sid=<sid>`（推荐给原生客户端）

- 一条 WebSocket **binary** 消息 = **一整帧 JPEG**（`FF D8 … FF D9`），没有额外头、没有分片约定（若用分片，客户端按 WS 规范自行拼完再解）。
- 只在画面变化时发；同一帧不会重复推。
- 客户端必须自己维护「最后一帧」并持续重绘，否则静态画面会闪黑。
- 帧率上限由主机 `fps` 控制；客户端若解不过来，本地丢帧但**不要**断开连接。
- 断开后 1 秒重连同 URL 即可，服务端无会话状态需要恢复。

### 4.2 MJPEG `GET /stream?sid=&w=&h=`

```
HTTP/1.1 200 OK
Content-Type: multipart/x-mixed-replace; boundary=dpframe
Cache-Control: no-cache, no-store
Connection: close

--dpframe
Content-Type: image/jpeg
Content-Length: 13842

<13842 字节 JPEG>
--dpframe
...
```

- 每帧前必须有 `--dpframe` 与两个头；帧后跟 CRLF。
- `w`/`h` 是视口像素，等价于 3.2 的自报。
- 弱设备优先用 4.1：WS 不用解析 multipart，省一坨 CPU。

### 4.3 帧尺寸与质量

- `send=1`：直接压原生帧（3DS 上屏 400×240 / 下屏 320×240 / NDS 256×192），带宽约为 2× 的 1/4。
- `send=2`：主机先 2× 平滑放大再压（老行为，浏览器端的既有体验）。
- 质量：无线 88，USB 有线自动抬到 ≥92。**宁可降帧率也不降 q**——块效应是「糊」的主因。
- 总像素上限：90 万（无线）/ 200 万（有线）。

### 4.4 WebRTC（可选，只给浏览器）

- `POST /api/rtc/offer?cid=<客户端id>&sid=<sid>`，body 为 SDP offer，响应为 SDP answer；失败 503 `rtc error`。
- 码率 = 像素数 × 系数 0.6 × fps，下限 1.5 Mbps、上限 8 Mbps。
- 原生客户端**不建议**实现：SDP/ICE/DTLS 的成本远大于收益，WS JPEG 已经够。

## 5. 声音 `/ws-audio`

- 握手同普通 WS。连接后第一条是 **text** 消息：

```json
{"rate":48000,"ch":2}
```

- 之后每条 **binary** 消息是裸 PCM：**16-bit 小端、双声道交错**，每包 1024 帧（4096 字节）。
- 主机内部统一重采样到 48 kHz；`rate` 恒为 48000，客户端按此初始化音频设备即可。
- 建议客户端缓冲 60~120 ms 再送声卡，网络抖动时丢包而不拖时间轴。

## 6. 输入回传

### 6.1 触摸 `POST /api/touch`

`Content-Type: application/x-www-form-urlencoded`

```
x=0.5123&y=0.4410&action=move&sid=nds.bottom
```

| 字段 | 说明 |
|---|---|
| `x`/`y` | **归一化 0~1**，原点左上角，按「下屏当前画面」算 |
| `action` | `move`（按下/拖动）/ `up`（抬起） |
| `sid` | 缺省为主机当前可触摸屏 |

响应：`{"ok":true}`；若本机刚碰过触摸（60 ms 去重窗口）或「副机接管」关闭，返回 `{"ok":true,"skipped":1}`——**不是错误**，客户端不必重试。

### 6.2 按键 `POST /api/key`

```
mask=1025&cid=pad1
```

- `mask` 是**当前按下的全部键**的位掩码（每次发全量，不是增量）。
- 位序与 melonDS 一致：

| 位 | 键 | 位 | 键 |
|---|---|---|---|
| 0 (1) | A | 6 (64) | Up |
| 1 (2) | B | 7 (128) | Down |
| 2 (4) | Select | 8 (256) | R |
| 3 (8) | Start | 9 (512) | L |
| 4 (16) | Right | 10 (1024) | X |
| 5 (32) | Left | 11 (2048) | Y |

- `cid`：同一客户端的固定 id（建议 `pad<slot>` 或设备名），主机按 cid 记录，**10 秒内有心跳才计入并集**，掉线自动松键。
- 客户端必须每 ≤5 秒发一次当前 mask（哪怕没变化），否则长按会被判为松手。

### 6.3 摇杆 `POST /api/stick`

```
cx=-1..1&cy=-1..1
```

NDS 无摇杆，内核自己忽略；3DS 走 Circle Pad。手感参数在主机 `/api/settings`（`dz` 死区、`sm` 平滑）。

### 6.4 WebRTC 数据通道（仅浏览器）

```json
{"t":"key","m":1025}
{"t":"touch","x":0.51,"y":0.44,"a":"move"}
```

原生客户端不用实现，和 6.1/6.2 等价。

### 6.5 设备席位

| 接口 | 用途 |
|---|---|
| `POST /api/device/hello` | 上线报到，主机在设备列表里显示 |
| `POST /api/device/role` | 设角色（只读/可触摸/手柄席位） |
| `GET /api/devices` | 列在线设备 |
| `POST /api/device/kick?id=` | 主机踢掉某台 |

## 7. 客户端实现要点

**三件事，别无其他**：拉帧 → 解码 → 按整数倍放大上屏。

| 设备 | 分辨率 | 下屏 320×240 最佳倍率 | 建议 |
|---|---|---|---|
| Switch（掌机） | 1280×720 | 3×（960×720 满高） | 最近邻 + 可选 RCAS |
| 开源掌机（RK3326/3566） | 640×480 | 2×（满屏） | 2× 最近邻；720×480 屏走 unsharp |
| PSV | 960×544 | 2×（640×480 四边黑边） | 2× + 轻 unsharp |
| 手机/平板 | 视机型 | `pickScale()` 钳 1~3 | 已有浏览器实现 |

- 解码用 libjpeg-turbo（`jpeg_mem_src` + `jpeg_read_header`，直接读进 RGBA/BGRA 纹理）。
- 放大优先「整数倍最近邻 + 居中黑边」：像素风的字和框线最干净；非整数屏再做锐化（3×3 中心核 unsharp，或移植 FSR1 的 EASU+RCAS，MIT 许可）。
- 顺序必须是**先去块再锐化**，否则 JPEG 8×8 边界会被描成亮线。
- 双缓冲：一帧在画、一帧在解；解不过来就丢最旧的一帧，别排队。
- 内存参考：640×480 BGRA = 1.2 MB/帧，双缓冲 + JPEG 缓冲 3 MB 足够，Switch applet 模式也没压力。

## 8. 错误与超时

| 现象 | 含义 | 客户端动作 |
|---|---|---|
| `{"ok":true,"skipped":1}` | 输入被主机本机优先策略忽略 | 忽略，不重试 |
| 503 `rtc error` | WebRTC 协商失败（无网/被顶掉） | 退回 WS 或 MJPEG |
| WS 主动关闭 | 主机切屏/换内核/重启服务 | 1 秒后重连，重新 `GET /api/screens` |
| `/api/*` 404 | 固件版本太老，没有该接口 | 按 3.3 老参数工作 |
| 连续 3 秒无帧且 WS 未断 | 画面静止（主机不重发同帧） | 保持最后一帧，不要重连 |

## 9. 兼容规则

- 只增字段，不改含义；删字段视为破坏性变更，必须升 `v2`。
- 客户端能力缺失 → 主机走老默认（`send=2`、`q=88`、`fps=30`）。
- 主机发现客户端 `max_fps` 明显低于自身目标时，按客户端值发；**不主动降 q**。

## 10. 验收清单（写完客户端先过这五条）

```bash
# 1. 屏幕清单
curl -s http://<主机IP>:8080/api/screens

# 2. 当前发帧参数
curl -s "http://<主机IP>:8080/api/perf"

# 3. 切原生 1×（临时）
curl -s "http://<主机IP>:8080/api/perf?scale=1"

# 4. 点下屏正中央（归一化 0.5/0.5）
curl -s -d "x=0.5&y=0.5&action=move&sid=nds.bottom" http://<主机IP>:8080/api/touch

# 5. 收 30 帧看能不能解（websocat 或自写）
websocat ws://<主机IP>:8080/ws?sid=nds.bottom > /tmp/frames.bin
```

- 画面：静态画面不闪黑、动起来不掉帧、边缘无块效应亮边。
- 输入：`/api/touch` 点位与画面一致（不是镜像、不是偏移）；长按按键不掉（每 5 秒心跳）。
- 音频：`/ws-audio` 首条是 `{"rate":48000,"ch":2}`，随后解码无爆音。
- 弱网：把主机帧率降到 20，画面应更稳而不是更糊。

## 11. 与本文档相关的待做项

| 编号 | 内容 | 状态 |
|---|---|---|
| C-1 | 本文档 | 已出稿（v1.0-draft） |
| C-2 | 主机 `/api/caps` + `sid=bottom/top` 别名 + `/caps-page` 自测页 | 已做（0.1.141+lib23） |
| C-3 | Switch 客户端（3× 整数） | 待做 |
| C-4 | 开源掌机客户端（SDL2，2× / 锐化） | 待做 |
| C-5 | PSV 客户端（2× + HUD） | 待做 |
| C-6 | 反向输入统一（key/touch 消息合并） | 待做 |
