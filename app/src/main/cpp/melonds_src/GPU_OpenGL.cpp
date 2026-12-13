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

#include <string.h>
#include <vector>
#include "NDS.h"
#include "GPU_OpenGL.h"

namespace melonDS
{
using Platform::Log;
using Platform::LogLevel;

// 【0.1.250-B】诊断探针总开关（定义在 jni_bridge.cpp，默认 0）：渲染路径里的逐帧取样/读回
// 都由它把关，关闭时一律不执行，避免 glReadPixels 强制管线同步把帧率打下来。
extern int gDualPaneProbe;

#ifdef __ANDROID__
// 0.1.92：GLES 没有 A1R5G5B5（GL_UNSIGNED_SHORT_1_5_5_5_REV）这个上传/读回格式，
// 只有 R5G5B5A1（GL_UNSIGNED_SHORT_5_5_5_1）。两边的 A 与 R 位置正好互换，
// 所以数据必须重排：上传前 BSwap1555，读回后反过来打包。
// 纹理内部格式仍是 GL_RGB5_A1，shader 里按整数采样（0..63 / 0..31）的语义不变。
static const void* GlesSwap1555(const void* src, size_t count)
{
    static thread_local std::vector<u16> buf;
    buf.resize(count);
    const u16* s = static_cast<const u16*>(src);
    for (size_t i = 0; i < count; i++) buf[i] = BSwap1555(s[i]);
    return buf.data();
}

/// GLES 读回只有 RGBA8：先读，再打包成 NDS 的 A1R5G5B5（只在 Capture 时走，不是每帧）
static void GlesReadPixels1555(int x, int y, int w, int h, void* dst)
{
    static thread_local std::vector<u8> buf;
    buf.resize((size_t)w * h * 4);
    glReadPixels(x, y, w, h, GL_RGBA, GL_UNSIGNED_BYTE, buf.data());
    u16* out = static_cast<u16*>(dst);
    for (int i = 0; i < w * h; i++)
    {
        u8 r = buf[(size_t)i * 4 + 0];
        u8 g = buf[(size_t)i * 4 + 1];
        u8 b = buf[(size_t)i * 4 + 2];
        u8 a = buf[(size_t)i * 4 + 3];
        // 反打包要跟 BSwap1555 对齐：DS 的 R 在 bit0..4、B 在 bit10..14
        out[i] = (u16)(((a >> 7) << 15) | ((b >> 3) << 10) | ((g >> 3) << 5) | (r >> 3));
    }
}
#endif

// 上传/读回的格式分发：Android 走重排，其它平台保持桌面 GL 原样
#ifdef __ANDROID__
#define DP_TEX1555(p, n)      GlesSwap1555((p), (n))
#define DP_READ1555(x,y,w,h,d) GlesReadPixels1555((x), (y), (w), (h), (d))
#else
#define DP_TEX1555(p, n)      (p)
#define DP_READ1555(x,y,w,h,d) glReadPixels((x), (y), (w), (h), GL_RGBA, GL_UNSIGNED_SHORT_1_5_5_5_REV, (d))
#endif

#include "OpenGL_shaders/FinalPassVS.h"
#include "OpenGL_shaders/FinalPassFS.h"
#include "OpenGL_shaders/CaptureVS.h"
#include "OpenGL_shaders/CaptureFS.h"
#include "OpenGL_shaders/CaptureDownscaleVS.h"
#include "OpenGL_shaders/CaptureDownscaleFS.h"
#include <android/log.h>
#define DPGLFAIL(tag) (Platform::Log(Platform::Error, "DP-GLFAIL %s:%d %s", __FILE__, __LINE__, tag), false)

// 【0.1.187】阶段日志入口（定义在 jni_bridge.cpp），探针只写文本，不参与渲染逻辑
extern "C" void dp_stage_line(const char* line);


GLRenderer::GLRenderer(melonDS::NDS& nds, bool compute)
    : Renderer(nds.GPU)
{
    AuxInputBuffer[0] = new u16[256 * 256];
    AuxInputBuffer[1] = new u16[256 * 192];

    Rend2D_A = std::make_unique<GLRenderer2D>(GPU.GPU2D_A, *this);
    Rend2D_B = std::make_unique<GLRenderer2D>(GPU.GPU2D_B, *this);

    // TODO, eventually: figure out a nicer way to support different 3D renderers?
    IsCompute = compute;
    if (IsCompute)
        Rend3D = std::make_unique<ComputeRenderer3D>(GPU.GPU3D, *this);
    else
        Rend3D = std::make_unique<GLRenderer3D>(GPU.GPU3D, *this);

    ScaleFactor = 0;
}

#define glTexParams(target, wrap) \
    glTexParameteri(target, GL_TEXTURE_WRAP_S, wrap); \
    glTexParameteri(target, GL_TEXTURE_WRAP_T, wrap); \
    glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_NEAREST); \
    glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_NEAREST);

bool GLRenderer::Init()
{
    assert(glEnable != nullptr);

    GLint uniloc;

    // compile shaders

    if (!OpenGL::CompileVertexFragmentProgram(FPShader,
                                              kFinalPassVS, kFinalPassFS,
                                              "2DFinalPassShader",
                                              {{"vPosition", 0}},
                                              {{"oTopColor", 0}, {"oBottomColor", 1}}))
        return DPGLFAIL("init");

    if (!OpenGL::CompileVertexFragmentProgram(CaptureShader,
                                              kCaptureVS, kCaptureFS,
                                              "2DCaptureShader",
                                              {{"vPosition", 0}, {"vTexcoord", 1}},
                                              {{"oColor", 0}}))
        return DPGLFAIL("init");

    if (!OpenGL::CompileVertexFragmentProgram(CapDownShader,
                                              kCaptureDownscaleVS, kCaptureDownscaleFS,
                                              "2DCaptureDownscaleShader",
                                              {{"vPosition", 0}},
                                              {{"oColor", 0}}))
        return DPGLFAIL("init");

    // vertex buffers

    const float rectvertices[2*2*3] = {
            0, 1,   1, 0,   1, 1,
            0, 1,   0, 0,   1, 0
    };

    glGenBuffers(1, &RectVtxBuffer);
    glBindBuffer(GL_ARRAY_BUFFER, RectVtxBuffer);
    glBufferData(GL_ARRAY_BUFFER, sizeof(rectvertices), rectvertices, GL_STATIC_DRAW);

    glGenVertexArrays(1, &RectVtxArray);
    glBindVertexArray(RectVtxArray);
    glEnableVertexAttribArray(0); // position
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), (void*)0);

    float vertices[12][2];
#define SETVERTEX(i, x, y) \
    vertices[i][0] = x; \
    vertices[i][1] = y;

    SETVERTEX(0, -1, 1);
    SETVERTEX(1, 1, -1);
    SETVERTEX(2, 1, 1);
    SETVERTEX(3, -1, 1);
    SETVERTEX(4, -1, -1);
    SETVERTEX(5, 1, -1);

