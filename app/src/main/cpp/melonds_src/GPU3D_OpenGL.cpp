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

#include "GPU_OpenGL.h"

#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "NDS.h"
#include "GPU.h"

namespace melonDS
{

// 【DualPane 0.1.181】DS 多边形 attr bit14 = 「深度相等测试」。上游此处为了能跑，
// 把它退化成了 GL_LEQUAL（文件里那行 TODO 注释），于是「本该只在深度完全相等处落笔」
// 的背景/天空层会盖到更远的画面上（塞尔达两作上屏的浅蓝色块就是这么来的）。
// 这个开关由 DualPane 的 jni_bridge.cpp 定义、按 ROM 打开：
//   false = 上游行为（LEQUAL，兼容优先）
//   true  = 严格的 GL_EQUAL（语义正确，验证用）
// 同一份几何画两遍时 fZ 逐位一致，EQUAL 能命中，所以先按严格来实现。
extern bool gDualPaneDepthEqStrict;
// 【0.1.182】塞尔达上屏色块的下一组嫌疑，逐个 A/B：
//   gDualPaneNoFog  关掉雾效（雾色就是那片浅蓝；雾是按 depth+attr 在最后一遍铺的）
//   gDualPaneNoEdge 关掉边缘标记（这一遍也是最后一遍全屏绘制）
extern bool gDualPaneNoFog;
extern bool gDualPaneNoEdge;
extern int gDualPaneFogDebug;
#include <sys/system_properties.h>
extern int gDualPaneUvDbg;
// 【0.1.274-C】#163 几何/贴图侧：顶点属性插值口径。
//   1 = 仿射（屏幕线性）= NDS 硬件与软渲染的语义；
//   0 = 上游写法（透视校正，等价于现在的 fpos.xyz *= fpos.w）。
// 默认 1，可用 `adb shell setprop debug.dualpane.ndsaffine 0` 回到旧行为做 A/B。
extern int gDualPaneAffine;
// 【0.1.274-C 诊断】大面片贴图探针（默认 0）
extern int gDualPaneBigPoly;
extern int gDualPaneBigPolyLines;
// 【0.1.250】诊断探针总开关（定义在 jni_bridge.cpp，默认 0 = 不跑任何探针）
extern int gDualPaneProbe;
// jni_bridge.cpp 里的阶段日志（写 native-stage.txt，日志页可见）
extern "C" void dp_stage_line(const char* line);

// 【0.1.249 #82 修复】NDS 硬件的深度测试是「正面优先」：正面多边形用 LEQUAL（等深度时正面赢），
// 反面多边形用 LESS。上游 GL 一律用 GL_LESS，等深度就让「后画的赢」，
// 于是同一片天空的背面副本能把云盖住 —— 塞尔达片头右上那片浅色平板就是这么来的。
// 软渲染侧对应实现见 GPU3D_Soft.cpp 的 DepthTest_LessThan_FrontFacing。
static GLenum DualPaneDepthFunc(const melonDS::Polygon* p)
{
    if (p->Attr & (1 << 14))
        return gDualPaneDepthEqStrict ? GL_EQUAL : GL_LEQUAL;
    return p->FacingView ? GL_LEQUAL : GL_LESS;
}

#include "OpenGL_shaders/3DClearVS.h"
#include "OpenGL_shaders/3DClearFS.h"
#include "OpenGL_shaders/3DClearBitmapVS.h"
#include "OpenGL_shaders/3DClearBitmapFS.h"
#include "OpenGL_shaders/3DRenderVS.h"
#include "OpenGL_shaders/3DRenderFS.h"
#include "OpenGL_shaders/3DFinalPassVS.h"
#include "OpenGL_shaders/3DFinalPassEdgeFS.h"
#include "OpenGL_shaders/3DFinalPassFogFS.h"
#include <android/log.h>
#define DPGLFAIL(tag) (Platform::Log(Platform::Error, "DP-GLFAIL %s:%d %s", __FILE__, __LINE__, tag), false)

bool GLRenderer3D::BuildRenderShader(bool wbuffer)
{
    std::string wbufdef = "#define WBuffer\n";

    char shadername[32];
    snprintf(shadername, sizeof(shadername), "RenderShader%c", wbuffer?'W':'Z');

    std::string vsbuf = k3DRenderVS;
    if (wbuffer)
    {
        // shader 头是 R"SHADER(\n#version...)，不能插在第一个换行后（会跑到 #version 之前）
        auto ver = vsbuf.find("#version");
        auto pos = ver == std::string::npos ? vsbuf.find('\n') + 1 : vsbuf.find('\n', ver) + 1;
        vsbuf = vsbuf.substr(0, pos) + wbufdef + vsbuf.substr(pos);
    }

    std::string fsbuf = k3DRenderFS;
    if (wbuffer)
    {
        auto ver2 = fsbuf.find("#version");
        auto pos2 = ver2 == std::string::npos ? fsbuf.find('\n') + 1 : fsbuf.find('\n', ver2) + 1;
        fsbuf = fsbuf.substr(0, pos2) + wbufdef + fsbuf.substr(pos2);
    }

    GLuint prog;
    bool ret = OpenGL::CompileVertexFragmentProgram(prog,
        vsbuf, fsbuf,
        shadername,
        {{"vPosition", 0}, {"vColor", 1}, {"vTexcoord", 2}, {"vPolygonAttr", 3}, {"vFogZ", 4}},
        {{"oColor", 0}, {"oAttr", 1}});

    if (!ret) return DPGLFAIL("init");

    GLint uni_id = glGetUniformBlockIndex(prog, "uConfig");
    glUniformBlockBinding(prog, uni_id, 0);

    glUseProgram(prog);

    uni_id = glGetUniformLocation(prog, "CurTexture");
    glUniform1i(uni_id, 0);
    uni_id = glGetUniformLocation(prog, "Capture128Texture");
    glUniform1i(uni_id, 1);
    uni_id = glGetUniformLocation(prog, "Capture256Texture");
    glUniform1i(uni_id, 2);

    RenderShader[(int)wbuffer] = prog;

    return true;
}

void GLRenderer3D::UseRenderShader(bool wbuffer)
{
    int flags = (int)wbuffer;
    if (CurShaderID == flags) return;
    glUseProgram(RenderShader[flags]);
    CurShaderID = flags;

    RenderModeULoc = glGetUniformLocation(RenderShader[flags], "uRenderMode");
    UvDbgULoc = glGetUniformLocation(RenderShader[flags], "uDualDbg");
        // 【0.1.274-D】贴图诊断档：每 ~30 次程序切换重读一次属性，真机可免重启切档
    {
        static int uvchk = 0;
        if (uvchk <= 0)
        {
            char pv[16] = {0};
            __system_property_get("debug.dualpane.ndsuvdbg", pv);
            if (pv[0] >= '0' && pv[0] <= '7') gDualPaneUvDbg = pv[0] - '0';
            uvchk = 30;
        }
        uvchk--;
    }
    if (UvDbgULoc >= 0) glUniform1i(UvDbgULoc, gDualPaneUvDbg ? gDualPaneUvDbg : ((gDualPaneFogDebug == 2) ? 2 : 0)); // 【0.1.274-D】贴图诊断档优先，其次沿用「看纹理」
    // 【0.1.274-C】插值口径（每次切程序都设一遍，避免着色器重链后残留旧值）
    AffineULoc = glGetUniformLocation(RenderShader[flags], "uAffine");
    if (AffineULoc >= 0) glUniform1i(AffineULoc, gDualPaneAffine ? 1 : 0);
}

void SetupDefaultTexParams(GLuint tex)
{
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
}

GLRenderer3D::GLRenderer3D(melonDS::GPU3D& gpu3D, GLRenderer& parent) noexcept :
    Renderer3D(gpu3D), Parent(parent), Texcache(gpu3D.GPU, TexcacheOpenGLLoader(false))
{
    ClearBitmap[0] = new u32[256*256];
    ClearBitmap[1] = new u32[256*256];

    ScaleFactor = 0;
    BetterPolygons = false;

    // GLRenderer3D::Init() will be used to actually initialize the renderer;
    // The various glDelete* functions silently ignore invalid IDs,
    // so we can just let the destructor clean up a half-initialized renderer.
}

bool GLRenderer3D::Init()
{
    GLint uni_id;

    glEnable(GL_DEPTH_TEST);
    glEnable(GL_STENCIL_TEST);

    glDepthRange(0, 1);
    glClearDepth(1.0);

    if (!OpenGL::CompileVertexFragmentProgram(ClearShaderPlain,
            k3DClearVS, k3DClearFS,
            "ClearShaderPlain",
            {{"vPosition", 0}},
            {{"oColor", 0}, {"oAttr", 1}}))
        return DPGLFAIL("init");

    ClearUniformLoc[0] = glGetUniformLocation(ClearShaderPlain, "uColor");
    ClearUniformLoc[1] = glGetUniformLocation(ClearShaderPlain, "uDepth");
    ClearUniformLoc[2] = glGetUniformLocation(ClearShaderPlain, "uOpaquePolyID");
    ClearUniformLoc[3] = glGetUniformLocation(ClearShaderPlain, "uFogFlag");

    if (!OpenGL::CompileVertexFragmentProgram(ClearShaderBitmap,
              k3DClearBitmapVS, k3DClearBitmapFS,
              "ClearShaderBitmap",
              {{"vPosition", 0}},
              {{"oColor", 0}, {"oAttr", 1}}))
        return DPGLFAIL("init");

    ClearBitmapULoc[0] = glGetUniformLocation(ClearShaderBitmap, "uClearBitmapOffset");
    ClearBitmapULoc[1] = glGetUniformLocation(ClearShaderBitmap, "uOpaquePolyID");

    glUseProgram(ClearShaderBitmap);
    uni_id = glGetUniformLocation(ClearShaderBitmap, "ClearBitmapColor");
    glUniform1i(uni_id, 0);
    uni_id = glGetUniformLocation(ClearShaderBitmap, "ClearBitmapDepth");
    glUniform1i(uni_id, 1);

    memset(RenderShader, 0, sizeof(RenderShader));

    if (!BuildRenderShader(false))
        return DPGLFAIL("init");

    if (!BuildRenderShader(true))
        return DPGLFAIL("init");

    if (!OpenGL::CompileVertexFragmentProgram(FinalPassEdgeShader,
            k3DFinalPassVS, k3DFinalPassEdgeFS,
            "FinalPassEdgeShader",
            {{"vPosition", 0}},
            {{"oColor", 0}}))
        return DPGLFAIL("init");
    if (!OpenGL::CompileVertexFragmentProgram(FinalPassFogShader,
            k3DFinalPassVS, k3DFinalPassFogFS,
            "FinalPassFogShader",
            {{"vPosition", 0}},
            {{"oColor", 0}}))
        return DPGLFAIL("init");

    uni_id = glGetUniformBlockIndex(FinalPassEdgeShader, "uConfig");
    glUniformBlockBinding(FinalPassEdgeShader, uni_id, 0);

    glUseProgram(FinalPassEdgeShader);
    uni_id = glGetUniformLocation(FinalPassEdgeShader, "DepthBuffer");
    glUniform1i(uni_id, 0);
    uni_id = glGetUniformLocation(FinalPassEdgeShader, "AttrBuffer");
    glUniform1i(uni_id, 1);

    uni_id = glGetUniformBlockIndex(FinalPassFogShader, "uConfig");
    glUniformBlockBinding(FinalPassFogShader, uni_id, 0);

    glUseProgram(FinalPassFogShader);
    uni_id = glGetUniformLocation(FinalPassFogShader, "DepthBuffer");
    glUniform1i(uni_id, 0);
    uni_id = glGetUniformLocation(FinalPassFogShader, "AttrBuffer");
    glUniform1i(uni_id, 1);
    // 【0.1.185】雾密度诊断开关（0=正常，1=把密度当灰度铺满屏）
    FogDebugULoc = glGetUniformLocation(FinalPassFogShader, "uFogDebug");
    glUniform1i(FogDebugULoc, 0);


    memset(&ShaderConfig, 0, sizeof(ShaderConfig));

    glGenBuffers(1, &ShaderConfigUBO);
    glBindBuffer(GL_UNIFORM_BUFFER, ShaderConfigUBO);
    static_assert((sizeof(ShaderConfig) & 15) == 0);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(ShaderConfig), &ShaderConfig, GL_STATIC_DRAW);
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, ShaderConfigUBO);


    float clearvtx[6*2] =
    {
        -1.0, -1.0,
        1.0, 1.0,
        -1.0, 1.0,

        -1.0, -1.0,
        1.0, -1.0,
        1.0, 1.0
    };

    glGenBuffers(1, &ClearVertexBufferID);
    glBindBuffer(GL_ARRAY_BUFFER, ClearVertexBufferID);
    glBufferData(GL_ARRAY_BUFFER, sizeof(clearvtx), clearvtx, GL_STATIC_DRAW);

    glGenVertexArrays(1, &ClearVertexArrayID);
    glBindVertexArray(ClearVertexArrayID);
    glEnableVertexAttribArray(0); // position
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, (void*)(0));

    // init textures for the clear bitmap
    glGenTextures(2, ClearBitmapTex);

    glBindTexture(GL_TEXTURE_2D, ClearBitmapTex[0]);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8UI, 256, 256, 0, GL_RGBA_INTEGER, GL_UNSIGNED_BYTE, nullptr);

    glBindTexture(GL_TEXTURE_2D, ClearBitmapTex[1]);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_R32UI, 256, 256, 0, GL_RED_INTEGER, GL_UNSIGNED_INT, nullptr);


    glGenBuffers(1, &VertexBufferID);
    glBindBuffer(GL_ARRAY_BUFFER, VertexBufferID);
    glBufferData(GL_ARRAY_BUFFER, sizeof(VertexBuffer), nullptr, GL_DYNAMIC_DRAW);

    glGenVertexArrays(1, &VertexArrayID);
    glBindVertexArray(VertexArrayID);
    glEnableVertexAttribArray(0); // position
    glVertexAttribIPointer(0, 4, GL_UNSIGNED_SHORT, 8*4, (void*)(0));
    glEnableVertexAttribArray(1); // color
    glVertexAttribIPointer(1, 4, GL_UNSIGNED_BYTE, 8*4, (void*)(2*4));
    glEnableVertexAttribArray(2); // texcoords
    glVertexAttribIPointer(2, 2, GL_SHORT, 8*4, (void*)(3*4));
    glEnableVertexAttribArray(3); // attrib
    glVertexAttribIPointer(3, 3, GL_UNSIGNED_INT, 8*4, (void*)(4*4));
    // 【DP-A】Z 模式深度（24 位）单独一条通道，雾只吃它
    glEnableVertexAttribArray(4);
    glVertexAttribIPointer(4, 1, GL_UNSIGNED_INT, 8*4, (void*)(7*4));

    glGenBuffers(1, &IndexBufferID);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, IndexBufferID);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(IndexBuffer), nullptr, GL_DYNAMIC_DRAW);

    glGenFramebuffers(1, &MainFramebuffer);

    // color buffers
    glGenTextures(1, &ColorBufferTex);
    SetupDefaultTexParams(ColorBufferTex);

    // depth/stencil buffer
    glGenTextures(1, &DepthBufferTex);
    SetupDefaultTexParams(DepthBufferTex);

    // attribute buffer
    // R: opaque polyID (for edgemarking)
    // G: edge flag
    // B: fog flag
    glGenTextures(1, &AttrBufferTex);
    SetupDefaultTexParams(AttrBufferTex);

    Parent.OutputTex3D = ColorBufferTex;

    glEnable(GL_BLEND);
    glBlendEquationSeparate(GL_FUNC_ADD, GL_MAX);

    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    return true;
}

