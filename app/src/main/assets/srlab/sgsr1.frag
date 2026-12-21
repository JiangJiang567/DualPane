#version 300 es
//============================================================================================================
// Snapdragon Game Super Resolution v1 (SGSR1) - GLES 3.0 fragment shader
// Copyright (c) 2025, Qualcomm Innovation Center, Inc. All rights reserved.
// SPDX-License-Identifier: BSD-3-Clause
// Source: https://github.com/SnapdragonGameStudios/snapdragon-gsr
//         sgsr/v1/include/glsl/sgsr1_shader_mobile.frag
// 完整原文见同目录 SGSR1-LICENSE.txt。本文件仅把 #version 提到首行（GLES 要求），算法未改。
//============================================================================================================
precision mediump float;
precision highp int;

// OperationMode: RGBA=1 / RGBY=3 / LERP=4.  M1 用 RGBA=1。
#define OperationMode 1
#define EdgeThreshold 8.0/255.0
#define EdgeSharpness 2.0

uniform highp vec4 ViewportInfo[1];   // [0].xy = 1/输入宽,1/输入高 ; [0].zw = 输入宽,输入高
uniform mediump sampler2D ps0;        // 低分辨率输入纹理

layout(location=0) in highp vec4 in_TEXCOORD0;
layout(location=0) out vec4 out_Target0;

float fastLanczos2(float x) {
    float wA = x-4.0;
    float wB = x*wA-wA;
    wA *= wA;
    return wB*wA;
}

vec2 weightY(float dx, float dy, float c, float std) {
    float x = ((dx*dx)+(dy*dy))*0.55 + clamp(abs(c)*std, 0.0, 1.0);
    float w = fastLanczos2(x);
    return vec2(w, w*c);
}

void main() {
    // mode 必须是「常量整型表达式」：GLSL ES 3.00 规定 textureGather 的 comp 参数
    // 只能是常量，用普通 int 变量在严格驱动上会编译失败。官方桌面版是常量，
    // 这里补 const 使其符合 ES 3.00 规范，算法与取值均未改。
    const int mode = OperationMode;
    float edgeThreshold = EdgeThreshold;
    float edgeSharpness = EdgeSharpness;
    vec4 color;
    if (mode == 1)
        color.xyz = textureLod(ps0, in_TEXCOORD0.xy, 0.0).xyz;
    else
        color.xyzw = textureLod(ps0, in_TEXCOORD0.xy, 0.0).xyzw;

    highp float xCenter = abs(in_TEXCOORD0.x + -0.5);
    highp float yCenter = abs(in_TEXCOORD0.y + -0.5);

    if (mode != 4) {
        highp vec2 imgCoord = ((in_TEXCOORD0.xy * ViewportInfo[0].zw) + vec2(-0.5, 0.5));
        highp vec2 imgCoordPixel = floor(imgCoord);
        highp vec2 coord = (imgCoordPixel * ViewportInfo[0].xy);
        vec2 pl = (imgCoord + (-imgCoordPixel));
        vec4 left = textureGather(ps0, coord, mode);
        float edgeVote = abs(left.z - left.y) + abs(color[mode] - left.y) + abs(color[mode] - left.z);
        if (edgeVote > edgeThreshold) {
            coord.x += ViewportInfo[0].x;
            vec4 right = textureGather(ps0, coord + highp vec2(ViewportInfo[0].x, 0.0), mode);
            vec4 upDown;
            upDown.xy = textureGather(ps0, coord + highp vec2(0.0, -ViewportInfo[0].y), mode).wz;
            upDown.zw = textureGather(ps0, coord + highp vec2(0.0,  ViewportInfo[0].y), mode).yx;
            float mean = (left.y + left.z + right.x + right.w) * 0.25;
            left = left - vec4(mean);
            right = right - vec4(mean);
            upDown = upDown - vec4(mean);
            color.w = color[mode] - mean;
            float sum = (((((abs(left.x)+abs(left.y))+abs(left.z))+abs(left.w))
                        + (((abs(right.x)+abs(right.y))+abs(right.z))+abs(right.w)))
                        + (((abs(upDown.x)+abs(upDown.y))+abs(upDown.z))+abs(upDown.w)));
            float std = 2.181818/sum;
            vec2 aWY = weightY(pl.x,   pl.y+1.0, upDown.x, std);
            aWY += weightY(pl.x-1.0, pl.y+1.0, upDown.y, std);
            aWY += weightY(pl.x-1.0, pl.y-2.0, upDown.z, std);
            aWY += weightY(pl.x,     pl.y-2.0, upDown.w, std);
            aWY += weightY(pl.x+1.0, pl.y-1.0, left.x, std);
            aWY += weightY(pl.x,     pl.y-1.0, left.y, std);
            aWY += weightY(pl.x,     pl.y,     left.z, std);
            aWY += weightY(pl.x+1.0, pl.y,     left.w, std);
            aWY += weightY(pl.x-1.0, pl.y-1.0, right.x, std);
            aWY += weightY(pl.x-2.0, pl.y-1.0, right.y, std);
            aWY += weightY(pl.x-2.0, pl.y,     right.z, std);
            aWY += weightY(pl.x-1.0, pl.y,     right.w, std);
            float finalY = aWY.y/aWY.x;
            float maxY = max(max(left.y, left.z), max(right.x, right.w));
            float minY = min(min(left.y, left.z), min(right.x, right.w));
            finalY = clamp(edgeSharpness*finalY, minY, maxY);
            float deltaY = finalY - color.w;
            deltaY = clamp(deltaY, -23.0/255.0, 23.0/255.0);  // smooth high contrast input
            color.x = clamp((color.x + deltaY), 0.0, 1.0);
            color.y = clamp((color.y + deltaY), 0.0, 1.0);
            color.z = clamp((color.z + deltaY), 0.0, 1.0);
        }
    }
    color.w = 1.0;  // assume alpha channel is not used
    out_Target0.xyzw = color;
}