#undef SETVERTEX

    // final pass vertex data: 2x position, 2x texcoord
    glGenBuffers(1, &FPVertexBufferID);
    glBindBuffer(GL_ARRAY_BUFFER, FPVertexBufferID);
    glBufferData(GL_ARRAY_BUFFER, sizeof(vertices), &vertices[0], GL_STATIC_DRAW);

    glGenVertexArrays(1, &FPVertexArrayID);
    glBindVertexArray(FPVertexArrayID);
    glEnableVertexAttribArray(0); // position
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), (void*)0);

    glGenFramebuffers(2, &FPOutputFB[0]);

    // capture vertex data: 2x position, 2x texcoord
    glGenBuffers(1, &CaptureVtxBuffer);
    glBindBuffer(GL_ARRAY_BUFFER, CaptureVtxBuffer);
    glBufferData(GL_ARRAY_BUFFER, 2 * 6 * 4 * sizeof(u16), nullptr, GL_STREAM_DRAW);

    glGenVertexArrays(1, &CaptureVtxArray);
    glBindVertexArray(CaptureVtxArray);
    glEnableVertexAttribArray(0); // position
    glVertexAttribIPointer(0, 2, GL_SHORT, 4 * sizeof(u16), (void*)0);
    glEnableVertexAttribArray(1); // texcoord
    glVertexAttribIPointer(1, 2, GL_SHORT, 4 * sizeof(u16), (void*)(2 * sizeof(u16)));

    // textures / framebuffers

    glGenTextures(1, &AuxInputTex);
    glBindTexture(GL_TEXTURE_2D_ARRAY, AuxInputTex);
    glTexParams(GL_TEXTURE_2D_ARRAY, GL_REPEAT);
    glTexImage3D(GL_TEXTURE_2D_ARRAY, 0, GL_RGB5_A1, 256, 256, 2, 0, GL_RGBA, GL_UNSIGNED_SHORT_1_5_5_5_REV, nullptr);

    glGenTextures(1, &CaptureVRAMTex);
    glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureVRAMTex);
    glTexParams(GL_TEXTURE_2D_ARRAY, GL_REPEAT);
    glGenFramebuffers(1, &CaptureVRAMFB);

    glGenTextures(2, FPOutputTex);
    for (int i = 0; i < 2; i++)
    {
        glBindTexture(GL_TEXTURE_2D_ARRAY, FPOutputTex[i]);
        glTexParams(GL_TEXTURE_2D_ARRAY, GL_CLAMP_TO_EDGE);
    }

    glGenTextures(1, &CaptureOutput256Tex);
    glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureOutput256Tex);
    glTexParams(GL_TEXTURE_2D_ARRAY, GL_REPEAT);
    glGenFramebuffers(4, CaptureOutput256FB);

    glGenTextures(1, &CaptureOutput128Tex);
    glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureOutput128Tex);
    glTexParams(GL_TEXTURE_2D_ARRAY, GL_REPEAT);
    glGenFramebuffers(16, CaptureOutput128FB);

    glGenTextures(1, &CaptureSyncTex);
    glBindTexture(GL_TEXTURE_2D, CaptureSyncTex);
    glTexParams(GL_TEXTURE_2D, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB5_A1, 256, 256, 0, GL_RGBA, GL_UNSIGNED_SHORT_1_5_5_5_REV, nullptr);

    glGenFramebuffers(1, &CaptureSyncFB);
    glBindFramebuffer(GL_FRAMEBUFFER, CaptureSyncFB);
    glFramebufferTexture(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, CaptureSyncTex, 0);
    glDrawBuffer(GL_COLOR_ATTACHMENT0);
    glReadBuffer(GL_COLOR_ATTACHMENT0);

    // UBOs

    glGenBuffers(1, &FPConfigUBO);
    glBindBuffer(GL_UNIFORM_BUFFER, FPConfigUBO);
    static_assert((sizeof(sFinalPassConfig) & 15) == 0);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(sFinalPassConfig), nullptr, GL_STREAM_DRAW);
    glBindBufferBase(GL_UNIFORM_BUFFER, 30, FPConfigUBO);

    glGenBuffers(1, &CaptureConfigUBO);
    glBindBuffer(GL_UNIFORM_BUFFER, CaptureConfigUBO);
    static_assert((sizeof(sCaptureConfig) & 15) == 0);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(sCaptureConfig), nullptr, GL_STREAM_DRAW);
    glBindBufferBase(GL_UNIFORM_BUFFER, 31, CaptureConfigUBO);

    // shader config

    glUseProgram(FPShader);

    uniloc = glGetUniformLocation(FPShader, "MainInputTexA");
    glUniform1i(uniloc, 0);
    uniloc = glGetUniformLocation(FPShader, "MainInputTexB");
    glUniform1i(uniloc, 1);
    uniloc = glGetUniformLocation(FPShader, "AuxInputTex");
    glUniform1i(uniloc, 2);

    uniloc = glGetUniformBlockIndex(FPShader, "ubFinalPassConfig");
    glUniformBlockBinding(FPShader, uniloc, 30);


    glUseProgram(CaptureShader);

    uniloc = glGetUniformLocation(CaptureShader, "InputTexA");
    glUniform1i(uniloc, 0);
    uniloc = glGetUniformLocation(CaptureShader, "InputTexB");
    glUniform1i(uniloc, 1);

    uniloc = glGetUniformBlockIndex(CaptureShader, "ubCaptureConfig");
    glUniformBlockBinding(CaptureShader, uniloc, 31);


    glUseProgram(CapDownShader);

    uniloc = glGetUniformLocation(CapDownShader, "InputTex");
    glUniform1i(uniloc, 0);

    CapDownInputLayerULoc = glGetUniformLocation(CapDownShader, "uInputLayer");


    auto rend2DA = dynamic_cast<GLRenderer2D*>(Rend2D_A.get());
    if (!rend2DA->InitShaders()) return DPGLFAIL("init");
    auto rend2DB = dynamic_cast<GLRenderer2D*>(Rend2D_B.get());
    if (!rend2DB->InitShaders(*rend2DA)) return DPGLFAIL("init");

    if (!Rend2D_A->Init()) return DPGLFAIL("init");
    if (!Rend2D_B->Init()) return DPGLFAIL("init");
    if (!Rend3D->Init()) return DPGLFAIL("init");

    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return true;
}

GLRenderer::~GLRenderer()
{
    glDeleteProgram(FPShader);
    glDeleteProgram(CaptureShader);
    glDeleteProgram(CapDownShader);

    glDeleteBuffers(1, &RectVtxBuffer);
    glDeleteVertexArrays(1, &RectVtxArray);

    glDeleteBuffers(1, &FPVertexBufferID);
    glDeleteVertexArrays(1, &FPVertexArrayID);

    glDeleteBuffers(1, &CaptureVtxBuffer);
    glDeleteVertexArrays(1, &CaptureVtxArray);

    glDeleteFramebuffers(2, FPOutputFB);
    glDeleteTextures(1, &AuxInputTex);
    glDeleteTextures(1, &CaptureVRAMTex);
    glDeleteTextures(2, FPOutputTex);

    delete[] AuxInputBuffer[0];
    delete[] AuxInputBuffer[1];

    glDeleteTextures(1, &CaptureOutput256Tex);
    glDeleteFramebuffers(4, CaptureOutput256FB);
    glDeleteTextures(1, &CaptureOutput128Tex);
    glDeleteFramebuffers(16, CaptureOutput128FB);
    glDeleteTextures(1, &CaptureSyncTex);
    glDeleteFramebuffers(1, &CaptureSyncFB);

    glDeleteBuffers(1, &FPConfigUBO);
    glDeleteBuffers(1, &CaptureConfigUBO);

    auto rend2D = dynamic_cast<GLRenderer2D*>(Rend2D_A.get());
    rend2D->DeleteShaders();
}

void GLRenderer::Reset()
{
    memset(&FinalPassConfig, 0, sizeof(FinalPassConfig));
    memset(&CaptureConfig, 0, sizeof(CaptureConfig));

    AuxUsageMask = 0;

    DispCntA = 0;
    DispCntB = 0;
    MasterBrightnessA = 0;
    MasterBrightnessB = 0;
    CaptureCnt = 0;

    NeedPartialRender = false;
    LastLine = 0;
    LastCapLine = 0;
    Aux0VRAMCap = -1;

    Rend2D_A->Reset();
    Rend2D_B->Reset();
    Rend3D->Reset();
}

void GLRenderer::Stop()
{
    // TODO clear buffers
    // TODO: do we even need this anymore?
}

void GLRenderer::PostSavestate()
{
    Reset();

    auto rend2D = dynamic_cast<GLRenderer2D*>(Rend2D_A.get());
    rend2D->PostSavestate();
    rend2D = dynamic_cast<GLRenderer2D*>(Rend2D_B.get());
    rend2D->PostSavestate();
}


void GLRenderer::SetRenderSettings(RendererSettings& settings)
{
    SetScaleFactor(settings.ScaleFactor);

    auto rend2d = dynamic_cast<GLRenderer2D*>(Rend2D_A.get());
    rend2d->SetScaleFactor(settings.ScaleFactor);

    rend2d = dynamic_cast<GLRenderer2D*>(Rend2D_B.get());
    rend2d->SetScaleFactor(settings.ScaleFactor);

    if (IsCompute)
    {
        auto rend3d = dynamic_cast<ComputeRenderer3D *>(Rend3D.get());
        rend3d->SetRenderSettings(settings.ScaleFactor, settings.HiresCoordinates);
    }
    else
    {
        auto rend3d = dynamic_cast<GLRenderer3D *>(Rend3D.get());
        rend3d->SetRenderSettings(settings.ScaleFactor, settings.BetterPolygons);
    }
}