GLRenderer3D::~GLRenderer3D()
{
    assert(glDeleteTextures != nullptr);

    Texcache.Reset();

    glDeleteFramebuffers(1, &MainFramebuffer);
    glDeleteTextures(1, &ColorBufferTex);
    glDeleteTextures(1, &DepthBufferTex);
    glDeleteTextures(1, &AttrBufferTex);

    glDeleteVertexArrays(1, &VertexArrayID);
    glDeleteBuffers(1, &VertexBufferID);
    glDeleteVertexArrays(1, &ClearVertexArrayID);
    glDeleteBuffers(1, &ClearVertexBufferID);
    glDeleteTextures(2, ClearBitmapTex);
    delete[] ClearBitmap[0];
    delete[] ClearBitmap[1];

    glDeleteBuffers(1, &ShaderConfigUBO);

    for (int i = 0; i < 2; i++)
    {
        if (!RenderShader[i]) continue;
        glDeleteProgram(RenderShader[i]);
    }
}

void GLRenderer3D::Reset()
{
    Texcache.Reset();
    ClearBitmapDirty = 0x3;
}

void GLRenderer3D::SetBetterPolygons(bool betterpolygons) noexcept
{
    SetRenderSettings(ScaleFactor, betterpolygons);
}

void GLRenderer3D::SetScaleFactor(int scale) noexcept
{
    SetRenderSettings(scale, BetterPolygons);
}


void GLRenderer3D::SetRenderSettings(int scale, bool betterpolygons) noexcept
{
    if (betterpolygons == BetterPolygons && scale == ScaleFactor)
        return;

    // TODO set it for 2D renderer
    //CurGLCompositor.SetScaleFactor(scale);
    ScaleFactor = scale;
    BetterPolygons = betterpolygons;

    ScreenW = 256 * scale;
    ScreenH = 192 * scale;

    glBindTexture(GL_TEXTURE_2D, ColorBufferTex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, ScreenW, ScreenH, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);

    glBindTexture(GL_TEXTURE_2D, DepthBufferTex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH24_STENCIL8, ScreenW, ScreenH, 0, GL_DEPTH_STENCIL, GL_UNSIGNED_INT_24_8, NULL);
    glBindTexture(GL_TEXTURE_2D, AttrBufferTex);
    // 【DP-A】RGB → RGBA：A 通道存雾密度（1 - 密度），必须真占一个字节
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, ScreenW, ScreenH, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);

    GLenum fbassign[2] = {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1};

    glBindFramebuffer(GL_FRAMEBUFFER, MainFramebuffer);
    glFramebufferTexture(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, ColorBufferTex, 0);
    glFramebufferTexture(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, DepthBufferTex, 0);
    glFramebufferTexture(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, AttrBufferTex, 0);
    glDrawBuffers(2, fbassign);

    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    //glLineWidth(scale);
    //glLineWidth(1.5);
}


void GLRenderer3D::SetupPolygon(GLRenderer3D::RendererPolygon* rp, Polygon* polygon) const
{
    rp->PolyData = polygon;

    // render key: depending on what we're drawing
    // opaque polygons:
    // - depthfunc
    // -- alpha=0
    // regular translucent polygons:
    // - depthfunc
    // -- depthwrite
    // --- polyID
    // ---- need opaque
    // shadow mask polygons:
    // - depthfunc?????
    // shadow polygons:
    // - depthfunc
    // -- depthwrite
    // --- polyID

    rp->RenderKey = (polygon->Attr >> 14) & 0x1; // bit14 - depth func
    if (polygon->FacingView) rp->RenderKey |= 0x8000; // 【0.1.249】正面/反面要分开批（深度测试不同）
    if (!polygon->IsShadowMask)
    {
        if (polygon->Translucent)
        {
            if (polygon->IsShadow) rp->RenderKey |= 0x20000;
            else                   rp->RenderKey |= 0x10000;
            rp->RenderKey |= (polygon->Attr >> 10) & 0x2; // bit11 - depth write
            rp->RenderKey |= (polygon->Attr >> 13) & 0x4; // bit15 - fog
            rp->RenderKey |= (polygon->Attr & 0x3F000000) >> 16; // polygon ID
            if ((polygon->Attr & 0x001F0000) == 0x001F0000) // need opaque
                rp->RenderKey |= 0x4000;
        }
        else
        {
            if ((polygon->Attr & 0x001F0000) == 0)
                rp->RenderKey |= 0x2;
            rp->RenderKey |= (polygon->Attr & 0x3F000000) >> 16; // polygon ID
        }
    }
    else
    {
        rp->RenderKey |= 0x30000;
    }

    u32 textype = (polygon->TexParam >> 26) & 0x7;
    u32 texattr = (polygon->TexParam >> 16) & 0x3FF;
    if (TexEnable && (textype != 0))
        rp->RenderKey |= (0x80000 | (texattr << 20));
}
// 【0.1.243 诊断】本帧所有顶点在视口空间的 x/y 范围（每帧汇总一次）
static int gVtxMinX = 99999, gVtxMaxX = -99999, gVtxMinY = 99999, gVtxMaxY = -99999, gVtxN = 0;


u32* GLRenderer3D::SetupVertex(const Polygon* poly, int vid, const Vertex* vtx, u32 vtxattr, u32 texlayer, u32* vptr) const
{
    u32 z = poly->FinalZ[vid];
    u32 w = poly->FinalW[vid];

    u32 alpha = (poly->Attr >> 16) & 0x1F;

    // Z should always fit within 16 bits, so it's okay to do this
    u32 zshift = 0;
    while (z > 0xFFFF) { z >>= 1; zshift++; }

    u32 x, y;
    if (ScaleFactor > 1)
    {
        x = (vtx->HiresPosition[0] * ScaleFactor) >> 4;
        y = (vtx->HiresPosition[1] * ScaleFactor) >> 4;
    }
    else
    {
        x = vtx->FinalPosition[0];
        y = vtx->FinalPosition[1];
    }

    // correct nearly-vertical edges that would look vertical on the DS
    /*{
        int vtopid = vid - 1;
        if (vtopid < 0) vtopid = poly->NumVertices-1;
        Vertex* vtop = poly->Vertices[vtopid];
        if (vtop->FinalPosition[1] >= vtx->FinalPosition[1])
        {
            vtopid = vid + 1;
            if (vtopid >= poly->NumVertices) vtopid = 0;
            vtop = poly->Vertices[vtopid];
        }
        if ((vtop->FinalPosition[1] < vtx->FinalPosition[1]) &&
            (vtx->FinalPosition[0] == vtop->FinalPosition[0]-1))
        {
            if (ScaleFactor > 1)
                x = (vtop->HiresPosition[0] * ScaleFactor) >> 4;
            else
                x = vtop->FinalPosition[0];
        }
    }*/

    // 【0.1.243 诊断】顶点域统计：每帧汇总一次在下方打印
    {
        int ix = (int)(short)x, iy = (int)(short)y;
        if (ix < gVtxMinX) gVtxMinX = ix;
        if (ix > gVtxMaxX) gVtxMaxX = ix;
        if (iy < gVtxMinY) gVtxMinY = iy;
        if (iy > gVtxMaxY) gVtxMaxY = iy;
        gVtxN++;
    }

    *vptr++ = x | (y << 16);
    *vptr++ = z | (w << 16);

    *vptr++ =  (vtx->FinalColor[0] >> 1) |
              ((vtx->FinalColor[1] >> 1) << 8) |
              ((vtx->FinalColor[2] >> 1) << 16) |
              (alpha << 24);

    *vptr++ = (u16)vtx->TexCoords[0] | ((u16)vtx->TexCoords[1] << 16);

    *vptr++ = vtxattr | (zshift << 16);
    *vptr++ = texlayer;
    *vptr++ = TextureWidth(poly->TexParam) | (TextureHeight(poly->TexParam) << 16);
    // 【DP-A v3】第 8 个字：喂给雾的「深度」，与软渲染 FogZBuffer 同一口径 —— 也就是 FinalFogZ：
    // W 缓冲多边形里它是硬件深度缓冲里的归一化 W（0..0xFFFF），Z 缓冲里是 Z 公式值。
    // 早期版本分别试过 FinalFogZ 纯 Z 公式（恒饱和）与 FinalZ 原始 W（跨屏出楔形渐变），都不对。
    *vptr++ = (u32)poly->FinalFogZ[vid];

    return vptr;
}

