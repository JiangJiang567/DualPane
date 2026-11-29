package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 副屏设备独立布局档案（0.1.73）。与主机 DisplayProfile 分开存、分开读，互不覆盖。
 *
 * 两条控制通路都写这同一份：
 *  1) 副屏本地：网页 POST /api/remote
 *  2) 主机远程：设置页改参数后直接写本对象
 * 冲突：rev + src，last-write-wins；同一 500ms 内主机优先。
 */
final class RemoteProfile {
    static final String SID_TOP = "top";
    static final String SID_BOTTOM = "bottom";
    static final String SID_BOTH = "both";

    private static final String PREF = "dp_remote_profile";
    private static final int FMT = 1;
    private static volatile RemoteProfile instance;

    String sid = SID_TOP;          // 拍板：默认投上屏
    int layout = DisplayProfile.MODE_A;
    boolean mainBottom = false;
    /** 掌机模式在副屏上显示哪块：false 下屏 / true 上屏 */
    boolean pocketTop = false;
    int scale = 100;               // 100 = 等比最大化；高级微调留小数档
    boolean mirror = false;
    boolean keysVisible = false;   // 副屏按键默认隐藏
    int devW = 1280, devH = 720;   // 副屏上报的实际可用尺寸
    long rev = 1;
    String src = "host";
    long lastHostMs = 0;
    boolean hostTook = false;

    static RemoteProfile get() {
        if (instance == null) {
            synchronized (RemoteProfile.class) {
                if (instance == null) {
                    Context c = DualPaneApp.context();
                    instance = c == null ? new RemoteProfile() : load(c);
                }
            }
        }
        return instance;
    }