void GLRenderer::SetScaleFactor(int scale)
{
    if (scale == ScaleFactor)
        return;

    ScaleFactor = scale;
    ScreenW = 256 * scale;
    ScreenH = 192 * scale;

    const GLenum fbassign2[] = {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1};

    glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureOutput256Tex);
    glTexImage3D(GL_TEXTURE_2D_ARRAY, 0, GL_RGBA, 256*ScaleFactor, 256*ScaleFactor, 4, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);

    for (int i = 0; i < 4; i++)
    {
        glBindFramebuffer(GL_FRAMEBUFFER, CaptureOutput256FB[i]);
        glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, CaptureOutput256Tex, 0, i);
        glDrawBuffer(GL_COLOR_ATTACHMENT0);
    }

    glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureOutput128Tex);
    glTexImage3D(GL_TEXTURE_2D_ARRAY, 0, GL_RGBA, 128*ScaleFactor, 128*ScaleFactor, 16, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);

    for (int i = 0; i < 16; i++)
    {
        glBindFramebuffer(GL_FRAMEBUFFER, CaptureOutput128FB[i]);
        glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, CaptureOutput128Tex, 0, i);
        glDrawBuffer(GL_COLOR_ATTACHMENT0);
    }

    glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureVRAMTex);
    glTexImage3D(GL_TEXTURE_2D_ARRAY, 0, GL_RGBA, 256*ScaleFactor, 256*ScaleFactor, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);

    glBindFramebuffer(GL_FRAMEBUFFER, CaptureVRAMFB);
    glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, CaptureVRAMTex, 0, 0);
    glReadBuffer(GL_COLOR_ATTACHMENT0);
    glDrawBuffer(GL_COLOR_ATTACHMENT0);

    for (int i = 0; i < 2; i++)
    {
        glBindTexture(GL_TEXTURE_2D_ARRAY, FPOutputTex[i]);
        glTexImage3D(GL_TEXTURE_2D_ARRAY, 0, GL_RGBA, ScreenW, ScreenH, 2, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);

        glBindFramebuffer(GL_FRAMEBUFFER, FPOutputFB[i]);
        glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, FPOutputTex[i], 0, 0);
        glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, FPOutputTex[i], 0, 1);
        glDrawBuffers(2, fbassign2);
    }

    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}


void GLRenderer::DrawScanline(u32 line)
{
    u32 dispcnt_a_diff = DispCntA ^ GPU.GPU2D_A.DispCnt;
    u32 dispcnt_b_diff = DispCntB ^ GPU.GPU2D_B.DispCnt;
    u32 capturecnt_diff = CaptureCnt ^ GPU.CaptureCnt;

    bool need_render = false;
    bool need_capture = false;

    if (dispcnt_a_diff & 0xF0000)
        need_render = true;
    else if (dispcnt_b_diff & 0x10000)
        need_render = true;
    else if (MasterBrightnessA != GPU.MasterBrightnessA ||
             MasterBrightnessB != GPU.MasterBrightnessB)
        need_render = true;

    if (GPU.CaptureEnable && (capturecnt_diff & 0x7FFFFFFF))
    {
        need_render = true;
        need_capture = true;
    }

    NeedPartialRender = need_render;
    Rend2D_A->DrawScanline(line);
    Rend2D_B->DrawScanline(line);

    if (need_render && (line > 0))
    {
        RenderScreen(LastLine, line);
        LastLine = line;
    }

    if (need_capture && (line > 0))
    {
        DoCapture(LastCapLine, line);
        LastCapLine = line;
    }

    DispCntA = GPU.GPU2D_A.DispCnt;
    DispCntB = GPU.GPU2D_B.DispCnt;
    MasterBrightnessA = GPU.MasterBrightnessA;
    MasterBrightnessB = GPU.MasterBrightnessB;
    CaptureCnt = GPU.CaptureCnt;

    FinalPassConfig.uScreenSwap[line] = GPU.ScreenSwap;

    u32 dispcnt = GPU.GPU2D_A.DispCnt;
    u32 dispmode = (dispcnt >> 16) & 0x3;
    u32 capcnt = GPU.CaptureCnt;
    u32 capsel = (capcnt >> 29) & 0x3;
    u32 capA = (capcnt >> 24) & 0x1;
    u32 capB = (capcnt >> 25) & 0x1;
    bool checkcap = GPU.CaptureEnable && (capsel != 0);

    if (GPU.CaptureEnable && (capsel != 1))
    {
        if (capA == 0)
            CaptureConfig.uSrcAOffset[line] = 0;
        else
        {
            int xpos = GPU.GPU3D.GetRenderXPos() & 0x1FF;
            xpos -= ((xpos & 0x100) << 1);
            CaptureConfig.uSrcAOffset[line] = (float)xpos / 256.f;
        }
    }

    if ((dispmode == 2) || (checkcap && (capB == 0)))
    {
        AuxUsageMask |= (1<<0);

        u32 vrambank = (dispcnt >> 18) & 0x3;
        u32 vramoffset = line * 256;
        u32 outoffset = line * 256;
        if (dispmode != 2)
        {
            u32 yoff = ((capcnt >> 26) & 0x3) << 14;
            vramoffset += yoff;
            outoffset += yoff;
        }

        vramoffset &= 0xFFFF;
        outoffset &= 0xFFFF;

        u16* adst = &AuxInputBuffer[0][outoffset];

        if (GPU.VRAMMap_LCDC & (1<<vrambank))
        {
            u16* vram = (u16*)GPU.VRAM[vrambank];

            for (int i = 0; i < 256; i++)
            {
                adst[i] = vram[vramoffset];
                vramoffset++;
            }
        }
        else
        {
            for (int i = 0; i < 256; i++)
            {
                adst[i] = 0;
            }
        }
    }

    if ((dispmode == 3) || (checkcap && (capB == 1)))
    {
        AuxUsageMask |= (1<<1);

        u16* adst = &AuxInputBuffer[1][line * 256];
        for (int i = 0; i < 256; i++)
        {
            adst[i] = GPU.DispFIFOBuffer[i];
        }
    }
}

void GLRenderer::DrawSprites(u32 line)
{
    Rend2D_A->DrawSprites(line);
    Rend2D_B->DrawSprites(line);
}


