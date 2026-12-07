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

in uvec4 vPosition;
in uvec4 vColor;
in ivec2 vTexcoord;
in ivec3 vPolygonAttr;

out vec4 fColor;
out vec2 fTexcoord;
flat out ivec3 fPolygonAttr;

out float fZ;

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

    fpos.w = float(vPosition.w) / 65536.0;
    fpos.xyz *= fpos.w;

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
