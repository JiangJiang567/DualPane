// DualPane: NDS 侧的 EGL 离屏上下文
//
// melonDS 的 GL 渲染器（GPU_OpenGL）直接往 FBO/纹理里画，不产生 RAM 帧缓冲，
// 所以必须有一个 current 的 GL 上下文才能 Init 和每帧渲染。
// Android 前端没有 GLSurfaceView，这里用 EGL pbuffer 自建一个离屏表面。
//
// 注意：melonDS 的 GL 渲染器用到 TEXTURE_2D_ARRAY / glTexImage3D / glFramebufferTextureLayer，
// 这些是 ES3 才有的；拿不到 ES3 就不该走 GL 路径（上层会退回软渲染）。

#ifndef DUAlPANE_GL_CONTEXT_NDS_H
#define DUAlPANE_GL_CONTEXT_NDS_H

namespace dualpane_nds
{

/// 建 EGL pbuffer + ES3 上下文并 MakeCurrent。成功返回 true。
bool InitGL();

/// 释放上下文（内核析构前调用）。
void ReleaseGL();

/// 当前是否已有可用上下文。
bool HasGL();

/// 重新 MakeCurrent：melonDS 若在别的线程里用过 GL，绑回主线程。
bool MakeCurrent();

/// 主上下文初始化完后解绑，让它能在别的线程（emu-clock）绑定。
void UnbindCurrent();

} // namespace dualpane_nds

#endif
