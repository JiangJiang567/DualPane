#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp sampler2DArray;
precision highp usampler2DArray;


uniform usampler2DArray CurTexture;
uniform sampler2DArray Capture128Texture;
uniform sampler2DArray Capture256Texture;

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

uniform int uRenderMode; // 0=opaque 1=translucent 2=shadowmask
uniform int uDualDbg;    // 【DualPane 0.1.246 诊断】非 0 时把「归一化 UV 的小数部分」当颜色输出

in vec4 fColor;
in vec2 fTexcoord;
flat in ivec3 fPolygonAttr;

in float fZ;
in float fFogZ;

layout(location = 0) out vec4 oColor;
layout(location = 1) out vec4 oAttr;

// 【DP-A】雾密度：与 3DFinalPassFogFS 的 CalculateFog 同一套表算法，只是输入改成
// 每条多边形自带的 Z 模式深度（fFogZ），而不是深度缓冲里的值（W 缓冲下那是 W）。
// 结果写进 oAttr.a：a = 1 - 密度，1 表示无雾、0 表示满档。
float FogDensityFromZ(float depth)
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

    return mix(uFogDensity[densityid], uFogDensity[densityid+1], float(densityfrac)/131072.0);
}

vec4 FinalColor()
{
    vec4 col;
    vec4 vcol = fColor;
    int blendmode = (fPolygonAttr.x >> 4) & 0x3;

    if (blendmode == 2)
    {
        if ((uDispCnt & (1<<1)) == 0)
        {
            // toon
            vec3 tooncolor = uToonColors[int(vcol.r * 31.0)].rgb;
            vcol.rgb = tooncolor;
        }
        else
        {
            // highlight
            vcol.rgb = vcol.rrr;
        }
    }

    if (fPolygonAttr.y == 0xFFFF)
    {
        // no texture
        col = vcol;
    }
    else
    {
        vec3 texcoord = vec3(fTexcoord, fPolygonAttr.y);
        vec4 tcol;
        if (fPolygonAttr.z == 0)
            tcol = vec4(texture(CurTexture, texcoord)) / vec4(63,63,63,31);
        else if (fPolygonAttr.z == 1)
            tcol = texture(Capture128Texture, texcoord);
        else
            tcol = texture(Capture256Texture, texcoord);

        if ((blendmode & 1) != 0)
        {
            // decal
            col.rgb = (tcol.rgb * tcol.a) + (vcol.rgb * (1.0-tcol.a));
            col.a = vcol.a;
        }
        else
        {
            // modulate
            col = vcol * tcol;
        }
    }

    if (blendmode == 2)
    {
        if ((uDispCnt & (1<<1)) != 0)
        {
            vec3 tooncolor = uToonColors[int(vcol.r * 31.0)].rgb;
            col.rgb = min(col.rgb + tooncolor, 1.0);
        }
    }

    return col.rgba;
}