void GLRenderer3D::BuildPolygons(GLRenderer3D::RendererPolygon* polygons, int npolys, int captureinfo[16])
{
    u32* vptr = &VertexBuffer[0];
    u32 vidx = 0;

    u32 iidx = 0;
    u32 eidx = EdgeIndicesOffset;

    u32 curtexparam = 0;
    u32 curtexpal = 0;
    GLuint curtexid = 0;
    u32 curtexlayer = (u32)-1;

    // 【0.1.274-C 诊断】本帧「最大面片」的候选（每帧只打一行，最多 400 行）
    Polygon* bigPoly = nullptr;
    s32 bigArea = -1;
    u32 bigTexID = 0, bigTexLayer = 0, bigTexPal = 0, bigTexParam = 0;

    for (int i = 0; i < npolys; i++)
    {
        RendererPolygon* rp = &polygons[i];
        Polygon* poly = rp->PolyData;

        rp->IndicesOffset = iidx;
        rp->NumIndices = 0;

        u32 vidx_first = vidx;

        u32 polyattr = poly->Attr;
        u32 texparam = poly->TexParam & ~0xC00F0000;
        u32 texpal = poly->TexPalette;

        u32 alpha = (polyattr >> 16) & 0x1F;

        u32 vtxattr = polyattr & 0x1F00C8F0;
        if (poly->FacingView) vtxattr |= (1<<8);
        if (poly->WBuffer)    vtxattr |= (1<<9);

        if ((texparam != curtexparam) || (texpal != curtexpal))
        {
            u32 textype = (texparam >> 26) & 0x7;
            if (TexEnable && (textype != 0))
            {
                // figure out which texture this polygon is going to use

                u32 texaddr = texparam & 0xFFFF;
                u32 texwidth = TextureWidth(texparam);
                u32 texheight = TextureHeight(texparam);
                int capblock = -1;
                if ((textype == 7) && ((texwidth == 128) || (texwidth == 256)))
                {
                    // if this is a direct color texture, and the width is 128 or 256
                    // then it might be a display capture
                    u32 startaddr = texaddr << 3;
                    u32 endaddr = startaddr + (texheight * texwidth * 2);

                    startaddr >>= 15;
                    endaddr = (endaddr + 0x7FFF) >> 15;

                    for (u32 b = startaddr; b < endaddr; b++)
                    {
                        int blk = captureinfo[b];
                        if (blk == -1) continue;

                        capblock = blk;
                    }
                }

                if (capblock != -1)
                {
                    if (texwidth == 128)
                    {
                        curtexid = -1;
                        curtexlayer = capblock | (((texaddr >> 5) & 0x7F) << 20);
                    }
                    else
                    {
                        curtexid = -2;
                        curtexlayer = (capblock >> 2) | (((texaddr >> 6) & 0xFF) << 20);
                    }
                }
                else
                {
                    u32* halp;
                    Texcache.GetTexture(texparam, texpal, curtexid, curtexlayer, halp);
                    curtexlayer |= 0xFFFF0000;
                }
            }
            else
            {
                // no texture
                curtexid = 0;
                curtexlayer = (u32)-1;
            }

            curtexparam = texparam;
            curtexpal = texpal;
        }

        rp->TexID = curtexid;
        rp->TexLayer = curtexlayer;
        rp->TexRepeat = (poly->TexParam >> 16) & 0xF;

        // 【0.1.274-C 诊断】记下本帧面积最大的面片（贴图/UV/顶点色全打印）
        if (gDualPaneBigPoly && poly->NumVertices >= 3)
        {
            s32 minx = 9999, maxx = -9999, miny = 9999, maxy = -9999;
            for (u32 j = 0; j < poly->NumVertices; j++)
            {
                s32 vx = poly->Vertices[j]->FinalPosition[0];
                s32 vy = poly->Vertices[j]->FinalPosition[1];
                if (vx < minx) minx = vx;
                if (vx > maxx) maxx = vx;
                if (vy < miny) miny = vy;
                if (vy > maxy) maxy = vy;
            }
            s32 area = (maxx - minx) * (maxy - miny);
            if (area > bigArea) { bigArea = area; bigPoly = poly; bigTexID = curtexid; bigTexLayer = curtexlayer; bigTexPal = texpal; bigTexParam = texparam; }
        }

        // assemble vertices
        if (poly->Type == 1) // line
        {
            rp->PrimType = GL_LINES;

            u32 lastx, lasty;
            int nout = 0;
            for (u32 j = 0; j < poly->NumVertices; j++)
            {
                Vertex* vtx = poly->Vertices[j];

                if (j > 0)
                {
                    if (lastx == vtx->FinalPosition[0] &&
                        lasty == vtx->FinalPosition[1]) continue;
                }

                lastx = vtx->FinalPosition[0];
                lasty = vtx->FinalPosition[1];

                vptr = SetupVertex(poly, j, vtx, vtxattr, curtexlayer, vptr);

                IndexBuffer[iidx++] = vidx;
                rp->NumIndices++;

                vidx++;
                nout++;
                if (nout >= 2) break;
            }
        }
        else if (poly->NumVertices == 3) // regular triangle
        {
            rp->PrimType = GL_TRIANGLES;

            for (int j = 0; j < 3; j++)
            {
                Vertex* vtx = poly->Vertices[j];

                vptr = SetupVertex(poly, j, vtx, vtxattr, curtexlayer, vptr);
                vidx++;
            }

            // build a triangle
            IndexBuffer[iidx++] = vidx_first;
            IndexBuffer[iidx++] = vidx - 2;
            IndexBuffer[iidx++] = vidx - 1;
            rp->NumIndices += 3;
        }
        else // quad, pentagon, etc
        {
            rp->PrimType = GL_TRIANGLES;

            // 【0.1.274-F】上游 BetterPolygons 的「加中心顶点 + 扇形拆分」在铺满屏的
            // 大面片（灵魂轨迹片头 CG 的整屏云层）上会把 UV 插值拆坏：屏幕上表现为
            // 三角楔形分区的拉丝/直边色块（档 7 每块梯度恒定即为证据）。上游注释也写着
            // 「拆大面片时这个误差没消掉」。故大面片退回朴素扇形，小面片仍走优化路径。
            s32 pbMinX = 9999, pbMaxX = -9999, pbMinY = 9999, pbMaxY = -9999;
            for (u32 j = 0; j < poly->NumVertices; j++)
            {
                s32 vx = poly->Vertices[j]->FinalPosition[0];
                s32 vy = poly->Vertices[j]->FinalPosition[1];
                if (vx < pbMinX) pbMinX = vx;
                if (vx > pbMaxX) pbMaxX = vx;
                if (vy < pbMinY) pbMinY = vy;
                if (vy > pbMaxY) pbMaxY = vy;
            }
            const s32 pbBigSide = 64 * ScaleFactor;
            // 【F3】判据从「宽高都超」放宽成「任一方向超」。
            // 宝可梦的云带/地板、FF3 的部分场景全是"横向长条"（实测 230×40 这类），
            // 宽够、高不够，被原来的 && 判成"小面片"，照样走中心顶点扇形拆分，
            // 于是同一类 UV 拆坏又出现（拉丝 / 整条错位 / 云变实心块）。
            // 长条在屏幕上同样是大面片，扇形拆分对它一样有害，所以改成 ||。
            bool pbBig = ((pbMaxX - pbMinX) >= pbBigSide) || ((pbMaxY - pbMinY) >= pbBigSide);

            if (!BetterPolygons || pbBig)
            {
                // regular triangle-splitting

                for (u32 j = 0; j < poly->NumVertices; j++)
                {
                    Vertex* vtx = poly->Vertices[j];

                    vptr = SetupVertex(poly, j, vtx, vtxattr, curtexlayer, vptr);

                    if (j >= 2)
                    {
                        // build a triangle
                        IndexBuffer[iidx++] = vidx_first;
                        IndexBuffer[iidx++] = vidx - 1;
                        IndexBuffer[iidx++] = vidx;
                        rp->NumIndices += 3;
                    }

                    vidx++;
                }
            }
            else
            {
                // attempt at 'better' splitting
                // this doesn't get rid of the error while splitting a bigger polygon into triangles
                // but we can attempt to reduce it

                u32 cX = 0, cY = 0;
                float cZ = 0;
                float cW = 0;
                float cFogZ = 0; // 【DP-A】中心顶点的 Z 模式深度（雾用）

                float cR = 0, cG = 0, cB = 0;
                float cS = 0, cT = 0;

                for (u32 j = 0; j < poly->NumVertices; j++)
                {
                    Vertex* vtx = poly->Vertices[j];

                    cX += vtx->HiresPosition[0];
                    cY += vtx->HiresPosition[1];

                    // 【0.1.274-E】NDS 硬件是「屏幕线性（仿射）」插值，中心顶点必须按
                    // 算术平均取，不能用 1/w 透视加权：加权会让中心点的 UV/色/深度
                    // 跟它的屏幕位置不自洽，把大面片拆成一圈扇形子三角形之后，每个
                    // 三角形的 UV 梯度都不一样，画出来就是「扇形拉丝」
                    // （灵魂轨迹 CG 里铺满屏的大云层就是这个）。
                    cW += (float)poly->FinalW[j];
                    cZ += (float)poly->FinalZ[j];
                    cFogZ += (float)poly->FinalFogZ[j];

                    cR += (float)(vtx->FinalColor[0] >> 1);
                    cG += (float)(vtx->FinalColor[1] >> 1);
                    cB += (float)(vtx->FinalColor[2] >> 1);

                    cS += (float)vtx->TexCoords[0];
                    cT += (float)vtx->TexCoords[1];
                }

                cX /= poly->NumVertices;
                cY /= poly->NumVertices;
                cW /= poly->NumVertices;
                cZ /= poly->NumVertices;
                cFogZ /= poly->NumVertices;
                cR /= poly->NumVertices;
                cG /= poly->NumVertices;
                cB /= poly->NumVertices;
                cS /= poly->NumVertices;
                cT /= poly->NumVertices;

                // 【DP-A】中心顶点的 Z 模式深度收敛到合法区间
                if (cFogZ < 0.0f) cFogZ = 0.0f;
                else if (cFogZ > 16777215.0f) cFogZ = 16777215.0f;

                cX = (cX * ScaleFactor) >> 4;
                cY = (cY * ScaleFactor) >> 4;

                u32 w = (u32)cW;

                u32 z = (u32)cZ;
                u32 zshift = 0;
                while (z > 0xFFFF) { z >>= 1; zshift++; }

                // build center vertex
                *vptr++ = cX | (cY << 16);
                *vptr++ = z | (w << 16);

                *vptr++ =  (u32)cR |
                          ((u32)cG << 8) |
                          ((u32)cB << 16) |
                          (alpha << 24);

                *vptr++ = (u16)cS | ((u16)cT << 16);

                *vptr++ = vtxattr | (zshift << 16);
                *vptr++ = curtexlayer;
                *vptr++ = TextureWidth(texparam) | (TextureHeight(texparam) << 16);
                *vptr++ = (u32)cFogZ; // 【DP-A】第 8 个字：Z 模式深度（雾用）

                vidx++;

                // build the final polygon
                for (u32 j = 0; j < poly->NumVertices; j++)
                {
                    Vertex* vtx = poly->Vertices[j];

                    vptr = SetupVertex(poly, j, vtx, vtxattr, curtexlayer, vptr);

                    if (j >= 1)
                    {
                        // build a triangle
                        IndexBuffer[iidx++] = vidx_first;
                        IndexBuffer[iidx++] = vidx - 1;
                        IndexBuffer[iidx++] = vidx;
                        rp->NumIndices += 3;
                    }

                    vidx++;
                }

                IndexBuffer[iidx++] = vidx_first;
                IndexBuffer[iidx++] = vidx - 1;
                IndexBuffer[iidx++] = vidx_first + 1;
                rp->NumIndices += 3;
            }
        }

        rp->EdgeIndicesOffset = eidx;
        rp->NumEdgeIndices = 0;

        u32 vidx_cur = vidx_first;
        for (u32 j = 1; j < poly->NumVertices; j++)
        {
            IndexBuffer[eidx++] = vidx_cur;
            IndexBuffer[eidx++] = vidx_cur + 1;
            vidx_cur++;
            rp->NumEdgeIndices += 2;
        }
        IndexBuffer[eidx++] = vidx_cur;
        IndexBuffer[eidx++] = vidx_first;
        rp->NumEdgeIndices += 2;
    }

    // 【0.1.242 诊断】覆盖右带（max x >= 180）的多边形：纹理层/尺寸/重复位 + 逐顶点 x/u。
    {
        static int dbgV = 0;
        if (gDualPaneProbe && (++dbgV >= 60))
        {
            dbgV = 0;
            int printed = 0;
            for (int i = 0; i < npolys && printed < 3; i++)
            {
                Polygon* p = polygons[i].PolyData;
                s32 maxx = 0;
                for (u32 v = 0; v < p->NumVertices; v++)
                    if (p->Vertices[v]->FinalPosition[0] > maxx) maxx = p->Vertices[v]->FinalPosition[0];
                if (maxx < 180 || p->NumVertices < 3) continue;

                u32 vfirst = IndexBuffer[polygons[i].IndicesOffset];
                u32 layer = VertexBuffer[(vfirst) * 8 + 5];
                u32 wh    = VertexBuffer[(vfirst) * 8 + 6];
                char VL[220];
                int ll = std::snprintf(VL, sizeof(VL),
                    "NDS3D 右带顶点: i%d nv%u a%06X r%X L%05X T%dx%d xy:",
                    i, p->NumVertices, p->Attr, polygons[i].TexRepeat, layer & 0xFFFFF,
                    (int)(wh & 0xFFFF), (int)(wh >> 16));
                for (u32 v = 0; v < p->NumVertices && ll < 190; v++)
                {
                    u32 vv = vfirst + v;
                    ll += std::snprintf(VL + ll, sizeof(VL) - ll, " %d/%d",
                                        p->Vertices[v]->FinalPosition[0], (int)(short)VertexBuffer[vv * 8 + 3]);
                }
                dp_stage_line(VL);
                printed++;
            }
            char BL[96];
            std::snprintf(BL, sizeof(BL), "NDS3D 批次: nv=%d idx=%d edge=%d", vidx, iidx, (int)(eidx - EdgeIndicesOffset));
            dp_stage_line(BL);
        }
    }

    // 【0.1.274-C 诊断】本帧最大面片一行：texparam/尺寸/alpha/每顶点 (x,y,u,v,色)
    if (gDualPaneBigPoly && bigPoly && bigArea >= 64 * 64 && gDualPaneBigPolyLines < 200)
    {
        u32 tp = bigPoly->TexParam;
        char b[512];
        int l = std::snprintf(b, sizeof(b), "BIGPOLY ");
        s32 minx = 9999, maxx = -9999, miny = 9999, maxy = -9999;
        for (u32 j = 0; j < bigPoly->NumVertices; j++)
        {
            s32 vx = bigPoly->Vertices[j]->FinalPosition[0];
            s32 vy = bigPoly->Vertices[j]->FinalPosition[1];
            if (vx < minx) minx = vx; if (vx > maxx) maxx = vx;
            if (vy < miny) miny = vy; if (vy > maxy) maxy = vy;
        }
        l = std::snprintf(b, sizeof(b),
            "BIGPOLY %08X %ux%u type%u rep%X a%u wbuf%d nv%u box%dx%d id%u lay%08X pal%08X cp%08X v:",
            tp, (u32)TextureWidth(tp), (u32)TextureHeight(tp), (tp >> 26) & 0x7,
            (tp >> 16) & 0xF, (bigPoly->Attr >> 16) & 0x1F, bigPoly->WBuffer ? 1 : 0,
            bigPoly->NumVertices, (int)(maxx - minx), (int)(maxy - miny), bigTexID, bigTexLayer, bigTexPal, bigTexParam);
        for (u32 j = 0; j < bigPoly->NumVertices && l < 460; j++)
        {
            const Vertex* v = bigPoly->Vertices[j];
            u32 c = (v->FinalColor[0] << 16) | (v->FinalColor[1] << 8) | v->FinalColor[2];
            l += std::snprintf(b + l, sizeof(b) - l, " [%d,%d u%d v%d c%06X w%d]",
                v->FinalPosition[0], v->FinalPosition[1],
                v->TexCoords[0], v->TexCoords[1], c, (int)bigPoly->FinalW[j]);
        }
        dp_stage_line(b);
        gDualPaneBigPolyLines++;
    }

    NumVertices = vidx;
    NumIndices = iidx;
    NumEdgeIndices = eidx - EdgeIndicesOffset;
}

