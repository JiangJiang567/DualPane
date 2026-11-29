# DualPane 协议 v0（M0 版本）

M0 只是把链路打通，协议是 HTTP 上的临时约定。M1 起改为 WebRTC：视频走每条屏一条轨道，控制走 data 通道，语义保持不变。

## 服务发现

M0：主机屏幕上人工读取 IP，副屏手动输入。
M1：mDNS 广播 `_dualpane._tcp`，附带 deviceId、capabilities、屏数量。

## 端点（M0）

| 方法与路径 | 用途 | 说明 |
|---|---|---|
| `GET /` | 副屏页面 | 内嵌 assets/web/index.html |
| `GET /stream` | MJPEG 流 | `multipart/x-mixed-replace`，30fps，JPEG q=70 |
| `POST /api/touch` | 触摸回传 | 表单：`panel=top&x=0.5&y=0.5&t=<ms>`，坐标归一化 0–1 |
| `GET /api/state` | 调试状态 | 返回 `{"frames":N,"clients":N,"lastTouchMs":T}` |

## 屏幕源标识（贯穿全版本）

| id | 含义 | 分辨率 |
|---|---|---|
| `nds.top` / `nds.bottom` | NDS 上/下屏 | 256×192 |
| `3ds.top` | 3DS 上屏（含左右眼） | 400×240 / 眼 |
| `3ds.bottom` | 3DS 下屏 | 320×240 |
| `3ds.top.L` / `3ds.top.R` | 上屏左右眼 | 400×240 |

## 触摸与输入

坐标一律归一化，避免不同副屏分辨率带来的换算错误：

```
副屏触摸坐标 (0–1) → 命中哪个 panel → 屏内逻辑像素 → 量化到内核坐标
```

M0 只记录坐标，不注入内核；M1 起接入注入。

## 后续（M1 目标）

- `video-<screenId>`：每屏一条视频轨，多个副屏订阅同一条轨，不重复编码
- `audio`：单条 Opus 轨，默认只在一个终端出声
- `data`：布局下发（`layout.commit`）、输入事件、心跳与租约
- 布局字段：`sid / x / y / w / h / rot / fit / z / borders`，坐标同样归一化