void main()
{
    if (uDualDbg == 3)
    {
        // 【0.1.274-D】按多边形属性哈希上色：不吃贴图也不吃顶点色，
        // 用来直接看出「那片拉丝是一整块大面片，还是一堆小面片拼的」
        uint h = uint(fPolygonAttr.x) * 2654435761u;
        h ^= h >> 13;
        oColor = vec4(float(h & 0x3Fu) / 63.0, float((h >> 6) & 0x3Fu) / 63.0, float((h >> 12) & 0x3Fu) / 63.0, 1.0);
        oAttr = vec4(1.0);
        return;
    }
    if (uDualDbg == 4)
    {
        // 【0.1.274-D】贴图放大倍数热力图：R=每像素横跨多少 texel 的 x 分量，
        // G=y 分量，B=0。正常 1:1 采样约 0.03；越大越像「被拉伸/夹死」。
        vec2 g = vec2(length(dFdx(fTexcoord)), length(dFdy(fTexcoord)));
        oColor = vec4(clamp(g.x * 2.0, 0.0, 1.0), clamp(g.y * 2.0, 0.0, 1.0), 0.0, 1.0);
        oAttr = vec4(1.0);
        return;
    }
    if (uDualDbg == 5)
    {
        // 【0.1.274-D】只吃顶点色（含 alpha），用来判断「是不是顶点色把云压成淡色块」
        oColor = vec4(fColor.rgb, clamp(fColor.a, 0.0, 1.0));
        oAttr = vec4(1.0);
        return;
    }
    if (uDualDbg == 6)
    {
        // 【0.1.274-E】按屏幕坐标直接平铺贴图本体：看清「GPU 实际采到的是哪张图」
        if (fPolygonAttr.y == 0xFFFF)
        {
            oColor = vec4(0.2, 0.2, 0.2, 1.0);
            oAttr = vec4(1.0);
            return;
        }
        vec2 st = gl_FragCoord.xy / uScreenSize.xy;
        vec4 t = vec4(texture(CurTexture, vec3(st.x, 1.0 - st.y, fPolygonAttr.y))) / vec4(63.0, 63.0, 63.0, 31.0);
        oColor = vec4(t.rgb, 1.0);
        oAttr = vec4(1.0);
        return;
    }
    if (uDualDbg == 7)
    {
        // 【0.1.274-E】每像素跨几个 texel（R=横向 G=纵向，1.0 表示 1:1）
        vec2 ux = abs(dFdx(fTexcoord)) * vec2(512.0, 256.0);
        vec2 uy = abs(dFdy(fTexcoord)) * vec2(512.0, 256.0);
        oColor = vec4(clamp(ux.x, 0.0, 1.0), clamp(uy.y, 0.0, 1.0), clamp(ux.y + uy.x, 0.0, 1.0) * 0.5, 1.0);
        oAttr = vec4(1.0);
        return;
    }    if (uDualDbg == 2)
    {
        // 【0.1.248】只显示贴图采样色：不吃顶点色、不做 alpha 剔除，
        // 用来分辨「右侧那片是采不到贴图（黑）」还是「顶点色/调制把它压黑了」
        vec4 t = vec4(texture(CurTexture, vec3(fTexcoord, fPolygonAttr.y))) / vec4(63,63,63,31);
        oColor = vec4(t.rgb, 1.0);
        oAttr = vec4(1.0);
        return;
    }
    if (uDualDbg == 1)
    {
        // R=fract(u) G=fract(v)：屏幕上的条纹间距 = 贴图放大倍数，用于判定 UV 是否被拉伸/夹死
        oColor = vec4(fract(fTexcoord.x), fract(fTexcoord.y), 0.0, 1.0);
        oAttr = vec4(1.0);
        return;
    }
    if (uRenderMode == 2)
    {
        oColor = vec4(0,0,0,1);
    }
    else
    {
        vec4 col = FinalColor();
        if (uRenderMode == 0)
        {
            // opaque pixels
            if (col.a < 30.5/31.0) discard;

            oAttr.r = float((fPolygonAttr.x >> 24) & 0x3F) / 63.0;
            oAttr.g = 0.0;
            oAttr.b = float((fPolygonAttr.x >> 15) & 0x1);
            // 【DP-A】雾密度存在 alpha 里（1 - 密度）；alpha 混合是 GL_MAX，
            // 半透明多边形写 1.0 进门能保留底下不透明多边形的密度，近者胜。
            oAttr.a = 1.0 - clamp(FogDensityFromZ(fFogZ), 0.0, 1.0);
        }
        else
        {
            // translucent pixels
            if (col.a < 0.5/31.0) discard;
            if (col.a >= 30.5/31.0) discard;

            oAttr.b = 0.0;
            oAttr.a = 1.0;
        }

        oColor = col;
    }
    // 【DualPane】不再在这里写 gl_FragDepth：深度编码已经在 VS 里按每条多边形自己的
    // W/Z 标志选好了（fpos.z），这样同一批 draw 里混着 W 缓冲和 Z 缓冲多边形也不会错，
    // 而且能保住 early-Z。fZ 仍然由 VS 输出，留着方便以后需要精确 W 深度时再用。
}
