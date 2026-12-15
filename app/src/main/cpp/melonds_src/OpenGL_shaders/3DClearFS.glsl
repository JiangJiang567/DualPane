#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp sampler2DArray;
precision highp usampler2DArray;


uniform uvec4 uColor;
uniform uint uDepth;
uniform uint uOpaquePolyID;
uniform uint uFogFlag;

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
layout(location = 1) out vec4 oAttr;

// 【DP-A】清屏平面的雾密度：uDepth 本来就是 Z 模式深度（(0..0x7FFF)*0x200+0x1FF），
// 和雾密度表的口径一致，直接查表。结果写进 oAttr.a（1 = 无雾）。
float FogDensityFromZ(uint z)
{
    int idepth = int(z);
    int densityid, densityfrac;

    if (idepth < uFogOffset)
    {
        densityid = 0;
        densityfrac = 0;
    }
    else
    {
        uint udepth = z;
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

    return mix(uFogDensity[densityid], uFogDensity[densityid+1], float(densityfrac)/131072.0);
}

void main()
{
    oColor = vec4(uColor).rgba / 31.0;
    oAttr.r = float(uOpaquePolyID) / 63.0;
    oAttr.g = 0.0;
    oAttr.b = float(uFogFlag);
    oAttr.a = 1.0 - clamp(FogDensityFromZ(uDepth), 0.0, 1.0);
}
