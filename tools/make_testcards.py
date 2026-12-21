# -*- coding: utf-8 -*-
"""生成画质实验室用的双屏测试卡（原创几何图案，替代原商业游戏截图）。

为什么要换：原 sample_nds_top/bottom.png 是商业游戏画面，开源仓库不能带。
而且纯几何测试卡对超分对比更有效 —— 细斜线、棋盘、圆边最容易暴露伪影。
"""
from PIL import Image, ImageDraw, ImageFont
import os

OUT = r"E:\DualPane\app\src\main\assets\srlab"

BG = (13, 13, 27)
GRID = (38, 49, 58)
GREEN = (124, 255, 155)
AMBER = (255, 196, 107)
TEXT = (232, 240, 248)


def load_font(size):
    for name in ("msyh.ttc", "msyhbd.ttc", "simhei.ttf", "arial.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except Exception:
            continue
    return ImageFont.load_default()


def draw_card(w, h, fn, title, path):
    img = Image.new("RGB", (w, h), BG)
    d = ImageDraw.Draw(img)

    # 底网格：8px 一格，用于看缩放是否吃掉细节
    for x in range(0, w, 8):
        d.line([(x, 0), (x, h)], fill=GRID, width=1)
    for y in range(0, h, 8):
        d.line([(0, y), (w, y)], fill=GRID, width=1)

    f_big = load_font(max(13, w // 26))
    f_small = load_font(max(9, w // 44))

    # 左上：8 级灰阶 + 8 色色带
    bar_w = w // 16
    grays = [0, 36, 73, 109, 146, 182, 219, 255]
    for i, g in enumerate(grays):
        d.rectangle([i * bar_w, 8, (i + 1) * bar_w - 1, 8 + h // 9], fill=(g, g, g))
    colors = [(255, 0, 0), (255, 170, 0), (255, 255, 0), (0, 200, 90),
              (0, 160, 255), (110, 90, 255), (255, 90, 200), (255, 255, 255)]
    for i, c in enumerate(colors):
        d.rectangle([i * bar_w, 12 + h // 9, (i + 1) * bar_w - 1, 14 + h // 4], fill=c)

    # 右上：四组不同间距的斜线，测锐度与摩尔纹
    x0 = w // 2 + 6
    y0 = 8
    box_h = h // 4
    seg = (w - x0) // 4
    for gi, pitch in enumerate((2, 3, 5, 8)):
        gx = x0 + gi * seg
        d.rectangle([gx, y0, gx + seg - 4, y0 + box_h], outline=GRID)
        for k in range(-box_h, seg, pitch):
            d.line([(gx + k, y0), (gx + k + box_h, y0 + box_h)], fill=AMBER, width=1)

    # 左下：同心圆，测边缘振铃
    cx, cy = w // 4, h // 4 + h // 5
    for r in range(4, min(w, h) // 5, 5):
        d.ellipse([cx - r, cy - r, cx + r, cy + r], outline=GREEN, width=1)

    # 右下：棋盘格
    chk_x0 = w // 2 + 6
    chk_y0 = h // 4 + h // 5
    cell = max(3, w // 60)
    for yy in range(chk_y0, min(h - 40, chk_y0 + h // 3), cell):
        for xx in range(chk_x0, w - 6, cell):
            if ((xx // cell) + (yy // cell)) % 2 == 0:
                d.rectangle([xx, yy, xx + cell - 1, yy + cell - 1], fill=(235, 235, 235))

    # 底部渐变，测色阶是否断带
    gy0 = h - 28
    for x in range(w):
        t = x / max(w - 1, 1)
        d.line([(x, gy0), (x, gy0 + 8)],
               fill=(int(255 * t), int(120 * (1 - t)), int(200 * t)))

    d.text((8, h - 18), title, font=f_small, fill=TEXT)
    tw = d.textlength(fn, font=f_big)
    d.text((w - 8 - tw, h - 22), fn, font=f_big, fill=GREEN)

    img.save(path)
    return path


def main():
    os.makedirs(OUT, exist_ok=True)
    a = draw_card(400, 240, "400x240", "DualPane 画质测试卡 · 上屏",
                  os.path.join(OUT, "sample_nds_top.png"))
    b = draw_card(320, 240, "320x240", "DualPane 画质测试卡 · 下屏",
                  os.path.join(OUT, "sample_nds_bottom.png"))
    for p in (a, b):
        print(p, os.path.getsize(p), "bytes")


if __name__ == "__main__":
    main()