void GLRenderer3D::SetupPolygonTexture(const RendererPolygon* poly) const
{
    bool iscap = (poly->TexID == (GLuint)-1 || poly->TexID == (GLuint)-2);

    if (iscap)
    {
        if (poly->TexID == (GLuint)-1)
            glActiveTexture(GL_TEXTURE1);
        else
            glActiveTexture(GL_TEXTURE2);
    }
    else
    {
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D_ARRAY, poly->TexID);
    }

    GLint repeatS, repeatT;

    if (poly->TexRepeat & (1<<0))
        repeatS = (poly->TexRepeat & (1<<2)) ? GL_MIRRORED_REPEAT : GL_REPEAT;
    else
        repeatS = GL_CLAMP_TO_EDGE;

    if (poly->TexRepeat & (1<<1))
        repeatT = (poly->TexRepeat & (1<<3)) ? GL_MIRRORED_REPEAT : GL_REPEAT;
    else
        repeatT = GL_CLAMP_TO_EDGE;

    glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_WRAP_S, repeatS);
    glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_WRAP_T, repeatT);
}

int GLRenderer3D::RenderSinglePolygon(int i) const
{
    const RendererPolygon* rp = &PolygonList[i];

    SetupPolygonTexture(rp);
    glDrawElements(rp->PrimType, rp->NumIndices, GL_UNSIGNED_SHORT, (void*)(uintptr_t)(rp->IndicesOffset * 2));

    return 1;
}

int GLRenderer3D::RenderPolygonBatch(int i) const
{
    const RendererPolygon* rp = &PolygonList[i];
    GLuint primtype = rp->PrimType;
    u32 renderkey = rp->RenderKey;
    GLuint texid = rp->TexID;
    u32 texrepeat = rp->TexRepeat;
    int numpolys = 0;
    u32 numindices = 0;

    for (int iend = i; iend < NumFinalPolys; iend++)
    {
        const RendererPolygon* cur_rp = &PolygonList[iend];
        if (cur_rp->PrimType != primtype) break;
        if (cur_rp->RenderKey != renderkey) break;
        if (cur_rp->TexID != texid) break;
        if (cur_rp->TexRepeat != texrepeat) break;

        numpolys++;
        numindices += cur_rp->NumIndices;
    }

    SetupPolygonTexture(rp);
    glDrawElements(primtype, numindices, GL_UNSIGNED_SHORT, (void*)(uintptr_t)(rp->IndicesOffset * 2));
    return numpolys;
}

int GLRenderer3D::RenderPolygonEdgeBatch(int i) const
{
    const RendererPolygon* rp = &PolygonList[i];
    u32 renderkey = rp->RenderKey;
    GLuint texid = rp->TexID;
    u32 texrepeat = rp->TexRepeat;
    int numpolys = 0;
    u32 numindices = 0;

    for (int iend = i; iend < NumFinalPolys; iend++)
    {
        const RendererPolygon* cur_rp = &PolygonList[iend];
        if (cur_rp->RenderKey != renderkey) break;
        if (cur_rp->TexID != texid) break;
        if (cur_rp->TexRepeat != texrepeat) break;

        numpolys++;
        numindices += cur_rp->NumEdgeIndices;
    }

    SetupPolygonTexture(rp);
    glDrawElements(GL_LINES, numindices, GL_UNSIGNED_SHORT, (void*)(uintptr_t)(rp->EdgeIndicesOffset * 2));
    return numpolys;
}