void GLRenderer::RenderScreen(int ystart, int yend)
{
    int backbuf = BackBuffer;
    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, FPOutputFB[backbuf]);

    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glDisable(GL_BLEND);
    glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glColorMaski(1, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glDepthMask(GL_FALSE);

    glViewport(0, 0, ScreenW, ScreenH);

    // TODO: adjust incoming vertices instead of doing this?
    glEnable(GL_SCISSOR_TEST);
    glScissor(0, ystart * ScaleFactor, ScreenW, (yend-ystart) * ScaleFactor);

    int vramcap = -1;
    if (AuxUsageMask & (1<<0))
    {
        u32 vrambank = (DispCntA >> 18) & 0x3;
        if (GPU.VRAMMap_LCDC & (1<<vrambank))
            vramcap = GPU.GetCaptureBlock_LCDC(vrambank << 17);
    }
    Aux0VRAMCap = vramcap;

    if (!GPU.ScreensEnabled)
    {
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
    }
    else
    {
        glUseProgram(FPShader);

        FinalPassConfig.uScaleFactor = ScaleFactor;
        FinalPassConfig.uDispModeA = (DispCntA >> 16) & 0x3;
        FinalPassConfig.uDispModeB = (DispCntB >> 16) & 0x1;
        FinalPassConfig.uBrightModeA = (MasterBrightnessA >> 14) & 0x3;
        FinalPassConfig.uBrightModeB = (MasterBrightnessB >> 14) & 0x3;
        FinalPassConfig.uBrightFactorA = std::min(MasterBrightnessA & 0x1F, 16);
        FinalPassConfig.uBrightFactorB = std::min(MasterBrightnessB & 0x1F, 16);

        if (AuxUsageMask)
        {
            glBindTexture(GL_TEXTURE_2D_ARRAY, AuxInputTex);
            if ((AuxUsageMask & (1<<0)) && (vramcap == -1))
            {
                glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, 0, 256, 256, 1, GL_RGBA,
                                GL_UNSIGNED_SHORT_1_5_5_5_REV,
                                DP_TEX1555(AuxInputBuffer[0], 256 * 256));
            }
            if (AuxUsageMask & (1<<1))
            {
                glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, 1, 256, 192, 1, GL_RGBA,
                                GL_UNSIGNED_SHORT_1_5_5_5_REV,
                                DP_TEX1555(AuxInputBuffer[1], 256 * 192));
            }
        }

        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, OutputTex2D[0]);

        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, OutputTex2D[1]);

        glActiveTexture(GL_TEXTURE2);
        u32 modeA = (DispCntA >> 16) & 0x3;
        if ((modeA == 2) && (vramcap != -1))
        {
            glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureOutput256Tex);
            FinalPassConfig.uAuxLayer = vramcap >> 2;
            FinalPassConfig.uAuxColorFactor = 63.75f;
        }
        else if (modeA >= 2)
        {
            glBindTexture(GL_TEXTURE_2D_ARRAY, AuxInputTex);
            FinalPassConfig.uAuxLayer = (modeA - 2);
            FinalPassConfig.uAuxColorFactor = 62.f;
        }

        glBindBuffer(GL_UNIFORM_BUFFER, FPConfigUBO);
        glBufferSubData(GL_UNIFORM_BUFFER, 0, sizeof(FinalPassConfig), &FinalPassConfig);

        glBindBuffer(GL_ARRAY_BUFFER, FPVertexBufferID);
        glBindVertexArray(FPVertexArrayID);
        glDrawArrays(GL_TRIANGLES, 0, 2*3);
    }

    glDisable(GL_SCISSOR_TEST);

    // 【0.1.230 诊断】就在本帧最终 pass 刚画完的一刻取样：此刻 FPOutputTex[backbuf] 与本帧的
    // OutputTex2D[*] / OutputTex3D / 捕获 bank 属于**同一帧**（之前放在 VBlank 里，末级是上一帧、
    // 2D 层是这一帧，跨帧错位导致「末级和 2D 内容对不上」的假象）。
    // 判读口径：右侧 64 列若为一片纯色且本帧 2D 合成是全宽内容 ⇒ 缺陷在本帧最终 pass；
    //           若 2D 合成自己就缺右边一块 ⇒ 缺陷在 melonDS 的 2D/BG 合成。
    // 【0.1.250-B】这一整块必须由探针总闸把关：它每帧都做一次整行 glReadPixels（强制管线同步）
    // + 256 列比较 + 落盘，实测把 NDS 内核单帧从 ~14ms 抬到 ~68ms（重装机兵2 只剩 14fps）。
    // 0.1.230 加它时忘了设开关，这是「探针属性=0 但 NDS 仍然卡」的真正原因。
    // 需要时 `adb shell setprop debug.dualpane.ndsprobe 1` 再重启 App。
    if (gDualPaneProbe)
    {
        static GLuint dpFB = 0;
        if (!dpFB) glGenFramebuffers(1, &dpFB);
        static std::vector<u8> drow;
        GLint prevF = 0;
        glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevF);
        glBindFramebuffer(GL_FRAMEBUFFER, dpFB);
        glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, FPOutputTex[backbuf], 0, 0);
        drow.assign((size_t)ScreenW * 4, 0);
        int ry = ScreenH - 1 - 96 * ScaleFactor;
        if (ry < 0) ry = 0;
        glReadPixels(0, ry, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, drow.data());
        u32 dc[256];
        for (int c = 0; c < 256; c++)
        {
            int px = (c * ScaleFactor) + (ScaleFactor / 2);
            if (px >= ScreenW) px = ScreenW - 1;
            const u8* p = &drow[(size_t)px * 4];
            dc[c] = ((u32)p[0] << 16) | ((u32)p[1] << 8) | p[2];
        }
        int dtail = 1;
        for (int c = 254; c >= 0; c--) { if (dc[c] == dc[255]) dtail++; else break; }
        if (dtail >= 32)
        {
            char db[240];
            std::snprintf(db, sizeof(db),
                "NDS3D 同帧缺陷: 末级 尾纯=%d列 [191=%06X 192=%06X 224=%06X 255=%06X] modeA=%d AuxMask=%08X vramcap=%d",
                dtail, (unsigned)dc[191], (unsigned)dc[192], (unsigned)dc[224], (unsigned)dc[255],
                (int)((DispCntA >> 16) & 0x3), (unsigned)AuxUsageMask, vramcap);
            dp_stage_line(db);

            // 【0.1.243 诊断】同帧对照：末级输出 vs 同一帧的 2D 层合成（OutputTex2D[0]）
            {
                static std::vector<u8> drow2;
                drow2.assign((size_t)ScreenW * 4, 0);
                glBindFramebuffer(GL_FRAMEBUFFER, dpFB);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, OutputTex2D[0], 0);
                glReadPixels(0, ry, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, drow2.data());
                auto pc2 = [&](int c) { int pp = (c * ScaleFactor) + (ScaleFactor / 2); if (pp >= ScreenW) pp = ScreenW - 1; const u8* q = &drow2[(size_t)pp * 4]; return ((u32)q[0] << 16) | ((u32)q[1] << 8) | q[2]; };
                int same = 0;
                for (int c = 0; c < 256; c++) { if (pc2(c) == dc[c]) same++; }
                char db2[240];
                std::snprintf(db2, sizeof(db2), "NDS3D 同帧对照: 2D层 [191=%06X 192=%06X 224=%06X 255=%06X] 与末级同色列=%d/256",
                    (unsigned)pc2(191), (unsigned)pc2(192), (unsigned)pc2(224), (unsigned)pc2(255), same);
                dp_stage_line(db2);

            // 【0.1.243 诊断】同帧 3D 层：直接在缺陷帧读 OutputTex3D 的一行
            if (OutputTex3D != 0)
            {
                static std::vector<u8> drow3;
                drow3.assign((size_t)ScreenW * 4, 0);
                glBindFramebuffer(GL_FRAMEBUFFER, dpFB);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, OutputTex3D, 0);
                glReadPixels(0, ry, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, drow3.data());
                auto pc3 = [&](int c) { int pp = (c * ScaleFactor) + (ScaleFactor / 2); if (pp >= ScreenW) pp = ScreenW - 1; const u8* q = &drow3[(size_t)pp * 4]; return ((u32)q[0] << 16) | ((u32)q[1] << 8) | q[2]; };
                char db3[240];
                std::snprintf(db3, sizeof(db3), "NDS3D 同帧3D层: [160=%06X 191=%06X 192=%06X 224=%06X 255=%06X]",
                    (unsigned)pc3(160), (unsigned)pc3(191), (unsigned)pc3(192), (unsigned)pc3(224), (unsigned)pc3(255));
                dp_stage_line(db3);
            }
            }

            static std::vector<u8> px;
            const char* dir = "/sdcard/Android/data/io.dualpane.app/files/";
            auto dumpTex = [&](GLuint tex, int layer, int w, int h, const char* name) {
                if (!tex) return;
                px.assign((size_t)w * h * 4, 0);
                glBindFramebuffer(GL_FRAMEBUFFER, dpFB);
                if (layer >= 0)
                    glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, tex, 0, layer);
                else
                    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
                glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
                std::string path = std::string(dir) + name;
                if (FILE* f = fopen(path.c_str(), "wb"))
                {
                    char hdr[64];
                    int hl = std::snprintf(hdr, sizeof(hdr), "P6\n%d %d\n255\n", w, h);
                    fwrite(hdr, 1, (size_t)hl, f);
                    for (int y = 0; y < h; y++)
                        for (int x = 0; x < w; x++)
                            fwrite(&px[((size_t)y * w + x) * 4], 1, 3, f);
                    fclose(f);
                }
            };
            auto* r2d = static_cast<GLRenderer2D*>(Rend2D_A.get());
            dumpTex(FPOutputTex[backbuf], 0, ScreenW, ScreenH, "now_finalA.ppm");
            dumpTex(FPOutputTex[backbuf], 1, ScreenW, ScreenH, "now_finalB.ppm");
            dumpTex(OutputTex2D[0], -1, ScreenW, ScreenH, "now_out2d0.ppm");
            dumpTex(OutputTex3D, -1, ScreenW, ScreenH, "now_3d.ppm");
            for (int i = 0; i < 4; i++)
                dumpTex(r2d->BGLayerTex[i], -1, ScreenW, ScreenH,
                        (std::string("now_bg") + char('0' + i) + ".ppm").c_str());
            for (int b = 0; b < 4; b++)
                dumpTex(CaptureOutput256Tex, b, 256, 256,
                        (std::string("now_cap") + char('0' + b) + ".ppm").c_str());

            // 3D 纹理的 alpha 覆盖图：alpha=0 的像素涂成品红，一眼看出 3D 层到底写了哪几列
            {
                px.assign((size_t)ScreenW * ScreenH * 4, 0);
                glBindFramebuffer(GL_FRAMEBUFFER, dpFB);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, OutputTex3D, 0);
                glReadPixels(0, 0, ScreenW, ScreenH, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
                if (FILE* f = fopen((std::string(dir) + "now_3d_cov.ppm").c_str(), "wb"))
                {
                    char hdr[64];
                    int hl = std::snprintf(hdr, sizeof(hdr), "P6\n%d %d\n255\n", ScreenW, ScreenH);
                    fwrite(hdr, 1, (size_t)hl, f);
                    for (int y = 0; y < ScreenH; y++)
                        for (int x = 0; x < ScreenW; x++)
                        {
                            const u8* p = &px[((size_t)y * ScreenW + x) * 4];
                            u8 o[3];
                            if (p[3] == 0) { o[0] = 255; o[1] = 0; o[2] = 255; }
                            else { o[0] = p[0]; o[1] = p[1]; o[2] = p[2]; }
                            fwrite(o, 1, 3, f);
                        }
                    fclose(f);
                }
                // 右侧 64 列的 alpha 采样
                char ab[200];
                int y2 = ScreenH / 2;
                int ax192 = px[((size_t)y2 * ScreenW + 192 * ScaleFactor) * 4 + 3];
                int ax224 = px[((size_t)y2 * ScreenW + 224 * ScaleFactor) * 4 + 3];
                int ax255 = px[((size_t)y2 * ScreenW + (ScreenW - 1)) * 4 + 3];
                std::snprintf(ab, sizeof(ab), "NDS3D 3D透明: alpha[192]=%d [224]=%d [255]=%d ClearAttr1=%08X ClearAttr2=%08X 多边形=%d",
                              ax192, ax224, ax255, (unsigned)GPU.GPU3D.RenderClearAttr1,
                              (unsigned)GPU.GPU3D.RenderClearAttr2, (int)GPU.GPU3D.RenderNumPolygons);
                dp_stage_line(ab);
            }
        }
        glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prevF);
    }
}

