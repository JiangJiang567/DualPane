#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp sampler2DArray;
precision highp usampler2DArray;


uniform sampler2D DepthBuffer;
uniform sampler2D AttrBuffer;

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

layout(location = 0) out vec4 oColor;

// 【0.1.185】1 = 诊断：把算出来的雾密度当灰度铺满屏（配合 C++ 侧的替换混合）
uniform int uFogDebug;

vec4 CalculateFog(float depth)
{
    int idepth = int(depth * 16777216.0);
    int densityid, densityfrac;

    if (idepth < uFogOffset)
    {
        densityid = 0;
        densityfrac = 0;
    }
    else
    {
        uint udepth = uint(idepth);
        udepth -= uint(uFogOffset);
        udepth = (udepth >> 2) << uint(uFogShift);

        densityid = int(udepth >> 17);
        if (densityid >= 32)
        {
            densityid = 32;
            densityfrac = 0;
        }
        else
        densityfrac = int(udepth & uint(0x1FFFF));
    }

    float density = mix(uFogDensity[densityid], uFogDensity[densityid+1], float(densityfrac)/131072.0);

    return vec4(density, density, density, density);
}

void main()
{
    ivec2 coord = ivec2(gl_FragCoord.xy);

    vec4 ret = vec4(0,0,0,0);
    vec4 attr = texelFetch(AttrBuffer, coord, 0);

    // 【DP-A】雾密度不再现算：几何段已经按每条多边形自己的 Z 模式深度算好，
    // 存在 AttrBuffer.a（= 1 - 密度）。深度缓冲在 W 缓冲模式下装的是 W，
    // 拿它查表会把整片天空打成满档雾（灵魂轨迹 CG 的浅蓝硬边）。
    float density = clamp(1.0 - attr.a, 0.0, 1.0);

    if (uFogDebug != 0)
    {
        // 诊断：忽略雾标志，把这块像素的雾密度直接画成灰度
        oColor = vec4(density, density, density, 1.0);
        return;
    }

    if (attr.b != 0.0) ret = vec4(density, density, density, density);

    oColor = ret;
}