void GLRenderer3D::RenderSceneChunk(int y, int h)
{
    bool flags = GPU3D.RenderPolygonRAM[0]->WBuffer;
    UseRenderShader(flags);

    // 【0.1.184 诊断】每 120 帧往阶段日志落一行：这批多边形里 W/Z 缓冲各多少条、
    // 有多少条打开了「多边形雾标志」(attr bit15)、以及雾的寄存器参数。
    // 目的是判断「浅蓝色块」到底是「雾被错误地应用在天空多边形上」还是「深度被算成最远」。
    {
        static int dbgCount = 0;
        if (gDualPaneProbe && (++dbgCount >= 120))
        {
            dbgCount = 0;
            int nw = 0, nz = 0, nfog = 0;
            for (int i = 0; i < NumFinalPolys; i++)
            {
                const Polygon* p = PolygonList[i].PolyData;
                if (p->WBuffer) nw++; else nz++;
                if (p->Attr & (1<<15)) nfog++;
            }
            char b[240];
            std::snprintf(b, sizeof(b),
                "NDS3D 场景: 首多边W=%d W多边=%d Z多边=%d 带雾标志=%d 雾开关=%d 雾偏移=%d 雾移位=%d 雾色=%06X 多边形=%d",
                flags ? 1 : 0, nw, nz, nfog,
                (GPU3D.RenderDispCnt & (1<<7)) ? 1 : 0,
                GPU3D.RenderFogOffset, GPU3D.RenderFogShift,
                GPU3D.RenderFogColor, NumFinalPolys);
            dp_stage_line(b);
        }
    }

    // 【0.1.186 诊断】雾的第二个未知量：进雾表的「深度」到底是什么量级。
    // 直接打 FinalZ / FinalW 区间 + 按雾公式算出的密度档分布 + 雾表首尾。
    // 判读：
    //   档位最大只到 0~1 ⇒ 深度根本没进雾表区间（雾表头饱和，密度=表0）；
    //   档位大量落在 32 ⇒ 表尾饱和，密度=表32（若表32=127 就是纯雾色，正是那片浅蓝）。
    {
        static int dbgCount2 = 0;
        if (gDualPaneProbe && (++dbgCount2 >= 120))
        {
            dbgCount2 = 0;
            u32 fzmin = 0xFFFFFFFF, fzmax = 0, fwmin = 0xFFFFFFFF, fwmax = 0;
            int d0 = 0, dmid = 0, dtop = 0, nverts = 0;
            u32 ffmin = 0xFFFFFFFF, ffmax = 0;
            int f0 = 0, fmid = 0, ftop = 0;
            for (int i = 0; i < NumFinalPolys; i++)
            {
                const Polygon* p = PolygonList[i].PolyData;
                for (int v = 0; v < p->NumVertices; v++)
                {
                    u32 fz = p->FinalZ[v];
                    u32 fw = p->FinalW[v];
                    if (fz < fzmin) fzmin = fz;
                    if (fz > fzmax) fzmax = fz;
                    if (fw < fwmin) fwmin = fw;
                    if (fw > fwmax) fwmax = fw;

                    u32 id = 0;
                    if (fz >= GPU3D.RenderFogOffset)
                    {
                        u32 d = (fz - GPU3D.RenderFogOffset) >> 2;
                        d <<= GPU3D.RenderFogShift;
                        id = d >> 17;
                        if (id > 32) id = 32;
                    }
                    if (id == 0) d0++;
                    else if (id >= 32) dtop++;
                    else dmid++;
                    {
                        u32 fzf = (u32)p->FinalFogZ[v];
                        if (fzf < ffmin) ffmin = fzf;
                        if (fzf > ffmax) ffmax = fzf;
                        u32 fid = 0;
                        if (fzf >= GPU3D.RenderFogOffset)
                        {
                            u32 dd = (fzf - GPU3D.RenderFogOffset) >> 2;
                            dd <<= GPU3D.RenderFogShift;
                            fid = dd >> 17;
                            if (fid > 32) fid = 32;
                        }
                        if (fid == 0) f0++;
                        else if (fid >= 32) ftop++;
                        else fmid++;
                    }
                    nverts++;
                }
            }
            char b[300];
            std::snprintf(b, sizeof(b),
                "NDS3D 值域: FZ=%u..%u FW=%u..%u 档分0/中/32=%d/%d/%d 顶点=%d 雾表[0]=%d [1]=%d [31]=%d [32]=%d",
                fzmin, fzmax, fwmin, fwmax, d0, dmid, dtop, nverts,
                GPU3D.RenderFogDensityTable[0], GPU3D.RenderFogDensityTable[1],
                GPU3D.RenderFogDensityTable[31], GPU3D.RenderFogDensityTable[32]);
            dp_stage_line(b);
            char bf[240];
            std::snprintf(bf, sizeof(bf),
                "NDS3D 雾值域: FFZ=%u..%u 档0/中/32=%d/%d/%d 表[2]=%d [8]=%d [16]=%d [24]=%d",
                ffmin, ffmax, f0, fmid, ftop,
                GPU3D.RenderFogDensityTable[2], GPU3D.RenderFogDensityTable[8],
                GPU3D.RenderFogDensityTable[16], GPU3D.RenderFogDensityTable[24]);
            dp_stage_line(bf);
        }
    }

    // 【0.1.240 诊断】#82「右侧 64 列平色带」归属：谁在画 x∈[192,255] 这 64 列。
    // 列出投影包围盒覆盖该列区间的多边形（索引/XY 范围/Z/W/attr/顶点数），
    // 并给出 (192,96) 与 (100,96) 两个采样点的「最浅 Z 赢家」，对比右带与左半屏是不是同一批几何。
    // 判读：
    //   右带赢家与左半屏赢家是同一条 → 同一批几何，问题在雾/深度，不在几何；
    //   右带赢家是另一条（且 attr bit15 亮、W 很小/很大）→ 就是这条多边形在盖，再顺着它的顶点查投影。
    {
        static int dbgBand = 0;
        if (gDualPaneProbe && (++dbgBand >= 60))
        {
            dbgBand = 0;
            int cov = 0;
            int widx = -1, lidx = -1;
            s32 wz = 0x7FFFFFFF, lz = 0x7FFFFFFF;
            char lst[200]; lst[0] = 0;
            for (int i = 0; i < NumFinalPolys; i++)
            {
                const Polygon* p = PolygonList[i].PolyData;
                if (p->NumVertices < 3) continue;
                s32 x0 = 0x7FFF, x1 = -0x7FFF, y0 = 0x7FFF, y1 = -0x7FFF;
                for (u32 v = 0; v < p->NumVertices; v++)
                {
                    s32 vx = p->Vertices[v]->FinalPosition[0];
                    s32 vy = p->Vertices[v]->FinalPosition[1];
                    if (vx < x0) x0 = vx;
                    if (vx > x1) x1 = vx;
                    if (vy < y0) y0 = vy;
                    if (vy > y1) y1 = vy;
                }
                if (x0 <= 192 && x1 >= 192 && y0 <= 96 && y1 >= 96 && p->FinalZ[0] < wz)
                {
                    wz = p->FinalZ[0]; widx = i;
                }
                if (x0 <= 100 && x1 >= 100 && y0 <= 96 && y1 >= 96 && p->FinalZ[0] < lz)
                {
                    lz = p->FinalZ[0]; lidx = i;
                }
                if (x1 < 192 || x0 > 255) continue;
                cov++;
                if (cov <= 6 && strlen(lst) < 150)
                {
                    char tmp[40];
                    std::snprintf(tmp, sizeof(tmp), "%d:%d-%d/%d-%d z%d w%d a%06X v%u; ",
                        i, x0, x1, y0, y1, p->FinalZ[0], p->FinalW[0], p->Attr, p->NumVertices);
                    strcat(lst, tmp);
                }
            }
            const Polygon* pw = (widx >= 0) ? PolygonList[widx].PolyData : nullptr;
            const Polygon* pl = (lidx >= 0) ? PolygonList[lidx].PolyData : nullptr;
            s32 uw0 = 0x7FFF, uw1 = -0x7FFF, vw0 = 0x7FFF, vw1 = -0x7FFF;
            if (pw)
            {
                for (u32 v = 0; v < pw->NumVertices; v++)
                {
                    s32 tu = pw->Vertices[v]->TexCoords[0];
                    s32 tv = pw->Vertices[v]->TexCoords[1];
                    if (tu < uw0) uw0 = tu;
                    if (tu > uw1) uw1 = tu;
                    if (tv < vw0) vw0 = tv;
                    if (tv > vw1) vw1 = tv;
                }
            }
            char b[460];
            std::snprintf(b, sizeof(b),
                "NDS3D 右带多边: 总=%d 覆盖右64列=%d 赢家192=(i%d z%d w%d a%06X v%u tp%08X pal%04X uv%d..%d/%d..%d) 赢家100=(i%d z%d w%d a%06X v%u) 前6=%s",
                NumFinalPolys, cov,
                widx, pw ? pw->FinalZ[0] : 0, pw ? pw->FinalW[0] : 0, pw ? pw->Attr : 0,
                pw ? pw->NumVertices : 0u, pw ? pw->TexParam : 0u, pw ? (pw->TexPalette & 0xFFFF) : 0u,
                uw0, uw1, vw0, vw1,
                lidx, pl ? pl->FinalZ[0] : 0, pl ? pl->FinalW[0] : 0, pl ? pl->Attr : 0,
                pl ? pl->NumVertices : 0u, lst);
            dp_stage_line(b);
        }
    }

    //if (h != 192) glScissor(0, y<<ScaleFactor, 256<<ScaleFactor, h<<ScaleFactor);

    GLboolean fogenable = ((GPU3D.RenderDispCnt & (1<<7)) && !gDualPaneNoFog) ? GL_TRUE : GL_FALSE;

    // TODO: proper 'equal' depth test!
    // (has margin of +-0x200 in Z-buffer mode, +-0xFF in W-buffer mode)
    // for now we're using GL_LEQUAL to make it work to some extent

    // STENCIL BUFFER VALUES
    // 1111'1111 : background (clear plane)
    // 1111'1110 : shadow mask against background
    // 00pp'pppp : opaque polygon ID p
    // 01pp'pppp : translucent polygon ID p
    // 1___'____ : shadow mask

    // POLYGON ID BASED RENDERING RULES
    // opaque polygons: polygon ID ignored
    // translucent polygons: if dst is opaque
    //                       OR if dst is translucent and polygon ID is different
    // shadow polygons: if (dst is opaque AND dst opaque polygon ID is different)
    //                  OR (dst is translucent and dst translucent polygon ID is different)

    // pass 1: opaque pixels

    glUniform1i(RenderModeULoc, RenderMode_Opaque);
    glLineWidth(1.0);

    // 【DP-A】attachment1 的 alpha 也放行：里面装的是雾密度（1 - 密度）
    glColorMaski(1, GL_TRUE, GL_TRUE, fogenable, GL_TRUE);

    glDepthFunc(GL_LESS);
    glDepthMask(GL_TRUE);

    glBindVertexArray(VertexArrayID);

    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D_ARRAY, Parent.CaptureOutput128Tex);
    glActiveTexture(GL_TEXTURE2);
    glBindTexture(GL_TEXTURE_2D_ARRAY, Parent.CaptureOutput256Tex);

    glActiveTexture(GL_TEXTURE0);

    for (int i = 0; i < NumFinalPolys; )
    {
        RendererPolygon* rp = &PolygonList[i];

        if (rp->PolyData->IsShadowMask) { i++; continue; }
        if (rp->PolyData->Translucent) { i++; continue; }

        glDepthFunc(DualPaneDepthFunc(rp->PolyData));

        u32 polyattr = rp->PolyData->Attr;
        u32 polyid = (polyattr >> 24) & 0x3F;

        glStencilFunc(GL_ALWAYS, polyid, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
        glStencilMask(0xFF);

        i += RenderPolygonBatch(i);
    }

    // if edge marking is enabled, mark all opaque edges
    // TODO BETTER EDGE MARKING!!! THIS SUCKS
    /*if (RenderDispCnt & (1<<5))
    {
        UseRenderShader(flags | RenderFlag_Edge);
        glLineWidth(1.5);

        glColorMaski(0, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
        glColorMaski(1, GL_FALSE, GL_TRUE, GL_FALSE, GL_FALSE);

        glDepthFunc(GL_ALWAYS);
        glDepthMask(GL_FALSE);

        glStencilFunc(GL_ALWAYS, 0, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        glStencilMask(0);

        for (int i = 0; i < NumFinalPolys; )
        {
            RendererPolygon* rp = &PolygonList[i];

            if (rp->PolyData->IsShadowMask) { i++; continue; }

            i += RenderPolygonEdgeBatch(i);
        }

        glDepthMask(GL_TRUE);
    }*/

    glEnable(GL_BLEND);
    glBlendEquationSeparate(GL_FUNC_ADD, GL_MAX);

    if (GPU3D.RenderDispCnt & (1<<3))
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE);
    else
        glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ONE, GL_ONE);

    glLineWidth(1.0);

    if (NumOpaqueFinalPolys > -1)
    {
        // pass 2: if needed, render translucent pixels that are against background pixels
        // when background alpha is zero, those need to be rendered with blending disabled

        if ((GPU3D.RenderClearAttr1 & 0x001F0000) == 0)
        {
            glDisable(GL_BLEND);

            for (int i = 0; i < NumFinalPolys; )
            {
                RendererPolygon* rp = &PolygonList[i];

                if (rp->PolyData->IsShadowMask)
                {
                    // draw actual shadow mask

                    glUniform1i(RenderModeULoc, RenderMode_ShadowMask);

                    glDisable(GL_BLEND);
                    glColorMaski(0, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
                    glColorMaski(1, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
                    glDepthMask(GL_FALSE);

                    // render where stencil is 0xFF
                    // set to 0xFE where this polygon z-fails
                    glDepthFunc(GL_LESS);
                    glStencilFunc(GL_EQUAL, 0xFF, 0xFF);
                    glStencilOp(GL_KEEP, GL_INVERT, GL_KEEP);
                    glStencilMask(0x01);

                    i += RenderPolygonBatch(i);
                }
                else if (rp->PolyData->Translucent)
                {
                    bool needopaque = ((rp->PolyData->Attr & 0x001F0000) == 0x001F0000);

                    u32 polyattr = rp->PolyData->Attr;
                    u32 polyid = (polyattr >> 24) & 0x3F;

                    glDepthFunc(DualPaneDepthFunc(rp->PolyData));

                    if (needopaque)
                    {
                        glUniform1i(RenderModeULoc, RenderMode_Opaque);

                        glDisable(GL_BLEND);
                        glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                        glColorMaski(1, GL_TRUE, GL_TRUE, fogenable, GL_TRUE); // 【DP-A】放行 alpha=雾密度

                        // set stencil to the polygon's ID
                        glStencilFunc(GL_ALWAYS, polyid, 0xFF);
                        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                        glStencilMask(0xFF);

                        glDepthMask(GL_TRUE);

                        RenderSinglePolygon(i);
                    }

                    glUniform1i(RenderModeULoc, RenderMode_Translucent);

                    GLboolean transfog;
                    if (!(polyattr & (1<<15))) transfog = fogenable;
                    else                       transfog = GL_FALSE;

                    if (rp->PolyData->IsShadow)
                    {
                        // shadow against clear-plane will only pass if its polyID matches that of the clear plane
                        u32 clrpolyid = (GPU3D.RenderClearAttr1 >> 24) & 0x3F;
                        if (polyid != clrpolyid) { i++; continue; }

                        glEnable(GL_BLEND);
                        glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                        glColorMaski(1, GL_FALSE, GL_FALSE, transfog, GL_FALSE);

                        // draw where shadow mask has previously been rendered (stencil=0xFE)
                        // when passing, set it to (polyID | 0x40)
                        // TODO might break bit0 of polyID
                        glStencilFunc(GL_EQUAL, 0xFE, 0xFF);
                        glStencilOp(GL_KEEP, GL_KEEP, GL_INVERT);
                        glStencilMask(~(0x40|polyid)); // heheh

                        if (polyattr & (1<<11)) glDepthMask(GL_TRUE);
                        else                    glDepthMask(GL_FALSE);

                        i += needopaque ? RenderSinglePolygon(i) : RenderPolygonBatch(i);
                    }
                    else
                    {
                        glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                        glColorMaski(1, GL_FALSE, GL_FALSE, transfog, GL_FALSE);

                        // draw on either background (0xFF) or shadowmask (0xFE)
                        // when passing, set it to (polyID | 0x40)
                        glStencilFunc(GL_EQUAL, 0xFF, 0xFE);
                        glStencilOp(GL_KEEP, GL_KEEP, GL_INVERT);
                        glStencilMask(~(0x40|polyid)); // heheh

                        if (polyattr & (1<<11)) glDepthMask(GL_TRUE);
                        else                    glDepthMask(GL_FALSE);

                        i += needopaque ? RenderSinglePolygon(i) : RenderPolygonBatch(i);
                    }
                }
                else
                    i++;
            }

            glEnable(GL_BLEND);
            glStencilMask(0xFF);
        }

        // pass 3: translucent pixels

        for (int i = 0; i < NumFinalPolys; )
        {
            RendererPolygon* rp = &PolygonList[i];

            if (rp->PolyData->IsShadowMask)
            {
                // clear shadow bits in stencil buffer

                glStencilMask(0x80);
                glClear(GL_STENCIL_BUFFER_BIT);

                // draw actual shadow mask

                glUniform1i(RenderModeULoc, RenderMode_ShadowMask);

                glDisable(GL_BLEND);
                glColorMaski(0, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
                glColorMaski(1, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
                glDepthMask(GL_FALSE);

                // set stencil bit7 where the shadowmask z-fails
                glDepthFunc(GL_LESS);
                glStencilFunc(GL_ALWAYS, 0x80, 0x80);
                glStencilOp(GL_KEEP, GL_REPLACE, GL_KEEP);

                i += RenderPolygonBatch(i);
            }
            else if (rp->PolyData->Translucent)
            {
                bool needopaque = ((rp->PolyData->Attr & 0x001F0000) == 0x001F0000);

                u32 polyattr = rp->PolyData->Attr;
                u32 polyid = (polyattr >> 24) & 0x3F;

                glDepthFunc(DualPaneDepthFunc(rp->PolyData));

                if (needopaque)
                {
                    glUniform1i(RenderModeULoc, RenderMode_Opaque);

                    glDisable(GL_BLEND);
                    glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                    glColorMaski(1, GL_TRUE, GL_TRUE, fogenable, GL_TRUE); // 【DP-A】放行 alpha=雾密度

                    // set stencil to polyID
                    glStencilFunc(GL_ALWAYS, polyid, 0xFF);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                    glStencilMask(0xFF);

                    glDepthMask(GL_TRUE);

                    RenderSinglePolygon(i);
                }

                glUniform1i(RenderModeULoc, RenderMode_Translucent);

                GLboolean transfog;
                if (!(polyattr & (1<<15))) transfog = fogenable;
                else                       transfog = GL_FALSE;

                if (rp->PolyData->IsShadow)
                {
                    glDisable(GL_BLEND);
                    glColorMaski(0, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
                    glColorMaski(1, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
                    glDepthMask(GL_FALSE);

                    // render where polyID matches (ignoring other bits)
                    // clear bit7 where it passes
                    glStencilFunc(GL_EQUAL, polyid, 0x3F);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_ZERO);
                    glStencilMask(0x80);

                    RenderSinglePolygon(i);

                    glEnable(GL_BLEND);
                    glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                    glColorMaski(1, GL_FALSE, GL_FALSE, transfog, GL_FALSE);

                    // render where bit7 is set (ie. shadow mask)
                    // set bit6 and replace polyID
                    glStencilFunc(GL_EQUAL, 0xC0|polyid, 0x80);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                    glStencilMask(0x7F);

                    if (polyattr & (1<<11)) glDepthMask(GL_TRUE);
                    else                    glDepthMask(GL_FALSE);

                    i += RenderSinglePolygon(i);
                }
                else
                {
                    glEnable(GL_BLEND);
                    glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                    glColorMaski(1, GL_FALSE, GL_FALSE, transfog, GL_FALSE);

                    // render where polyID and bit6 do not match
                    // set bit6 and set polyID
                    glStencilFunc(GL_NOTEQUAL, 0x40|polyid, 0x7F);
                    glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                    glStencilMask(0x7F);

                    if (polyattr & (1<<11)) glDepthMask(GL_TRUE);
                    else                    glDepthMask(GL_FALSE);

                    i += needopaque ? RenderSinglePolygon(i) : RenderPolygonBatch(i);
                }
            }
            else
                i++;
        }
    }

    // 【0.1.246 诊断】每帧读 y=40/96/150 三行；三行都满足「右侧 24 列均匀且明显亮于左侧」才判缺陷帧：
    // 导出 3D 颜色/attr 两张 PPM，并打印该帧面积最大的 3 条多边（bbox/attr/texparam/UV/Z/W/TexID）。
    // 【0.1.250】整个块由 gDualPaneProbe 把关：每帧 glReadPixels 会强制管线同步，实测拖慢 3~4 倍。
    if (gDualPaneProbe)
    {
        static u8 rowc5[1024*4];
        static u8 rowa5[1024*4];
        static u8* full5 = nullptr;
        static int hits5 = 0;

        GLint pf5 = 0;
        glGetIntegerv(GL_FRAMEBUFFER_BINDING, &pf5);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, MainFramebuffer);
        int cL = 160 * ScaleFactor;
        int cR0 = ScreenW - 24 * ScaleFactor;
        int mnR = 999, mxR = -1, lL = 0, uniRows = 0, meanAll = 0;
        for (int r = 0; r < 3; r++)
        {
            int ry5 = ScreenH - 1 - (r == 0 ? 40 : (r == 1 ? 96 : 150)) * ScaleFactor;
            if (ry5 < 0) ry5 = 0;
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glReadPixels(0, ry5, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, rowc5);
            if (r == 0) { glReadBuffer(GL_COLOR_ATTACHMENT1); glReadPixels(0, ry5, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, rowa5); }
            int rmn = 999, rmx = -1, rsum = 0;
            for (int c = cR0; c < ScreenW; c++)
            {
                int o = c * 4;
                int l = ((int)rowc5[o] + (int)rowc5[o+1] + (int)rowc5[o+2]) / 3;
                if (l < rmn) rmn = l;
                if (l > rmx) rmx = l;
                rsum += l;
            }
            int rmean = rsum / (ScreenW - cR0);
            int rL = ((int)rowc5[cL*4] + (int)rowc5[cL*4+1] + (int)rowc5[cL*4+2]) / 3;
            if ((rmx - rmn) <= 5 && (rmean - rL) >= 20) uniRows++;
            meanAll += rmean;
            if (r == 0) { mnR = rmn; mxR = rmx; lL = rL; }
        }
        meanAll /= 3;
        glBindFramebuffer(GL_READ_FRAMEBUFFER, pf5);

        // 0.1.246：必须三行（40/96/150）都均匀，才算贯通全高的缺陷（单行容易误判成云块内部）
        if (uniRows >= 3 && hits5 < 8)
        {
            hits5++;
            if (!full5) full5 = new u8[2048 * 1024 * 4];
            size_t need5 = (size_t)ScreenW * ScreenH * 4;
            glBindFramebuffer(GL_READ_FRAMEBUFFER, MainFramebuffer);
            auto wppm5 = [&](GLenum rb, const char* name) {
                memset(full5, 0, need5);
                glReadBuffer(rb);
                glReadPixels(0, 0, ScreenW, ScreenH, GL_RGBA, GL_UNSIGNED_BYTE, full5);
                char path[256];
                std::snprintf(path, sizeof(path), "/sdcard/Android/data/io.dualpane.app/files/%s", name);
                if (FILE* f = fopen(path, "wb"))
                {
                    char hdr[64];
                    int hl = std::snprintf(hdr, sizeof(hdr), "P6\n%d %d\n255\n", ScreenW, ScreenH);
                    fwrite(hdr, 1, hl, f);
                    for (int yy = ScreenH - 1; yy >= 0; yy--)
                        for (int xx = 0; xx < ScreenW; xx++)
                            fwrite(&full5[((size_t)yy * ScreenW + xx) * 4], 1, 3, f);
                    fclose(f);
                }
            };
            wppm5(GL_COLOR_ATTACHMENT0, "dfc.ppm");
            wppm5(GL_COLOR_ATTACHMENT1, "dfa.ppm");
            glBindFramebuffer(GL_READ_FRAMEBUFFER, pf5);

            char D0[200];
            std::snprintf(D0, sizeof(D0), "NDS3D 缺陷帧#%d: s%d 三行均匀 %d/3 右24列 lum=%d[%d..%d] 左160=%d 多边=%d 雾=%d",
                hits5, ScaleFactor, uniRows, meanAll, mnR, mxR, lL, NumFinalPolys, rowa5[(cR0)*4+2] ? 1 : 0);
            dp_stage_line(D0);

            int bi[3] = { -1, -1, -1 };
            double ba[3] = { -1, -1, -1 };
            for (int i = 0; i < NumFinalPolys; i++)
            {
                const Polygon* p = PolygonList[i].PolyData;
                int xmn = 99999, xmx = -99999, ymn = 99999, ymx = -99999;
                for (int v = 0; v < p->NumVertices; v++)
                {
                    int x = p->Vertices[v]->FinalPosition[0], y = p->Vertices[v]->FinalPosition[1];
                    if (x < xmn) xmn = x; if (x > xmx) xmx = x;
                    if (y < ymn) ymn = y; if (y > ymx) ymx = y;
                }
                double area = (double)(xmx - xmn) * (double)(ymx - ymn);
                for (int k = 0; k < 3; k++)
                {
                    if (xmx >= 240 && area > ba[k])
                    {
                        for (int m = 2; m > k; m--) { ba[m] = ba[m-1]; bi[m] = bi[m-1]; }
                        ba[k] = area; bi[k] = i;
                        break;
                    }
                }
            }
            for (int k = 0; k < 3; k++)
            {
                if (bi[k] < 0) break;
                const Polygon* p = PolygonList[bi[k]].PolyData;
                int xmn = 99999, xmx = -99999, ymn = 99999, ymx = -99999;
                for (int v = 0; v < p->NumVertices; v++)
                {
                    int x = p->Vertices[v]->FinalPosition[0], y = p->Vertices[v]->FinalPosition[1];
                    if (x < xmn) xmn = x; if (x > xmx) xmx = x;
                    if (y < ymn) ymn = y; if (y > ymx) ymx = y;
                }
                char L[200];
                std::snprintf(L, sizeof(L), "NDS3D 缺陷第%d: i=%d v=%d box=[%d..%d,%d..%d] attr=%08X tp=%08X tid=%d lay=%d",
                    k + 1, bi[k], (int)p->NumVertices, xmn, xmx, ymn, ymx,
                    p->Attr, p->TexParam, (int)PolygonList[bi[k]].TexID,
                    (int)(PolygonList[bi[k]].TexLayer & 0xFFFF));
                dp_stage_line(L);
                int uxmn = 99999, uxmx = -99999, uymn = 99999, uymx = -99999;
                for (int v = 0; v < p->NumVertices; v++)
                {
                    int u = (int)p->Vertices[v]->TexCoords[0], t = (int)p->Vertices[v]->TexCoords[1];
                    if (u < uxmn) uxmn = u; if (u > uxmx) uxmx = u;
                    if (t < uymn) uymn = t; if (t > uymx) uymx = t;
                }
                char L2[200];
                std::snprintf(L2, sizeof(L2), "NDS3D 缺陷第%d2: uvx=%d..%d uvy=%d..%d tpW=%d tpH=%d fmt=%d",
                    k + 1, uxmn, uxmx, uymn, uymx,
                    (int)(8 << ((p->TexParam >> 20) & 7)),
                    (int)(8 << ((p->TexParam >> 23) & 7)),
                    (int)((p->TexParam >> 26) & 7));
                dp_stage_line(L2);
            }
        }
    }

    // 【0.1.244 诊断】场景绘制后、雾合成前：同一行(y=40)的颜色 + attr(polyID/雾标志)。
    // 与雾合成后的 "NDS3D y40" 行对照，用来判定右 64 列到底是「没画」还是「画了被雾吃掉」。
    {
        static int dbgPre = 0;
        if (gDualPaneProbe && (++dbgPre >= 40))
        {
            dbgPre = 0;
            GLint pf3 = 0;
            glGetIntegerv(GL_FRAMEBUFFER_BINDING, &pf3);
            static u8 rowc3[1024*4];
            static u8 rowa3[1024*4];
            glBindFramebuffer(GL_READ_FRAMEBUFFER, MainFramebuffer);
            int ry3 = ScreenH - 1 - 40 * ScaleFactor;
            if (ry3 < 0) ry3 = 0;
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glReadPixels(0, ry3, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, rowc3);
            glReadBuffer(GL_COLOR_ATTACHMENT1);
            glReadPixels(0, ry3, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, rowa3);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, pf3);

            auto px3 = [&](int x, u32* rgb, int* pid, int* ff) -> void {
                int o = (x * ScaleFactor) * 4;
                *rgb = (u32)rowc3[o] << 16 | (u32)rowc3[o+1] << 8 | (u32)rowc3[o+2];
                *pid = rowa3[o] & 0x3F;
                *ff = rowa3[o+2] ? 1 : 0;
            };
            u32 e60, e120, e190, e192, e200, e220, e250;
            int q60, q120, q190, q192, q200, q220, q250;
            int f60, f120, f190, f192, f200, f220, f250;
            px3(60, &e60, &q60, &f60); px3(120, &e120, &q120, &f120);
            px3(190, &e190, &q190, &f190); px3(192, &e192, &q192, &f192);
            px3(200, &e200, &q200, &f200); px3(220, &e220, &q220, &f220);
            px3(250, &e250, &q250, &f250);

            char P1[200];
            std::snprintf(P1, sizeof(P1), "NDS3D 场景后: s%d 60=%06X/%02X%02X 120=%06X/%02X%02X 190=%06X/%02X%02X 192=%06X/%02X%02X",
                ScaleFactor, e60, q60, f60, e120, q120, f120, e190, q190, f190, e192, q192, f192);
            dp_stage_line(P1);
            char P2[200];
            std::snprintf(P2, sizeof(P2), "NDS3D 场景后2: 200=%06X/%02X%02X 220=%06X/%02X%02X 250=%06X/%02X%02X 雾=%d 边=%d",
                e200, q200, f200, e220, q220, f220, e250, q250, f250,
                (GPU3D.RenderDispCnt & (1<<7)) ? 1 : 0, (GPU3D.RenderDispCnt & (1<<5)) ? 1 : 0);
            dp_stage_line(P2);
            auto am = [&](int x) -> int { int o = (x * ScaleFactor) * 4; return (int)rowa3[o+3]; };
            char P3[200];
            std::snprintf(P3, sizeof(P3), "NDS3D 密度a(0=满雾 255=无雾): 60=%d 120=%d 190=%d 200=%d 250=%d 雾dbgULoc=%d",
                am(60), am(120), am(190), am(200), am(250), FogDebugULoc);
            dp_stage_line(P3);
        }
    }

    if (GPU3D.RenderDispCnt & 0x00A0) // fog/edge enabled
    {
        glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
        glColorMaski(1, GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);

        glEnable(GL_BLEND);
        glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);

        glDepthFunc(GL_ALWAYS);
        glDepthMask(GL_FALSE);
        glStencilFunc(GL_ALWAYS, 0, 0);
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        glStencilMask(0);

        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, DepthBufferTex);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, AttrBufferTex);

        glBindBuffer(GL_ARRAY_BUFFER, ClearVertexBufferID);
        glBindVertexArray(ClearVertexArrayID);

        if ((GPU3D.RenderDispCnt & (1<<5)) && !gDualPaneNoEdge)
        {
            // edge marking
            // TODO: depth/polyid values at screen edges

            glUseProgram(FinalPassEdgeShader);

            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);

            glDrawArrays(GL_TRIANGLES, 0, 2*3);
        }

        if ((GPU3D.RenderDispCnt & (1<<7)) && !gDualPaneNoFog && (gDualPaneFogDebug != 2))
        {
            glUseProgram(FinalPassFogShader);

            // 【0.1.185】诊断模式：直接把雾密度当灰度铺满屏（替换混合，不受雾色影响），
            // 用来分辨「密度被打满」还是「贴图/几何画歪」。
            glUniform1i(FogDebugULoc, gDualPaneFogDebug ? 1 : 0);

            if (gDualPaneFogDebug)
                glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ONE, GL_ZERO);
            else if (GPU3D.RenderDispCnt & (1<<6))
                glBlendFuncSeparate(GL_ZERO, GL_ONE, GL_CONSTANT_COLOR, GL_ONE_MINUS_SRC_ALPHA);
            else
                glBlendFuncSeparate(GL_CONSTANT_COLOR, GL_ONE_MINUS_SRC_ALPHA, GL_CONSTANT_COLOR, GL_ONE_MINUS_SRC_ALPHA);

            {
                u32 c = GPU3D.RenderFogColor;
                u32 r = c & 0x1F;
                u32 g = (c >> 5) & 0x1F;
                u32 b = (c >> 10) & 0x1F;
                u32 a = (c >> 16) & 0x1F;

                glBlendColor((float)r/31.0, (float)g/31.0, (float)b/31.0, (float)a/31.0);
            }

            glDrawArrays(GL_TRIANGLES, 0, 2*3);
        }
    }
    // 【0.1.243 诊断】顶点域：确认多边形顶点是否本身就到不了右侧
    if (gDualPaneProbe && gVtxN > 0)
    {
        char vb[200];
        std::snprintf(vb, sizeof(vb), "NDS3D 顶点域: s%d n=%d x=[%d..%d] y=[%d..%d]", (int)ScaleFactor, gVtxN, gVtxMinX, gVtxMaxX, gVtxMinY, gVtxMaxY);
        dp_stage_line(vb);
        gVtxMinX = 99999; gVtxMaxX = -99999; gVtxMinY = 99999; gVtxMaxY = -99999; gVtxN = 0;
    }


    // 【0.1.241 诊断】雾 pass 之后整行采样（y=40 天空区），短行输出避免日志行被截断。
    if (gDualPaneProbe)
    {
        static int dbgRow = 0;
        if (gDualPaneProbe && (++dbgRow >= 40))
        {
            dbgRow = 0;
            GLint prevFBO2 = 0;
            glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevFBO2);
            static u8 rowc2[1024*4];
            static u8 rowa2[1024*4];
            glBindFramebuffer(GL_READ_FRAMEBUFFER, MainFramebuffer);
            int ry2 = ScreenH - 1 - 40 * ScaleFactor;
            if (ry2 < 0) ry2 = 0;
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glReadPixels(0, ry2, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, rowc2);
            glReadBuffer(GL_COLOR_ATTACHMENT1);
            glReadPixels(0, ry2, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, rowa2);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, prevFBO2);

            auto px = [&](int x, u32* rgb, int* pid) -> void {
                int o = (x * ScaleFactor) * 4;
                *rgb = (u32)rowc2[o] << 16 | (u32)rowc2[o+1] << 8 | (u32)rowc2[o+2];
                *pid = rowa2[o] & 0x3F;
            };
            u32 c60, c120, c170, c186, c190, c194, c210, c250;
            int p60, p120, p170, p186, p190, p194, p210, p250;
            px(60, &c60, &p60); px(120, &c120, &p120); px(170, &c170, &p170);
            px(186, &c186, &p186); px(190, &c190, &p190); px(194, &c194, &p194);
            px(210, &c210, &p210); px(250, &c250, &p250);

            char L1[200];
            std::snprintf(L1, sizeof(L1), "NDS3D y40: s%d 60=%06X/%02X 120=%06X/%02X 170=%06X/%02X 186=%06X/%02X 190=%06X/%02X 194=%06X/%02X 210=%06X/%02X 250=%06X/%02X",
                ScaleFactor, c60, p60, c120, p120, c170, p170, c186, p186, c190, p190, c194, p194, c210, p210, c250, p250);
            dp_stage_line(L1);

            // 段长 >=24 的「平板」：把它们的起止与颜色打出来（只看 x>=120）
            char L2[200];
            int len2 = 0;
            int runS = 0;
            for (int x = 1; x <= 256; x++)
            {
                u32 a = 0, b = 0; int pa = 0, pb = 0;
                px(x - 1, &a, &pa);
                u32 keyA = a;
                u32 keyB = 0xFFFFFFFF;
                if (x < 256) { px(x, &b, &pb); keyB = b; }
                if (keyB != keyA)
                {
                    if (x - runS >= 24 && runS >= 120 && len2 < 150)
                        len2 += std::snprintf(L2 + len2, sizeof(L2) - len2, " [%d-%d]=%06X", runS, x - 1, a);
                    runS = x;
                }
            }
            if (len2 > 0) { char L3[220]; std::snprintf(L3, sizeof(L3), "NDS3D y40 宽段:%s", L2); dp_stage_line(L3); }
        }
    }

    // 【0.1.242 诊断】同帧导出：3D 颜色缓冲 + attr 缓冲（各一张 PPM），用于离线比对
    // 「平色带是颜色画出来的，还是 attr/雾标志造成的」。
    if (gDualPaneProbe)
    {
        static int dbgDump = 0;
        if (gDualPaneProbe && (++dbgDump >= 20))
        {
            dbgDump = 0;
            GLint pf = 0;
            glGetIntegerv(GL_FRAMEBUFFER_BINDING, &pf);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, MainFramebuffer);
            static u8* bufp = nullptr;
            size_t need = (size_t)ScreenW * ScreenH * 4;
            if (!bufp) bufp = new u8[2048 * 1024 * 4];
            const char* dir = "/sdcard/Android/data/io.dualpane.app/files/";
            auto wppm = [&](GLenum rb, const char* name) {
                memset(bufp, 0, need);
                glReadBuffer(rb);
                glReadPixels(0, 0, ScreenW, ScreenH, GL_RGBA, GL_UNSIGNED_BYTE, bufp);
                char path[256];
                std::snprintf(path, sizeof(path), "%s%s", dir, name);
                if (FILE* f = fopen(path, "wb"))
                {
                    char hdr[64];
                    int hl = std::snprintf(hdr, sizeof(hdr), "P6\n%d %d\n255\n", ScreenW, ScreenH);
                    fwrite(hdr, 1, (size_t)hl, f);
                    for (int y = 0; y < ScreenH; y++)
                        for (int x = 0; x < ScreenW; x++)
                            fwrite(&bufp[((size_t)y * ScreenW + x) * 4], 1, 3, f);
                    fclose(f);
                }
            };
            wppm(GL_COLOR_ATTACHMENT0, "nds3d_c.ppm");
            // alpha 通道单独落一张灰度图：判「这块是没画（alpha=0）还是画了但颜色不对」
            {
                char path[256];
                std::snprintf(path, sizeof(path), "%snds3d_al.ppm", dir);
                if (FILE* f = fopen(path, "wb"))
                {
                    char hdr[64];
                    int hl = std::snprintf(hdr, sizeof(hdr), "P6\n%d %d\n255\n", ScreenW, ScreenH);
                    fwrite(hdr, 1, (size_t)hl, f);
                    for (int y = 0; y < ScreenH; y++)
                        for (int x = 0; x < ScreenW; x++)
                        {
                            u8 a = bufp[((size_t)y * ScreenW + x) * 4 + 3];
                            fwrite(&a, 1, 1, f); fwrite(&a, 1, 1, f); fwrite(&a, 1, 1, f);
                        }
                    fclose(f);
                }
            }
            wppm(GL_COLOR_ATTACHMENT1, "nds3d_a.ppm");
            glBindFramebuffer(GL_READ_FRAMEBUFFER, (GLuint)pf);
        }
    }
}