void GLRenderer::VBlank()
{
    Rend2D_A->VBlank();
    Rend2D_B->VBlank();

    // 【0.1.187 诊断】「框一样大、画面一上一下」：怀疑上屏（引擎A，带3D层）与下屏（引擎B）
    // 的输出相差若干扫描行，或者逐行屏交换（POWCNT1 bit15）在这一帧被切成了两段。
    // 每 60 帧落一行，判读口径：
    //   A模式/B模式 = DispCnt 的 bit16-17（0=关屏白、1=BG/OBJ、2/3=VRAM显示/FIFO）；
    //   屏交换=1 且 3D使能A=0 ⇒ 3D 被挂到了下屏，上屏只能是 2D；
    //   捕获=1 时 CaptureCnt 的源/目标决定是不是「3D 拷一份到另一屏」的玩法。
    {
        static int dbgV = 0;
        if (gDualPaneProbe && (++dbgV >= 60))
        {
            dbgV = 0;
            char b[240];
            std::snprintf(b, sizeof(b),
                "NDS3D 交换: POWCNT1=%04X 屏交换=%d A模式=%d B模式=%d 3D使能A=%d 3D使能B=%d CaptureCnt=%08X 捕获=%d 引擎A=%d 引擎B=%d",
                GPU.PowerCnt1Value, GPU.ScreenSwap ? 1 : 0,
                (int)((DispCntA >> 16) & 0x3), (int)((DispCntB >> 16) & 0x1),
                (DispCntA & (1<<3)) ? 1 : 0, (DispCntB & (1<<3)) ? 1 : 0,
                GPU.CaptureCnt, GPU.CaptureEnable ? 1 : 0,
                GPU.GPU2D_A.Enabled ? 1 : 0, GPU.GPU2D_B.Enabled ? 1 : 0);
            dp_stage_line(b);

            // 【0.1.226 诊断】CG 右侧平坦竖条归属：读回 3D 输出纹理一行，直接看「3D 引擎自己」
            // 写到第几列。判读口径：
            //   尾部同色 ≈ 64 列 ⇒ 3D 引擎只画了左边 192 列，右侧是 3D 清屏色（问题在 3D 光栅化/视口）
            //   尾部同色 ≈ 0     ⇒ 3D 纹理是全宽的，竖条是 2D 合成/捕获那一段把宽度当成 192（问题在合成）
            if ((DispCntA & (1 << 3)) && (OutputTex3D != 0))
            {
                static GLuint dbgFB = 0;
                if (!dbgFB) glGenFramebuffers(1, &dbgFB);
                static std::vector<u8> dbgRow;
                dbgRow.assign((size_t)ScreenW * 4, 0);
                GLint prevFB = 0;
                glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevFB);
                glBindFramebuffer(GL_FRAMEBUFFER, dbgFB);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                                       GL_TEXTURE_2D, OutputTex3D, 0);
                GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
                glReadPixels(0, ScreenH / 2, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, dbgRow.data());
                GLenum err = glGetError();
                glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prevFB);

                // 按 256 个逻辑列取样（缩放时取每列的中间像素）
                u32 col[256];
                u8 alp[256];
                for (int c = 0; c < 256; c++)
                {
                    int px = (c * ScaleFactor) + (ScaleFactor / 2);
                    if (px >= ScreenW) px = ScreenW - 1;
                    const u8* p = &dbgRow[(size_t)px * 4];
                    col[c] = ((u32)p[0] << 16) | ((u32)p[1] << 8) | (u32)p[2];
                    alp[c] = p[3];
                }
                int tail = 1;
                for (int c = 254; c >= 0; c--)
                {
                    if (col[c] == col[255]) tail++;
                    else break;
                }
                // 逐行看 3D 层的水平偏移：若行与行之间差 192/64/其它，说明这一帧中途改过 RenderXPos
                auto* r2d = static_cast<GLRenderer2D*>(Rend2D_A.get());
                auto off = [&](int line) { return (int)r2d->ScanlineConfig.uScanline[line].BGOffset[0][0]; };

                // 右侧 64 列（192..255）与「左移 64 列」的相似度：≈0 说明右带是左边内容卷回来的
                auto dupdiff = [](const u32* cols) {
                    int sum = 0;
                    for (int c = 192; c < 256; c++)
                    {
                        int a = (int)cols[c], b = (int)cols[c - 64];
                        sum += std::abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF));
                        sum += std::abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF));
                        sum += std::abs((a & 0xFF) - (b & 0xFF));
                    }
                    return sum / (64 * 3);
                };

                char b2[300];
                auto& bg0 = r2d->LayerConfig.uBGConfig[0];
                std::snprintf(b2, sizeof(b2),
                    "NDS3D 3D覆盖: FBO=%04X 尾部同色=%d列 卷回差=%d RGB[192=%06X 224=%06X 255=%06X] A[192=%d 224=%d] BG0[Size=%u,%u Type=%u Pal=%u Tile=%u Map=%u Clamp=%u] 3Dx位=%d",
                    (unsigned)st, tail, dupdiff(col),
                    (unsigned)col[192], (unsigned)col[224], (unsigned)col[255],
                    alp[192], alp[224],
                    (unsigned)bg0.Size[0], (unsigned)bg0.Size[1], (unsigned)bg0.Type,
                    (unsigned)bg0.PalOffset, (unsigned)bg0.TileOffset, (unsigned)bg0.MapOffset,
                    (unsigned)bg0.Clamp, GPU.GPU3D.GetRenderXPos());
                dp_stage_line(b2);

                // 【0.1.226 诊断】整幅 dump 3D 输出纹理（PPM P6，行 0 = GL 底部），
                // 拉回本机就能肉眼看「3D 那张图本身是不是缺右边一块」。
                {
                    static int dumpTick = 0;
                    if (++dumpTick >= 10)
                    {
                        dumpTick = 0;
                        static std::vector<u8> pix;
                        const char* dir = "/sdcard/Android/data/io.dualpane.app/files/";
                        auto dumpOne = [&](GLuint fboTarget, GLuint tex, int layer, const char* name) {
                            pix.assign((size_t)ScreenW * ScreenH * 4, 0);
                            glBindFramebuffer(GL_FRAMEBUFFER, fboTarget);
                            if (layer >= 0)
                                glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, tex, 0, layer);
                            else
                                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
                            glReadPixels(0, 0, ScreenW, ScreenH, GL_RGBA, GL_UNSIGNED_BYTE, pix.data());
                            std::string path = std::string(dir) + name;
                            if (FILE* f = fopen(path.c_str(), "wb"))
                            {
                                char hdr[64];
                                int hl = std::snprintf(hdr, sizeof(hdr), "P6\n%d %d\n255\n", ScreenW, ScreenH);
                                fwrite(hdr, 1, (size_t)hl, f);
                                for (int y = 0; y < ScreenH; y++)
                                    for (int x = 0; x < ScreenW; x++)
                                        fwrite(&pix[((size_t)y * ScreenW + x) * 4], 1, 3, f);
                                fclose(f);
                            }
                        };
                        // 快门式三连拍：3D 层原纹理 + 两块最终输出，同一帧内取完，便于和手机截图一一对应
                        dumpOne(dbgFB, OutputTex3D, -1, "nds3d_dump.ppm");
                        if (FPOutputTex[0] != 0) dumpOne(dbgFB, FPOutputTex[0], 0, "nds_final0.ppm");
                        if (FPOutputTex[1] != 0) dumpOne(dbgFB, FPOutputTex[1], 0, "nds_final1.ppm");
                        // 再往下追一层：引擎 A 的四张 2D 层位图 + 合成结果（final pass 之前）
                        for (int i = 0; i < 4; i++)
                        {
                            if (r2d->BGLayerTex[i] != 0)
                                dumpOne(dbgFB, r2d->BGLayerTex[i], -1,
                                        (std::string("nds_bg") + char('0' + i) + ".ppm").c_str());
                        }
                        if (OutputTex2D[0] != 0) dumpOne(dbgFB, OutputTex2D[0], -1, "nds_out2d0.ppm");
                        if (OutputTex2D[1] != 0) dumpOne(dbgFB, OutputTex2D[1], -1, "nds_out2d1.ppm");
                        glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prevFB);
                    }
                }
            }

            // 【0.1.227 诊断】竖缝归属再下一层：引擎A 的四张 BG 层位图 + 2D 合成输出，各取第 96 行，
            // 看右侧 192..255 列是不是「一片纯色」。判读口径：
            //   某一层自己「尾纯≈64列」 ⇒ 这一层就缺右边一块（看它的 MapOffset/TileOffset 与 BGOffset）
            //   四张 BG 都是画面、只有 2DoutA 尾纯 ⇒ 问题在合成 pass（layercol 混合/BackColor）
            {
                auto* r2d = static_cast<GLRenderer2D*>(Rend2D_A.get());
                struct { GLuint tex; const char* tag; } items[5] = {
                    { r2d->BGLayerTex[0], "BG0" },
                    { r2d->BGLayerTex[1], "BG1" },
                    { r2d->BGLayerTex[2], "BG2" },
                    { r2d->BGLayerTex[3], "BG3" },
                    { OutputTex2D[0],     "2DoutA" },
                };
                static GLuint dbgFB3 = 0;
                if (!dbgFB3) glGenFramebuffers(1, &dbgFB3);
                static std::vector<u8> lrow;
                GLint prevFB3 = 0;
                glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevFB3);
                int gy = 96 * ScaleFactor; // 2D 家族（BG 层 / 2D 合成输出）行 0 在底部，取同一逻辑行
                if (gy >= ScreenH) gy = ScreenH - 1;
                for (int k = 0; k < 5; k++)
                {
                    if (items[k].tex == 0) continue;
                    glBindFramebuffer(GL_FRAMEBUFFER, dbgFB3);
                    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                                           GL_TEXTURE_2D, items[k].tex, 0);
                    lrow.assign((size_t)ScreenW * 4, 0);
                    glReadPixels(0, gy, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, lrow.data());
                    u32 c256[256];
                    for (int c = 0; c < 256; c++)
                    {
                        int px = (c * ScaleFactor) + (ScaleFactor / 2);
                        if (px >= ScreenW) px = ScreenW - 1;
                        const u8* p = &lrow[(size_t)px * 4];
                        c256[c] = ((u32)p[0] << 16) | ((u32)p[1] << 8) | (u32)p[2];
                    }
                    int tail = 1;
                    for (int c = 254; c >= 0; c--) { if (c256[c] == c256[255]) tail++; else break; }
                    int uniq = 1; // 192..255 内与前一个不同的颜色个数
                    for (int c = 193; c < 256; c++) if (c256[c] != c256[c - 1]) uniq++;
                    char lb[256];
                    std::snprintf(lb, sizeof(lb),
                        "NDS3D 层: %s 尾纯=%d列 192..255变化=%d [191=%06X 192=%06X 224=%06X 255=%06X]",
                        items[k].tag, tail, uniq,
                        (unsigned)c256[191], (unsigned)c256[192],
                        (unsigned)c256[224], (unsigned)c256[255]);
                    dp_stage_line(lb);
                }
                glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prevFB3);
            }

            // 【0.1.228 诊断】只在「末级输出第 96 行右侧真的出现平坦竖条」时落盘整组图层。
            // 之前固定每 10 次探针抓一组，采到的都是无缺陷的普通帧；改成事件触发，抓到的才是缺陷帧。
            if ((OutputTex2D[0] != 0) && (OutputTex2D[1] != 0) && (FPOutputTex[0] != 0))
            {
                static GLuint dbgFB4 = 0;
                if (!dbgFB4) glGenFramebuffers(1, &dbgFB4);
                static std::vector<u8> frow4;
                GLint prev4 = 0;
                glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev4);
                glBindFramebuffer(GL_FRAMEBUFFER, dbgFB4);
                glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, FPOutputTex[0], 0, 0);
                frow4.assign((size_t)ScreenW * 4, 0);
                int gy4 = ScreenH - 1 - 96 * ScaleFactor;
                if (gy4 < 0) gy4 = 0;
                glReadPixels(0, gy4, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, frow4.data());
                u32 fc[256];
                for (int c = 0; c < 256; c++)
                {
                    int px = (c * ScaleFactor) + (ScaleFactor / 2);
                    if (px >= ScreenW) px = ScreenW - 1;
                    const u8* p = &frow4[(size_t)px * 4];
                    fc[c] = ((u32)p[0] << 16) | ((u32)p[1] << 8) | (u32)p[2];
                }
                int ftail = 1;
                for (int c = 254; c >= 0; c--) { if (fc[c] == fc[255]) ftail++; else break; }
                if (false && ftail >= 32) // 改用 RenderScreen 末尾的「同帧」取样，这里已停用
                {
                    char hb[240];
                    std::snprintf(hb, sizeof(hb),
                        "NDS3D 缺陷帧: 末级A 尾纯=%d列 [191=%06X 192=%06X 224=%06X 255=%06X] DispCntA=%08X DispCntB=%08X",
                        ftail, (unsigned)fc[191], (unsigned)fc[192], (unsigned)fc[224], (unsigned)fc[255],
                        (unsigned)DispCntA, (unsigned)DispCntB);
                    dp_stage_line(hb);

                    static std::vector<u8> pix4;
                    const char* dir = "/sdcard/Android/data/io.dualpane.app/files/";
                    auto dumpOne = [&](GLuint tex, int layer, const char* name) {
                        if (!tex) return;
                        pix4.assign((size_t)ScreenW * ScreenH * 4, 0);
                        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
                        if (layer >= 0)
                            glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, tex, 0, layer);
                        else
                            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
                        glReadPixels(0, 0, ScreenW, ScreenH, GL_RGBA, GL_UNSIGNED_BYTE, pix4.data());
                        std::string path = std::string(dir) + name;
                        if (FILE* f = fopen(path.c_str(), "wb"))
                        {
                            char hdr[64];
                            int hl = std::snprintf(hdr, sizeof(hdr), "P6\n%d %d\n255\n", ScreenW, ScreenH);
                            fwrite(hdr, 1, (size_t)hl, f);
                            for (int y = 0; y < ScreenH; y++)
                                for (int x = 0; x < ScreenW; x++)
                                    fwrite(&pix4[((size_t)y * ScreenW + x) * 4], 1, 3, f);
                            fclose(f);
                        }
                    };
                    auto* r2d = static_cast<GLRenderer2D*>(Rend2D_A.get());
                    for (int i = 0; i < 4; i++)
                        dumpOne(r2d->BGLayerTex[i], -1, (std::string("bad_bg") + char('0' + i) + ".ppm").c_str());
                    dumpOne(OutputTex2D[0], -1, "bad_out2d0.ppm");
                    dumpOne(OutputTex3D, -1, "bad_3d.ppm");
                    dumpOne(FPOutputTex[0], 0, "bad_final0.ppm");

                    // 同一帧把每层的行数据也打出来（判断哪一层带走内容）
                    for (int i = 0; i < 4; i++)
                    {
                        auto& bg = r2d->LayerConfig.uBGConfig[i];
                        char lb[280];
                        std::snprintf(lb, sizeof(lb),
                            "NDS3D 缺陷层: BG%d tex=%u Size=%u,%u Type=%u Map=%u Tile=%u Clamp=%u BGOffset=%u",
                            i, (unsigned)r2d->BGLayerTex[i], (unsigned)bg.Size[0], (unsigned)bg.Size[1],
                            (unsigned)bg.Type, (unsigned)bg.MapOffset, (unsigned)bg.TileOffset,
                            (unsigned)bg.Clamp, (unsigned)r2d->ScanlineConfig.uScanline[96].BGOffset[i][0]);
                        dp_stage_line(lb);
                    }

                    // 【0.1.229 诊断】上屏走的是 VRAM 显示（modeA==2 + vramcap），最终 pass 读的是
                    // CaptureOutput256Tex 的某一层。把四个捕获 bank 整幅落盘，看「竖缝」是不是已经
                    // 在捕获结果里；同时在右侧 64 列统计纯色列数。
                    {
                        char cb[240];
                        std::snprintf(cb, sizeof(cb),
                            "NDS3D 捕获: AuxMask=%08X Aux0VRAMCap=%d CapCnt=%08X srcA=%d dstblock=%d dstoff=%d capsize=%d dstmode=%d modeA=%d",
                            (unsigned)AuxUsageMask, Aux0VRAMCap, (unsigned)CaptureCnt,
                            (int)((CaptureCnt >> 24) & 0x1), (int)((CaptureCnt >> 16) & 0x3),
                            (int)((CaptureCnt >> 18) & 0x3), (int)((CaptureCnt >> 20) & 0x3),
                            (int)((CaptureCnt >> 29) & 0x3), (int)((DispCntA >> 16) & 0x3));
                        dp_stage_line(cb);

                        static std::vector<u8> cbuf;
                        const char* dir = "/sdcard/Android/data/io.dualpane.app/files/";
                        for (int b = 0; b < 4; b++)
                        {
                            cbuf.assign((size_t)256 * 256 * 4, 0);
                            glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                                                      CaptureOutput256Tex, 0, b);
                            glReadPixels(0, 0, 256, 256, GL_RGBA, GL_UNSIGNED_BYTE, cbuf.data());
                            std::string path = std::string(dir) + "bad_cap" + char('0' + b) + ".ppm";
                            if (FILE* f = fopen(path.c_str(), "wb"))
                            {
                                char hdr[64];
                                int hl = std::snprintf(hdr, sizeof(hdr), "P6\n256 256\n255\n");
                                fwrite(hdr, 1, (size_t)hl, f);
                                for (int y = 0; y < 256; y++)
                                    for (int x = 0; x < 256; x++)
                                        fwrite(&cbuf[((size_t)y * 256 + x) * 4], 1, 3, f);
                                fclose(f);
                            }
                            // 第 96 行右侧 64 列纯色统计
                            int tailc = 1;
                            u32 last = 0xFFFFFFFF;
                            const u8* p = &cbuf[((size_t)(255 - 96) * 256 + 255) * 4];
                            last = ((u32)p[0] << 16) | ((u32)p[1] << 8) | p[2];
                            for (int x = 254; x >= 0; x--)
                            {
                                const u8* q = &cbuf[((size_t)(255 - 96) * 256 + x) * 4];
                                u32 cv = ((u32)q[0] << 16) | ((u32)q[1] << 8) | q[2];
                                if (cv == last) tailc++; else break;
                            }
                            char tb[128];
                            std::snprintf(tb, sizeof(tb), "NDS3D 捕获层: bank%d 尾纯=%d列 255列=%06X", b, tailc, (unsigned)last);
                            dp_stage_line(tb);
                        }
                    }
                }
                glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev4);
            }

            // 【0.1.226 诊断】最终合成结果的两块输出（FPOutputTex[0]/[1]）各取第 96 行，
            // 打印 192/224 列的颜色与 alpha，配合「屏交换」判断哪块是上屏、右侧到底丢没丢内容。
            if ((FPOutputTex[0] != 0) && (FPOutputTex[1] != 0))
            {
                static GLuint dbgFB2 = 0;
                if (!dbgFB2) glGenFramebuffers(1, &dbgFB2);
                static std::vector<u8> frow;
                int out192[2] = { 0, 0 }, out224[2] = { 0, 0 }, outA[2] = { 0, 0 };
                GLint prevFB2 = 0;
                glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevFB2);
                for (int s = 0; s < 2; s++)
                {
                    glBindFramebuffer(GL_FRAMEBUFFER, dbgFB2);
                    glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, FPOutputTex[s], 0, 0);
                    frow.assign((size_t)ScreenW * 4, 0);
                    int gy = ScreenH - 1 - 96 * ScaleFactor;
                    if (gy < 0) gy = 0;
                    glReadPixels(0, gy, ScreenW, 1, GL_RGBA, GL_UNSIGNED_BYTE, frow.data());
                    auto at = [&](int c) { int px = (c * ScaleFactor) + (ScaleFactor / 2); if (px >= ScreenW) px = ScreenW - 1; return &frow[(size_t)px * 4]; };
                    const u8* p192 = at(192); const u8* p224 = at(224);
                    out192[s] = ((u32)p192[0] << 16) | ((u32)p192[1] << 8) | (u32)p192[2];
                    out224[s] = ((u32)p224[0] << 16) | ((u32)p224[1] << 8) | (u32)p224[2];
                    outA[s] = p224[3];
                }
                glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prevFB2);
                char b3[240];
                std::snprintf(b3, sizeof(b3),
                    "NDS3D 末级对比: 屏交换=%d 行96 OUT0[x192=%06X x224=%06X a=%d] OUT1[x192=%06X x224=%06X a=%d]",
                    GPU.ScreenSwap ? 1 : 0,
                    (unsigned)out192[0], (unsigned)out224[0], outA[0],
                    (unsigned)out192[1], (unsigned)out224[1], outA[1]);
                dp_stage_line(b3);
            }
        }
    }

    // 【0.1.187】原来只从 LastLine 补到 192：如果本帧中途有过分段重画，
    // 前面那些行就保留着上一帧（或黑的）内容。分段重画用的 glScissor 的 y 是从下往上数的，
    // 和扫描行方向相反，一旦这个游戏逐行改显示配置，就会画到镜像行上，留下上下相反的条带。
    // 这里改成整屏重画，等于把「分段重画漏掉/画错的行」一次性覆盖掉。
    RenderScreen(0, 192);

    if (GPU.CaptureEnable)
        DoCapture(LastCapLine, 192);

    LastLine = 0;
    LastCapLine = 0;
}

