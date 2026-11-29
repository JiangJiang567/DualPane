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

/// A1R5G5B5 → R5G5B5A1：A 从 bit15 挪到 bit0，RGB 各左移一位
static inline unsigned short BSwap1555(unsigned short v)
{
    return (unsigned short)((v >> 15) | (v << 1));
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
