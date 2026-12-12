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

layout(location = 0) out vec4 oColor;
layout(location = 1) out vec4 oAttr;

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
    if (uDualDbg == 2)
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
            oAttr.a = 1.0;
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
