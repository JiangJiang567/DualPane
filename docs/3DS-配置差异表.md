# DualPane 3DS 前端 vs 官方 Azahar 安卓前端：配置/初始化差异表

只读核查，没有改任何代码。目的是回答「我们的设置到底偏了多少、偏在哪」。

## 一、先纠正一个前提

查了 `src/android/app/src/main/jni/default_ini.h`（659 行）后发现：**这份默认 ini 只有键名和注释，没有值**。

- `DECLARE_KEY(x)` 只生成 `x =`，后面紧跟的是「下一个键的注释块」；
- 全文件没有任何独立的取值行（`^\s*[0-9]+\s*$` 之类一条都没有）。

所以官方安卓前端首次启动时，`ReadSetting` 读到的都是空值 → 解析失败 → **保留 Settings 结构体默认值**。
exception 只有三处硬赋值（`config.cpp`）：

- `Settings::values.frame_limit = 0;`
- `init_time` 的字符串默认 `"946681277"`（2000-01-01 00:00:01）
- `pp_shader_name` / `record_frame_times` 按条件设置

**结论：官方默认 == `src/common/settings.h` 的结构体默认值。** 我们「没设 = 用默认」这条路，和官方首次安装是一致的。

（顺带纠正我上一轮的判断：`lle_modules` 官方默认也是空表，我们填「全部 false」与空表在 `AttemptLLE` 里等价——都是禁用。这一条不是隐患。）

## 二、逐项对比

| 项 | 官方生效值 | 我们的值 | 差异 |
|---|---|---|---|
| `is_new_3ds` | true | 未设 → true | 同 |
| `lle_applets` | true | 未设 → true | 同 |
| `use_virtual_sd` | true | 未设 → true | 同 |
| `region_value` | -1（AUTO，按系统区域推） | 未设 → -1 | 同 |
| `init_clock` / `init_time` | SystemTime / 946681277 | 未设 → 同 | 同 |
| `init_ticks_type` | Random | 未设 → Random | 同 |
| `apply_region_free_patch` | true | 未设 → true | 同 |
| `delay_start_for_lle_modules` | true | 未设 → true | 同 |
| `lle_modules` | 空表 | 全部 false | 等价 |
| `use_cpu_jit` | true | true | 同 |
| `cpu_clock_percentage` | 100 | 未设 → 100 | 同 |
| `resolution_factor` | 1 | **2（用户可调）** | 有意差异 |
| `antialiasing` / `texture_filter` | 0 / 自动 | 用户可调 | 有意差异 |
| `graphics_api` | 官方按设备选 GL/Vulkan | 我们强制 GL 离屏，失败退软件 | 有意差异 |
| **`frame_limit`** | **0（不限帧）** | **未设 → 100（限满速）** | **真实差异** |
| **per-game 覆盖** | 会加载 `custom/<title>.ini` | **完全不加载** | **真实差异** |
| 运行形态 | 专用线程死循环 `RunLoop` | 每帧分片循环（`kFrameTicks`×N，25ms 墙钟上限） | **真实差异** |
| GL 上下文 | 官方窗口 surface | 自建离屏 pbuffer + 线程间 current 交接 | 实质差异 |
| 服务/文件系统 | 上游原样 | 我们改过 service/cfg/ncch/内存多处 | 需回归 |

## 三、真正值得处理的三条

1. **`frame_limit` 我们没关**（官方显式设 0）。我们的帧节奏是「一次调用内按模拟时间凑够一帧」，外面再压一层 100% 限帧属于双重限速——真机上长期 fps=59.9、帧间隔 16.7~17ms 而不是 16.6，掉帧时更容易被限帧器再削一刀。改一行就能对齐。
2. **per-game 覆盖完全没做**。官方 `Config::LoadPerGameConfig(title_id)` 会读 `custom/<title>.ini`；我们连入口都没有。这条现在不影响（仓库里没有内置的 per-game ini），但它是「个别 ROM 需要特殊设置」的唯一官方逃生口，值得补。
3. **运行形态差异**（线程模型 / 帧循环 / GL 上下文）才是我们和官方最大的分歧面。动森、马里奥这类「跑着跑着停住」「遍历到野指针」的故障，往往就是时序或生命周期与官方不同构导致的，而不是某个设置项没抄。

## 四、结论与修订后的 P2

- 「配置漂移」不是瓶颈：按项对比，契约类基本一致。
- 修订后的 P2 应该改成 **「前端生命周期对齐」**：初始化/关机顺序、线程归属、帧循环与官方同构；`frame_limit`、per-game 覆盖作为两个具体补丁顺手带上。
- 兼容性的大头仍然在 P0（IPC 返回值可见）和 P1（未实现服务返回明确失败码），这两条不针对任何一款 ROM，但会同时改变所有 ROM 的失败形态。