void GLRenderer::VBlankEnd()
{
    AuxUsageMask = 0;
}


void GLRenderer::DoCapture(int ystart, int yend)
{
    u32 dispcnt = DispCntA;
    u32 capcnt = CaptureCnt;
    u32 dispmode = (dispcnt >> 16) & 0x3;
    u32 srcA = (capcnt >> 24) & 0x1;
    u32 srcB = (capcnt >> 25) & 0x1;
    u32 srcBblock = (dispcnt >> 18) & 0x3;
    u32 srcBoffset = (dispmode == 2) ? 0 : ((capcnt >> 26) & 0x3);
    u32 dstblock = (capcnt >> 16) & 0x3;
    u32 dstoffset = (capcnt >> 18) & 0x3;
    u32 capsize = (capcnt >> 20) & 0x3;
    u32 dstmode = (capcnt >> 29) & 0x3;
    u32 eva = std::min(capcnt & 0x1F, 16u);
    u32 evb = std::min((capcnt >> 8) & 0x1F, 16u);

    // determine the region we're going to capture to

    int dstwidth, dstheight;

    if (capsize == 0)
    {
        dstwidth = 128;
        dstheight = 128;
    }
    else
    {
        dstwidth = 256;
        dstheight = 64 * capsize;
    }

    if (ystart >= dstheight)
        return;
    if (yend > dstheight)
        yend = dstheight;

    glUseProgram(CaptureShader);

    GLuint inputA;
    if (srcA)
        inputA = OutputTex3D;
    else
        inputA = OutputTex2D[0];

    bool useSrcB = (dstmode == 1) || (dstmode == 2 && evb > 0);

    GLuint inputB = AuxInputTex;
    u32 layerB = srcB;
    CaptureConfig.uSrcBColorFactor = 248.f;

    if (useSrcB && (Aux0VRAMCap != -1))
    {
        // hi-res VRAM
        if (dstblock == srcBblock)
        {
            // we are reading from the same block we are capturing to
            // on hardware, it would read the old VRAM contents, then write new stuff
            // but we can't do that with OpenGL
            // so we need to blit it to a temporary framebuffer

            int blitY0 = (srcBoffset * 64) + ystart;
            int blitY1 = (srcBoffset * 64) + yend;

            if (dstoffset != srcBoffset)
                Log(LogLevel::Error, "GPU_OpenGL: MISMATCHED VRAM OFFSETS ON SAME BANK!!! bank=%d src=%d dst=%d\n",
                       dstblock, srcBoffset, dstoffset);

            glBindFramebuffer(GL_READ_FRAMEBUFFER, CaptureOutput256FB[srcBblock]);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, CaptureVRAMFB);

            if (blitY1 > 256)
            {
                // wraparound
                glBlitFramebuffer(0, blitY0*ScaleFactor, 256*ScaleFactor, 256*ScaleFactor,
                                  0, blitY0*ScaleFactor, 256*ScaleFactor, 256*ScaleFactor,
                                  GL_COLOR_BUFFER_BIT, GL_NEAREST);
                glBlitFramebuffer(0, 0, 256*ScaleFactor, (blitY1-256)*ScaleFactor,
                                  0, 0, 256*ScaleFactor, (blitY1-256)*ScaleFactor,
                                  GL_COLOR_BUFFER_BIT, GL_NEAREST);
            }
            else
            {
                // straightforward
                glBlitFramebuffer(0, blitY0*ScaleFactor, 256*ScaleFactor, blitY1*ScaleFactor,
                                  0, blitY0*ScaleFactor, 256*ScaleFactor, blitY1*ScaleFactor,
                                  GL_COLOR_BUFFER_BIT, GL_NEAREST);
            }

            inputB = CaptureVRAMTex;
            layerB = 0;
        }
        else
        {
            // if it's a different bank, we can just use it as-is
            inputB = CaptureOutput256Tex;
            layerB = srcBblock;
        }

        CaptureConfig.uSrcBColorFactor = 255.f;
    }

    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    if (capsize == 0)
    {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, CaptureOutput128FB[(dstblock << 2) | dstoffset]);
        glViewport(0, 0, 128*ScaleFactor, 128*ScaleFactor);
    }
    else
    {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, CaptureOutput256FB[dstblock]);
        glViewport(0, 0, 256*ScaleFactor, 256*ScaleFactor);
    }

    CaptureConfig.uInvCaptureSize[0] = 1.f / (float)dstwidth;
    CaptureConfig.uInvCaptureSize[1] = 1.f / (float)dstheight;

    CaptureConfig.uSrcALayer = srcA;

    if (srcB == 0)
        CaptureConfig.uSrcBOffset = 64 * srcBoffset;
    else
        CaptureConfig.uSrcBOffset = 0;

    CaptureConfig.uSrcBLayer = layerB;

    CaptureConfig.uDstMode = dstmode;
    CaptureConfig.uBlendFactors[0] = eva;
    CaptureConfig.uBlendFactors[1] = evb;

    glBindBuffer(GL_UNIFORM_BUFFER, CaptureConfigUBO);
    glBufferSubData(GL_UNIFORM_BUFFER, 0, sizeof(CaptureConfig), &CaptureConfig);

    glColorMaski(0, GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, inputA);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_BORDER);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_BORDER);

    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D_ARRAY, inputB);

    u16 vtxbuf[12 * 4];
    u16* vptr = vtxbuf;
    int numvtx;

    // y0/y1 = coordinates in destination buffer
    // t0/t1 = coordinates in source buffers
    if (capsize == 0) dstoffset = 0;
    int y0 = (dstoffset * 64) + ystart;
    int y1 = (dstoffset * 64) + yend;
    int t0 = ystart;
    int t1 = yend;

    int bufferheight = (capsize == 0) ? 128 : 256;
    if (y1 > bufferheight)
    {
        // wraparound
        int y2 = bufferheight;
        int t2 = t0 + (y2 - y0);
        *vptr++ = 0;        *vptr++ = y2; *vptr++ = 0;         *vptr++ = t2;
        *vptr++ = dstwidth; *vptr++ = y0; *vptr++ = dstwidth;  *vptr++ = t0;
        *vptr++ = dstwidth; *vptr++ = y2; *vptr++ = dstwidth;  *vptr++ = t2;
        *vptr++ = 0;        *vptr++ = y2; *vptr++ = 0;         *vptr++ = t2;
        *vptr++ = 0;        *vptr++ = y0; *vptr++ = 0;         *vptr++ = t0;
        *vptr++ = dstwidth; *vptr++ = y0; *vptr++ = dstwidth;  *vptr++ = t0;

        y2 = y1 - bufferheight;
        *vptr++ = 0;        *vptr++ = y2; *vptr++ = 0;         *vptr++ = t1;
        *vptr++ = dstwidth; *vptr++ = 0;  *vptr++ = dstwidth;  *vptr++ = t2;
        *vptr++ = dstwidth; *vptr++ = y2; *vptr++ = dstwidth;  *vptr++ = t1;
        *vptr++ = 0;        *vptr++ = y2; *vptr++ = 0;         *vptr++ = t1;
        *vptr++ = 0;        *vptr++ = 0;  *vptr++ = 0;         *vptr++ = t2;
        *vptr++ = dstwidth; *vptr++ = 0;  *vptr++ = dstwidth;  *vptr++ = t2;

        numvtx = 12;
    }
    else
    {
        // straightforward
        *vptr++ = 0;        *vptr++ = y1; *vptr++ = 0;         *vptr++ = t1;
        *vptr++ = dstwidth; *vptr++ = y0; *vptr++ = dstwidth;  *vptr++ = t0;
        *vptr++ = dstwidth; *vptr++ = y1; *vptr++ = dstwidth;  *vptr++ = t1;
        *vptr++ = 0;        *vptr++ = y1; *vptr++ = 0;         *vptr++ = t1;
        *vptr++ = 0;        *vptr++ = y0; *vptr++ = 0;         *vptr++ = t0;
        *vptr++ = dstwidth; *vptr++ = y0; *vptr++ = dstwidth;  *vptr++ = t0;

        numvtx = 6;
    }

    glBindBuffer(GL_ARRAY_BUFFER, CaptureVtxBuffer);
    glBufferSubData(GL_ARRAY_BUFFER, 0, numvtx * 4 * sizeof(u16), vtxbuf);

    glBindVertexArray(CaptureVtxArray);
    glDrawArrays(GL_TRIANGLES, 0, numvtx);
}


