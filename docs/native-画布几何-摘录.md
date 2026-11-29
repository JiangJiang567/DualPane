# 3DS 画布几何：native 源码摘录

> 摘录自 `E:\Refs\azahar\src\dualpane_agent\jni_3ds.cpp`（62,596 字节 / 1,400 行）与
> `E:\Refs\azahar\src\dualpane_agent\dualpane_stage.h`。行号为 2026-11-28 20:13 那份文件的真实行号。
> 全文两份原文件随本摘录一起交付，本文件只解释「哪段决定画幅、谁在用它」。

---

## 一、两个结构 + 一个函数：ComputeCanvas 是画幅的唯一出口

### 1.1 `ScreenGeom`（第 398–406 行）

```cpp
/// 【0.1.57 单视口】一块屏的几何：源纹理尺寸 → 显示尺寸（含旋转，含内部倍率）→ 画布内偏移。
/// 旋转和镜像的判定只在这里做一次，抓帧布局 / frameCopy 切片 / Java 摆放全部读这一份，
/// 不再各自写死 400 和 320。
struct ScreenGeom {
    u32 src_w = 0;
    u32 src_h = 0;
    u32 dst_w = 0;
    u32 dst_h = 0;
    u32 x = 0;
    u32 y = 0;
    bool rotate90 = false; // 是否转了 90°/270°（dst 的宽高与源互换）
};

struct CanvasGeom {
    u32 width = 0;
    u32 height = 0;
    ScreenGeom screen[2]; // 0 上屏 / 1 下屏
};
```

### 1.2 `ComputeCanvas()`（第 414–460 行，全文）

```cpp
CanvasGeom ComputeCanvas() {
    const u32 f = static_cast<u32>(std::max(1, std::min(4, g_quality)));

    CanvasGeom g{};
    for (int i = 0; i < 2; ++i) {
        u32 sw = 0;
        u32 sh = 0;
        if (g_loaded) {
            Sys().GPU().Renderer().QueryScreenSourceSize(i, sw, sh);
        }
        if (sw == 0 || sh == 0) {
            sw = (i == 0) ? 400u : 320u;
            sh = 240u;
        }
        const bool portrait = sh > sw;
        // 【0.1.60】布局决定画幅，旋转档只决定方向：
        // 横屏布局 + 纵向源一定转成 800×480 / 640×480 横画幅，哪怕旋转档停在「不转」。
        const bool rotate90 = dphook::ScreenRotate90(portrait);
        g.screen[i].src_w = sw;
        g.screen[i].src_h = sh;
        g.screen[i].rotate90 = rotate90;
        g.screen[i].dst_w = (rotate90 ? sh : sw) * f;
        g.screen[i].dst_h = (rotate90 ? sw : sh) * f;
    }

    // 纵向屏上下串（手机上竖着看两块屏最舒服），横向屏左右并排
    const bool stack = g.screen[0].dst_h > g.screen[0].dst_w;
    if (stack) {
        g.width = std::max(g.screen[0].dst_w, g.screen[1].dst_w);
        g.height = g.screen[0].dst_h + g.screen[1].dst_h;
        g.screen[0].y = 0;
        g.screen[1].y = g.screen[0].dst_h;
        for (int i = 0; i < 2; ++i) {
            g.screen[i].x = (g.width - g.screen[i].dst_w) / 2;
        }
    } else {
        g.screen[0].x = 0;
        g.screen[1].x = g.screen[0].dst_w;
        g.width = g.screen[0].dst_w + g.screen[1].dst_w;
        g.height = std::max(g.screen[0].dst_h, g.screen[1].dst_h);
        for (int i = 0; i < 2; ++i) {
            g.screen[i].y = (g.height - g.screen[i].dst_h) / 2;
        }
    }
    return g;
}
```

**它做了什么**：问渲染器要每屏的**真实源纹理尺寸**（拿不到才回落到 400×240 / 320×240），
按 `ScreenRotate90()` 决定是否转 90°，乘上内部倍率 `f`（1–4x）得到显示尺寸，
最后把两块屏拼成一块画布：**纵向就上下串（水平居中），横向就左右并排（垂直居中）**。

**它的两个隐含后果**（接手时容易踩）：

1. 画布**没有缝**——两屏紧贴，`y = 上屏高`。项目里 `AdjustBus` 那个 `screen_gap`（默认 20）
   在 Java 侧摆矩形时才起作用，内核画布里并没有这个缝。
