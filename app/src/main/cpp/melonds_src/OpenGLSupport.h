/*
    Copyright 2016-2026 melonDS team

    This file is part of melonDS.

    melonDS is free software: you can redistribute it and/or modify it under
    the terms of the GNU General Public License as published by the Free
    Software Foundation, either version 3 of the License, or (at your option)
    any later version.

    melonDS is distributed in the hope that it will be useful, but WITHOUT ANY
    WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
    FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.

    You should have received a copy of the GNU General Public License along
    with melonDS. If not, see http://www.gnu.org/licenses/.
*/

#ifndef OPENGLSUPPORT_H
#define OPENGLSUPPORT_H

#include <stdio.h>
#include <string.h>

#include "Platform.h"
#include "PlatformOGL.h"

#ifdef __ANDROID__
// 0.1.92：三处桌面 GL 专有接口的 GLES 等价物。
//  - glDrawBuffer：GLES 只有 glDrawBuffers（数组版）。本项目调用点全是
//    glDrawBuffer(GL_COLOR_ATTACHMENT0)，用宏等价改写，不动 7 处调用。
//  - glDepthRange / glClearDepth：GLES 只有 float 版（glDepthRangef / glClearDepthf）。
//  - GL_UNSIGNED_SHORT_1_5_5_5_REV（A1R5G5B5）GLES 完全没有，只有 5_5_5_1（R5G5B5A1）。
//    这里只做"能编译"的映射，**真正传数据的调用点必须先用 BSwap1555() 把位排好**
//    （见 GPU_OpenGL.cpp 的 BSwap1555 / GlesUpload）；只申请空间的 nullptr 调用不受影响。
static const GLenum kGlesDrawOne[1] = {GL_COLOR_ATTACHMENT0};
#define glDrawBuffer(x) glDrawBuffers(1, kGlesDrawOne)
#define glDepthRange(n, f) glDepthRangef((GLfloat)(n), (GLfloat)(f))
#define glClearDepth(d) glClearDepthf((GLfloat)(d))
#define GL_UNSIGNED_SHORT_1_5_5_5_REV GL_UNSIGNED_SHORT_5_5_5_1

/// DS 原生 16 位色是 A1B5G5R5：R 在 bit0..4、G 在 bit5..9、B 在 bit10..14、bit15 是绿的低位/掩码
/// （对照软渲染器 GPU2D_Soft::DrawPixel：r=(c&0x1F)<<1, g=((c&0x3E0)>>4)|((c&0x8000)>>15), b=(c&0x7C00)>>9）。
/// GLES 只有 R5G5B5A1（R 在 bit11..15），所以必须逐通道重排。
/// 0.1.132 之前这里写成「整字左移一位」，等于把 R 塞进 B 位、B 塞进 R 位 ——
/// 2D 调色板整体红蓝对调，表现就是「下屏（纯 2D）发蓝，上屏（3D 走自己的解码）正常」。
static inline unsigned short BSwap1555(unsigned short v)
{
    return (unsigned short)(((v & 0x001Fu) << 11)    // R: bit0..4   → 11..15
                          | ((v & 0x03E0u) << 1)     // G: bit5..9   → 6..10
                          | ((v & 0x7C00u) >> 9)     // B: bit10..14 → 1..5
                          | ((v >> 15) & 0x0001u));  // 绿低位/掩码: bit15 → 0
}
#endif

namespace melonDS::OpenGL
{

void LoadShaderCache();
void SaveShaderCache();

struct AttributeTarget
{
    const char* Name;
    u32 Location;
};


bool CompileVertexFragmentProgram(GLuint& result,
    const std::string& vs, const std::string& fs,
    const std::string& name,
    const std::initializer_list<AttributeTarget>& vertexInAttrs,
    const std::initializer_list<AttributeTarget>& fragmentOutAttrs);

bool CompileComputeProgram(GLuint& result, const std::string& source, const std::string& name);

}

#endif // OPENGLSUPPORT_H