void GLRenderer::AllocCapture(u32 bank, u32 start, u32 len)
{
    auto rend2D = dynamic_cast<GLRenderer2D*>(Rend2D_A.get());
    rend2D->LayerConfigDirty = true;
    rend2D->SpriteConfigDirty = true;
    rend2D = dynamic_cast<GLRenderer2D*>(Rend2D_B.get());
    rend2D->LayerConfigDirty = true;
    rend2D->SpriteConfigDirty = true;
}

void GLRenderer::DownscaleCapture(int width, int height, int layer)
{
    // downscale a hi-res capture buffer to 1x IR, and convert to RGBA5551
    // we need to do this with a shader so we can accurately downscale color components

    glUseProgram(CapDownShader);

    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, CaptureSyncFB);

    glViewport(0, 0, width, height);

    glActiveTexture(GL_TEXTURE0);
    if (width == 128)
        glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureOutput128Tex);
    else
        glBindTexture(GL_TEXTURE_2D_ARRAY, CaptureOutput256Tex);
    glUniform1i(CapDownInputLayerULoc, layer);

    glBindBuffer(GL_ARRAY_BUFFER, RectVtxBuffer);
    glBindVertexArray(RectVtxArray);
    glDrawArrays(GL_TRIANGLES, 0, 2*3);
}