void GLRenderer3D::RenderFrame()
{
    u8 clrBitmapDirty;
    if (!Texcache.Update(clrBitmapDirty) && GPU3D.RenderFrameIdentical)
    {
        return;
    }

    // figure out which chunks of texture memory contain display captures
    int captureinfo[16];
    GPU.GetCaptureInfo_Texture(captureinfo);

    // if we're using a clear bitmap, set that up
    ClearBitmapDirty |= clrBitmapDirty;
    if (GPU3D.RenderDispCnt & (1<<14))
    {
        if (ClearBitmapDirty & (1<<0))
        {
            u16* vram = (u16*)&GPU.VRAMFlat_Texture[0x40000];
            for (int i = 0; i < 256*256; i++)
            {
                u16 color = vram[i];
                u32 r = (color << 1) & 0x3E; if (r) r++;
                u32 g = (color >> 4) & 0x3E; if (g) g++;
                u32 b = (color >> 9) & 0x3E; if (b) b++;
                u32 a = (color & 0x8000) ? 31 : 0;

                ClearBitmap[0][i] = r | (g << 8) | (b << 16) | (a << 24);
            }

            glBindTexture(GL_TEXTURE_2D, ClearBitmapTex[0]);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 256, 256, GL_RGBA_INTEGER, GL_UNSIGNED_BYTE, ClearBitmap[0]);
        }

        if (ClearBitmapDirty & (1<<1))
        {
            u16* vram = (u16*)&GPU.VRAMFlat_Texture[0x60000];
            for (int i = 0; i < 256*256; i++)
            {
                u16 val = vram[i];
                u32 depth = ((val & 0x7FFF) * 0x200) + 0x1FF;
                u32 fog = (val & 0x8000) << 9;

                ClearBitmap[1][i] = depth | fog;
            }

            glBindTexture(GL_TEXTURE_2D, ClearBitmapTex[1]);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 256, 256, GL_RED_INTEGER, GL_UNSIGNED_INT, ClearBitmap[1]);
        }

        ClearBitmapDirty = 0;
    }

    TexEnable = !!(GPU3D.RenderDispCnt & (1<<0));

    CurShaderID = -1;

    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, MainFramebuffer);

    ShaderConfig.uScreenSize[0] = ScreenW;
    ShaderConfig.uScreenSize[1] = ScreenH;
    ShaderConfig.uDispCnt = GPU3D.RenderDispCnt;

    for (int i = 0; i < 32; i++)
    {
        u16 c = GPU3D.RenderToonTable[i];
        u32 r = c & 0x1F;
        u32 g = (c >> 5) & 0x1F;
        u32 b = (c >> 10) & 0x1F;

        ShaderConfig.uToonColors[i][0] = (float)r / 31.0;
        ShaderConfig.uToonColors[i][1] = (float)g / 31.0;
        ShaderConfig.uToonColors[i][2] = (float)b / 31.0;
    }

    for (int i = 0; i < 8; i++)
    {
        u16 c = GPU3D.RenderEdgeTable[i];
        u32 r = c & 0x1F;
        u32 g = (c >> 5) & 0x1F;
        u32 b = (c >> 10) & 0x1F;

        ShaderConfig.uEdgeColors[i][0] = (float)r / 31.0;
        ShaderConfig.uEdgeColors[i][1] = (float)g / 31.0;
        ShaderConfig.uEdgeColors[i][2] = (float)b / 31.0;
    }

    {
        u32 c = GPU3D.RenderFogColor;
        u32 r = c & 0x1F;
        u32 g = (c >> 5) & 0x1F;
        u32 b = (c >> 10) & 0x1F;
        u32 a = (c >> 16) & 0x1F;

        ShaderConfig.uFogColor[0] = (float)r / 31.0;
        ShaderConfig.uFogColor[1] = (float)g / 31.0;
        ShaderConfig.uFogColor[2] = (float)b / 31.0;
        ShaderConfig.uFogColor[3] = (float)a / 31.0;
    }

    for (int i = 0; i < 34; i++)
    {
        u8 d = GPU3D.RenderFogDensityTable[i];
        ShaderConfig.uFogDensity[i][0] = (float)d / 127.0;
    }

    ShaderConfig.uFogOffset = GPU3D.RenderFogOffset;
    ShaderConfig.uFogShift = GPU3D.RenderFogShift;

    glBindBuffer(GL_UNIFORM_BUFFER, ShaderConfigUBO);