    static RemoteProfile load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        RemoteProfile r = new RemoteProfile();
        if (p.getInt("v", 0) >= FMT) {
            r.sid = p.getString("sid", SID_TOP);
            r.layout = clamp(p.getInt("layout", DisplayProfile.MODE_A),
                    DisplayProfile.MODE_A, DisplayProfile.MODE_C_BOTTOM);
            r.mainBottom = p.getBoolean("main_bottom", false);
            r.scale = clamp(p.getInt("scale", 100), 50, 200);
            r.mirror = p.getBoolean("mirror", false);
            r.keysVisible = p.getBoolean("keys", false);
            r.devW = clamp(p.getInt("dev_w", 1280), 320, 7680);
            r.devH = clamp(p.getInt("dev_h", 720), 240, 4320);
            r.rev = Math.max(1, p.getLong("rev", 1));
            r.src = p.getString("src", "host");
        }
        instance = r;
        return r;
    }

    void save() {
        Context ctx = DualPaneApp.context();
        if (ctx == null) return;
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt("v", FMT)
                .putString("sid", sid)
                .putInt("layout", layout)
                .putBoolean("main_bottom", mainBottom)
                .putInt("scale", scale)
                .putBoolean("mirror", mirror)
                .putBoolean("keys", keysVisible)
                .putInt("dev_w", devW)
                .putInt("dev_h", devH)
                .putLong("rev", rev)
                .putString("src", src)
                .apply();
    }

    /** 主机端修改入口：主机在 500ms 冲突窗内永远优先。 */
    synchronized void setFromHost(Runnable mutator) {
        mutator.run();
        src = "host";
        lastHostMs = System.currentTimeMillis();
        rev++;
        hostTook = false;
        save();
    }

    /**
     * 网页/副屏 POST 写入。report=1 时只更新硬件尺寸，不动布局参数。
     * @return true 表示本次被主机接管（调用方应提示副屏）
     */
    synchronized boolean applyRemote(String sid, Integer layout, Boolean mainBottom,
                                     Integer scale, Boolean mirror, Boolean keys,
                                     Integer devW, Integer devH, boolean reportOnly,
                                     boolean hostPriority) {
        if (reportOnly) {
            if (devW != null) this.devW = clamp(devW, 320, 7680);
            if (devH != null) this.devH = clamp(devH, 240, 4320);
            save();
            return false;
        }
        if (hostPriority) {
            hostTook = true;
            save();
            return true;
        }
        if (sid != null) this.sid = sid;
        if (layout != null) this.layout = clamp(layout, DisplayProfile.MODE_A, DisplayProfile.MODE_C_BOTTOM);
        if (mainBottom != null) this.mainBottom = mainBottom;
        if (scale != null) this.scale = clamp(scale, 50, 200);
        if (mirror != null) this.mirror = mirror;
        if (keys != null) this.keysVisible = keys;
        if (devW != null) this.devW = clamp(devW, 320, 7680);
        if (devH != null) this.devH = clamp(devH, 240, 4320);
        src = "remote";
        rev++;
        hostTook = false;
        save();
        return false;
    }

    synchronized void noteHostWrite() {
        lastHostMs = System.currentTimeMillis();
    }

    /** 副屏 GET 应答：cw/ch 就是探测到的硬件可用尺寸，top/bot 是算好的像素矩形。 */
    synchronized String toJson() {
        Rect top = boxFor(DisplayProfile.TOP);
        Rect bot = boxFor(DisplayProfile.BOTTOM);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"sid\":\"").append(sid).append('"')
                .append(",\"layout\":").append(layout)
                .append(",\"main_bottom\":").append(mainBottom)
                .append(",\"scale\":").append(scale)
                .append(",\"mirror\":").append(mirror ? 1 : 0)
                .append(",\"keys\":").append(keysVisible ? 1 : 0)
                .append(",\"dev_w\":").append(devW)
                .append(",\"dev_h\":").append(devH)
                .append(",\"cw\":").append(devW)
                .append(",\"ch\":").append(devH)
                .append(",\"rev\":").append(rev)
                .append(",\"src\":\"").append(src).append('"')
                .append(",\"host_took\":").append(hostTook ? 1 : 0)
                .append(",\"top\":").append(top.json())
                .append(",\"bot\":").append(bot.json())
                .append(",\"aspectName\":\"DisplayProfile\"")
                .append(",\"gap\":0,\"aspect\":0,\"upright\":0}");
        hostTook = false; // 提示只消费一次
        return sb.toString();
    }

    /** 给主机缩略预览读同一份几何，避免再算一遍。 */
    synchronized Rect boxForView(int which) { return boxFor(which); }

    private Rect boxFor(int which) {
        if (SID_TOP.equals(sid) && which == DisplayProfile.BOTTOM) return Rect.hidden();
        if (SID_BOTTOM.equals(sid) && which == DisplayProfile.TOP) return Rect.hidden();

        int w = devW, h = devH;
        if (scale != 100) {
            w = Math.max(240, w * scale / 100);
            h = Math.max(160, h * scale / 100);
        }
        float arT = 400f / 240f, arB = 320f / 240f;

        if (!SID_BOTH.equals(sid)) {
            float ar = which == DisplayProfile.TOP ? arT : arB;
            int bh = h;
            int bw = Math.min(w, Math.round(bh * ar));
            return new Rect((w - bw) / 2, 0, bw, bh, 0, mirror, true);
        }

        DisplayProfile.Box b = DisplayProfile.rect(which, w, h, arT, arB, layout, mainBottom, pocketTop);
        return new Rect(b.x, b.y, b.w, b.h, 0, mirror, true);
    }

    static final class Rect {
        final int x, y, w, h, rot;
        final boolean flip, show;
        Rect(int x, int y, int w, int h, int rot, boolean flip, boolean show) {
            this.x = x; this.y = y; this.w = w; this.h = h;
            this.rot = rot; this.flip = flip; this.show = show;
        }
        static Rect hidden() { return new Rect(0, 0, 1, 1, 0, false, false); }
        boolean show() { return show; }
        String json() {
            return "{\"x\":" + x + ",\"y\":" + y + ",\"w\":" + w + ",\"h\":" + h
                    + ",\"rot\":" + rot + ",\"flip\":" + (flip ? 1 : 0)
                    + ",\"show\":" + (show ? 1 : 0) + "}";
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