void GLRenderer::SyncVRAMCapture(u32 bank, u32 start, u32 len, bool complete)
{
    if (!complete)
        Log(LogLevel::Error, "GPU_OpenGL: !!! READING VRAM AS IT IS BEING CAPTURED TO\n");

    u8* vram = GPU.VRAM[bank];

    glDisable(GL_DITHER);

    if (len == 0) // 128x128
    {
        DownscaleCapture(128, 128, (bank<<2) | start);

        glBindFramebuffer(GL_READ_FRAMEBUFFER, CaptureSyncFB);

        DP_READ1555(0, 0, 128, 128, &vram[start * 64 * 512]);

        for (u32 j = start * 64; j < (start+1) * 64; j++)
            GPU.VRAMDirty[bank][j] = true;
    }
    else
    {
        DownscaleCapture(256, 256, bank);

        glBindFramebuffer(GL_READ_FRAMEBUFFER, CaptureSyncFB);

        u32 pos = start;
        for (u32 i = 0; i < len;)
        {
            u32 end = pos + len;
            if (end > 4)
                end = 4;

            DP_READ1555(0, pos * 64, 256, (end - pos) * 64, &vram[pos * 64 * 512]);

            for (u32 j = pos * 64; j < end * 64; j++)
                GPU.VRAMDirty[bank][j] = true;

            i += (end - pos);
            pos += (end - pos);
            pos &= 3;
        }
    }
}


bool GLRenderer::GetFramebuffers(void** top, void** bottom)
{
    // since we use an array texture, we only need one of the pointer fields
    int frontbuf = BackBuffer ^ 1;
    *top = &FPOutputTex[frontbuf];
    *bottom = nullptr;
    return false;
}


bool GLRenderer::NeedsShaderCompile()
{
    return Rend3D->NeedsShaderCompile();
}

void GLRenderer::ShaderCompileStep(int& current, int& count)
{
    return Rend3D->ShaderCompileStep(current, count);
}

}