#ifdef __ANDROID__
    // GLES 没有 glMapBuffer，只有 glMapBufferRange（长度必须给全）
    void* unibuf = glMapBufferRange(GL_UNIFORM_BUFFER, 0, sizeof(ShaderConfig),
                                    GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT);
#else
    void* unibuf = glMapBuffer(GL_UNIFORM_BUFFER, GL_WRITE_ONLY);
#endif
    if (unibuf) memcpy(unibuf, &ShaderConfig, sizeof(ShaderConfig));
    glUnmapBuffer(GL_UNIFORM_BUFFER);

    glDisable(GL_SCISSOR_TEST);
    glEnable(GL_DEPTH_TEST);
    glEnable(GL_STENCIL_TEST);

    // 【0.1.243 诊断】光栅状态：视口 / 裁剪 / 是否开了 scissor（查「多边形只画到 x=192」）
    {
        static int dbgS = 0;
        if (gDualPaneProbe && (++dbgS >= 40))
        {
            dbgS = 0;
            GLint vp[4] = {0,0,0,0}; GLint sc[4] = {0,0,0,0};
            glGetIntegerv(GL_VIEWPORT, vp);
            glGetIntegerv(GL_SCISSOR_BOX, sc);
            char sb[200];
            std::snprintf(sb, sizeof(sb), "NDS3D 光栅: vp=%d,%d %dx%d scissor=%d %d,%d %dx%d 深度测试=%d",
                vp[0], vp[1], vp[2], vp[3],
                glIsEnabled(GL_SCISSOR_TEST) ? 1 : 0, sc[0], sc[1], sc[2], sc[3],
                glIsEnabled(GL_DEPTH_TEST) ? 1 : 0);
            dp_stage_line(sb);
        }
    }

    glViewport(0, 0, ScreenW, ScreenH);

    glDisable(GL_BLEND);
    glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glColorMaski(1, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glDepthMask(GL_TRUE);
    glStencilMask(0xFF);

    glDepthFunc(GL_ALWAYS);
    glStencilFunc(GL_ALWAYS, 0xFF, 0xFF);
    glStencilOp(GL_REPLACE, GL_REPLACE, GL_REPLACE);

    // clear buffers
    // TODO: check whether 'clear polygon ID' affects translucent polyID
    // (for example when alpha is 1..30)
    if (GPU3D.RenderDispCnt & (1<<14))
    {
        // clear bitmap
        glUseProgram(ClearShaderBitmap);

        u32 polyid = (GPU3D.RenderClearAttr1 >> 24) & 0x3F;

        float bitmapoffset[2];
        u8 xoff = (GPU3D.RenderClearAttr2 >> 16) & 0xFF;
        u8 yoff = (GPU3D.RenderClearAttr2 >> 24) & 0xFF;
        bitmapoffset[0] = (float)xoff / 256.0;
        bitmapoffset[1] = (float)yoff / 256.0;

        glUniform2f(ClearBitmapULoc[0], bitmapoffset[0], bitmapoffset[1]);
        glUniform1ui(ClearBitmapULoc[1], polyid);

        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, ClearBitmapTex[0]);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, ClearBitmapTex[1]);
    }
    else
    {
        // plain clear plane
        glUseProgram(ClearShaderPlain);

        u32 r = GPU3D.RenderClearAttr1 & 0x1F;
        u32 g = (GPU3D.RenderClearAttr1 >> 5) & 0x1F;
        u32 b = (GPU3D.RenderClearAttr1 >> 10) & 0x1F;
        u32 fog = (GPU3D.RenderClearAttr1 >> 15) & 0x1;
        u32 a = (GPU3D.RenderClearAttr1 >> 16) & 0x1F;
        u32 polyid = (GPU3D.RenderClearAttr1 >> 24) & 0x3F;
        u32 z = ((GPU3D.RenderClearAttr2 & 0x7FFF) * 0x200) + 0x1FF;

        /*if (r) r = r*2 + 1;
        if (g) g = g*2 + 1;
        if (b) b = b*2 + 1;*/

        glUniform4ui(ClearUniformLoc[0], r, g, b, a);
        glUniform1ui(ClearUniformLoc[1], z);
        glUniform1ui(ClearUniformLoc[2], polyid);
        glUniform1ui(ClearUniformLoc[3], fog);
    }

    glBindBuffer(GL_ARRAY_BUFFER, ClearVertexBufferID);
    glBindVertexArray(ClearVertexArrayID);
    glDrawArrays(GL_TRIANGLES, 0, 2*3);

    if (GPU3D.RenderNumPolygons)
    {
        int npolys = 0;
        int firsttrans = -1;
        for (u32 i = 0; i < GPU3D.RenderNumPolygons; i++)
        {
            if (GPU3D.RenderPolygonRAM[i]->Degenerate) continue;

            SetupPolygon(&PolygonList[npolys], GPU3D.RenderPolygonRAM[i]);
            if (firsttrans < 0 && GPU3D.RenderPolygonRAM[i]->Translucent)
                firsttrans = npolys;

            npolys++;
        }
        NumFinalPolys = npolys;
        NumOpaqueFinalPolys = firsttrans;

        BuildPolygons(&PolygonList[0], npolys, captureinfo);
        glBindBuffer(GL_ARRAY_BUFFER, VertexBufferID);
        glBufferSubData(GL_ARRAY_BUFFER, 0, NumVertices*8*4, VertexBuffer);

        // bind to access the index buffer
        glBindVertexArray(VertexArrayID);
        glBufferSubData(GL_ELEMENT_ARRAY_BUFFER, 0, NumIndices * 2, IndexBuffer);
        glBufferSubData(GL_ELEMENT_ARRAY_BUFFER, EdgeIndicesOffset * 2, NumEdgeIndices * 2, IndexBuffer + EdgeIndicesOffset);

        RenderSceneChunk(0, 192);
    }
}

u32* GLRenderer3D::GetLine(int line)
{
    return nullptr;
}

}
