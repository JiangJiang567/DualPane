#version 300 es


layout(std140) uniform uConfig
{
    vec2 uScreenSize;
    int uDispCnt;
    vec4 uToonColors[32];
    vec4 uEdgeColors[8];
    vec4 uFogColor;
    float uFogDensity[34];
    int uFogOffset;
    int uFogShift;
};

layout(location = 0) in uvec4 vPosition;
layout(location = 1) in uvec4 vColor;
layout(location = 2) in ivec2 vTexcoord;
layout(location = 3) in ivec3 vPolygonAttr;
// 【DP-A】Z 模式深度（24 位，来自 Polygon::FinalFogZ）。W 缓冲多边形里 vPosition.z 装的是
// 归一化 W，拿它查雾密度表必然饱和 —— 所以单开一条顶点通道把真 Z 深度带进来。
// 位置必须显式写死：不写 layout 时连接器可任意分配，会和 C++ 侧的第 4 号属性错位。
layout(location = 4) in uint vFogZ;

// 【0.1.274-C】#163 属性插值口径：1=仿射（NDS 硬件/软渲染语义） 0=上游透视校正
uniform int uAffine;

out vec4 fColor;
out vec2 fTexcoord;
flat out ivec3 fPolygonAttr;

out float fZ;
// 【DP-A】雾专用的「Z 模式深度」（0..1）。W 缓冲多边形里 DepthBuffer 装的是归一化 W，
// 拿它查雾密度表会把整片天空打成满档雾（灵魂轨迹 CG 的浅蓝硬边框）。这里无论 W/Z 缓冲
// 都额外交一份 Z 模式深度给 FS，让雾只吃 Z。
out float fFogZ;

void main()
{
    int attr = vPolygonAttr.x;
    int zshift = (attr >> 16) & 0x1F;

    vec4 fpos;
    fpos.xy = (((vec2(vPosition.xy) ) * 2.0) / uScreenSize) - 1.0;

    // 【DualPane】深度编码按「这一条多边形自己」的 W/Z 缓冲标志选，
    // 而不是按整块场景第一条多边形选（上游是后者，混用两种缓冲的场景会算错）。
    // bit9 = WBuffer（GPU3D_OpenGL.cpp 里 vtxattr |= (1<<9)）。
    // 上游原来靠两份着色器变体（#ifdef WBuffer）来切，但一块场景里可能同时有
    // W 缓冲的天空和 Z 缓冲的地面，选错的那种多边形深度会被顶到最远，
    // 表现就是「雾按最远距离铺满那片多边形」——塞尔达两作上屏的浅蓝色块。
    float fzw = float(vPosition.z << zshift) / 16777216.0;   // W 缓冲：0..1 直接当深度
    float fzz = (float(vPosition.z << zshift) / 8388608.0) - 1.0;
    bool isW = (attr & (1<<9)) != 0;
    fZ = fzw;
    fpos.z = isW ? (fzw * 2.0 - 1.0) : fzz;

    // 【0.1.274-C】#163 属性插值口径。
    // 上游那句 `fpos.xyz *= fpos.w` 只是把裁剪坐标乘上 w、再让光栅器除回去 —— 投影位置一字不变，
    // 属性的插值权重依旧是「透视校正」；而 NDS 硬件（以及软渲染）是屏幕线性 = 仿射插值。
    // W 缓冲下同一片天空的 W 能差 30 倍（实测 2012..61400），铺满屏的大四边形（片头云墙）
    // 两种插值差得极远，表现就是云被拉成长的直边色块、拉丝。
    // 做法：位置已经是最终屏幕坐标、z 已经是 -1..1，直接把 w 归一成 1 —— 透视校正被关掉，
    // 属性插值退化为屏幕线性；深度还是那个 ndc.z，所以几何、深度判定、裁剪全都不动。
    if (uAffine != 0)
        fpos.w = 1.0;
    else
    {
        fpos.w = float(vPosition.w) / 65536.0;
        fpos.xyz *= fpos.w;
    }

    // 【DP-A】雾用的 Z 模式深度：直接来自顶点通道，与软渲染 FinalFogZ 同一套编码，
    // 归一化后正是雾密度表期待的 0..1 深度。
    fFogZ = clamp(float(vFogZ) / 16777216.0, 0.0, 1.0);

    int texwidth = vPolygonAttr.z & 0xFFFF;
    int texheight = (vPolygonAttr.z >> 16) & 0xFFFF;
    vec2 texfactor = 1.0 / (16.0 * vec2(texwidth, texheight));

    vec2 texcoord = vec2(vTexcoord);
    int capyoffset = vPolygonAttr.y >> 16;
    int attrz = 0;
    if (capyoffset != -1)
    {
        texcoord.y += float(capyoffset);
        if (texwidth == 128)
            attrz = 1;
        else
            attrz = 2;
    }

    fColor = vec4(vColor) / vec4(255.0,255.0,255.0,31.0);
    fTexcoord = texcoord * texfactor;
    fPolygonAttr = ivec3(vPolygonAttr.x, vPolygonAttr.y & 0xFFFF, attrz);

    gl_Position = fpos;
}