2. 画布尺寸**随内部倍率变**：1x 时横屏画布 = 800×480，2x 时 = 1600×960。
   而 Java 面板的 800×980 是上游风格的**抽象逻辑画布**，与内核画布不是同一套坐标。
   **这就是「面板参数与实际长宽不对应」的结构性根因**：两套画布，两套比例，靠 `logicSx/logicSy` 折算。

### 1.3 `CaptureLayout()`（第 463–480 行）

把 `CanvasGeom` 翻译成上游的 `Layout::FramebufferLayout`，交给 `renderer.RequestScreenshot()`
（在 RunLoop 的 SwapBuffers 里真正执行 `glReadPixels`）。读回缓冲 `g_cap` 的大小
= `lay.width * lay.height * 4`，即每帧 ≈2.7MB（1x）。

---

## 二、旋转与镜像：判定集中在 `dualpane_stage.h`

```cpp
extern std::atomic<int> screen_rotate;      // 0 不转 / 1 顺时针 / 2 逆时针 / 3 自动
extern std::atomic<bool> screen_flip;       // u 轴取反（镜像）
extern std::atomic<bool> layout_landscape;  // 当前布局要不要竖画幅

// 旋转判定的唯一入口（0.1.60）：布局决定「画幅」，旋转档只决定「方向」
inline bool ScreenRotate90(bool source_portrait) {
    const int mode = screen_rotate.load();
    if (mode == 1 || mode == 2) {
        return true;                            // 显式档强制转
    }
    return source_portrait && layout_landscape.load();
}

inline bool ScreenRotateCCW() {
    const int mode = screen_rotate.load();
    if (mode == 1) return false;                // 显式顺时针
    if (mode == 2) return true;                 // 显式逆时针
    return layout_landscape.load();             // 布局驱动：默认左转
}
```

**规则一句话**：要竖画幅的布局（横屏 / 单上 / 单下）+ 纵向源 → 一定转 90°；
竖屏布局保持源方向；显式顺/逆时针是兜底手拨。方向默认**逆时针（左转）**。

---

## 三、谁在读它（改动影响面）

| 位置 | 行号 | 用途 |
|---|---|---|
| `CaptureLayout()` | 463 | 决定读回画布尺寸与两屏矩形 → `glReadPixels` 的目标 |
| `CapBrightnessSummary()` | 503 | 黑屏排查：按同一几何统计两屏亮度与非黑占比 |
| `nativeSetScreenRotate/Flip/LayoutLandscape` | 1145/1151/1157 | Java 下发三个开关（每帧读，实时生效） |
| `nativeRotation()` | 1165 | 告诉 Java「当前是否转了 90°、哪个方向」，用于触摸反算 |
| `nativeGeometry()` | 1186 | 输出自检行 `上屏A×B→C×D@x,y … 画布W×H 旋转… 镜像…` |
| `nativeScreenDims()` | 1210 | 返回每屏**显示尺寸**（已含旋转与倍率） |
| `nativeFrameCopy()` | 1234 | 从 `g_cap` 切出该屏区域并**上下翻转**（`glReadPixels` 是自下而上的） |

**约定**：Java 侧（`EmulatorActivity.layoutScreens()`）拿 `nativeScreenDims()` 的返回值当源尺寸，
再用 `AdjustBus` 的矩形决定摆在屏幕哪里。所以**内核只负责「一块画布里装了什么」，
Java 只负责「这块画布丢进屏幕的哪个矩形」**——两层职责不要互相掺。

---

## 四、如果你要改「尺寸和实际对不上」

不要动 `ComputeCanvas`（它是对的：它是按渲染器真实源尺寸算的）。可选的两条路：

1. **让 Java 少折一次**：把内核画布的实际像素尺寸（`nativeScreenDims`）直接当源，
   面板里显示「真实像素」，不再用 800×980 抽象画布 → 名字和数立刻自洽，但要重写面板语义。
2. **canonical present pass**（方案文档 §7 的 0.1.63 阶段，至今未实现）：
   每屏先按矩阵转正画进独立 FBO，主机/推流/预览/截图读同一张纹理，
   此后「读回 + 切片 + Java 摆放」不再有第二套几何，这类问题从根上消失。

第二条是根治，但要碰渲染层；第一条改动小但会改面板口径。二选一之前，
先用「同一帧截图 + 当场导出的 `layout-export-*.json`」做一次对照，把差异定位到
「内核画布 ↔ Java 矩形」哪一层，别继续盲调。
