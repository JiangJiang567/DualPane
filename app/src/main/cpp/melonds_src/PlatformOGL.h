#ifndef PLATFORMOGL_H
#define PLATFORMOGL_H

// If you don't wanna use glad for your platform,
// define MELONDS_GL_HEADER to the path of some other header
// that pulls in the necessary OpenGL declarations.
// Make sure to include quotes or angle brackets as needed,
// and that all targets get the same MELONDS_GL_HEADER definition.

#ifndef MELONDS_GL_HEADER
#ifdef __ANDROID__
// 0.1.92：Android 侧直接用 NDK 的 GLES 3.2 头。glColorMaski / glFramebufferTexture
// 是 GLES 3.2 才进核心的接口，melonDS 的 GL 后端正好用到。
#define MELONDS_GL_HEADER <GLES3/gl32.h>
#else
#define MELONDS_GL_HEADER "\"frontend/glad/glad.h\""
#endif
#endif

#include MELONDS_GL_HEADER

#endif
