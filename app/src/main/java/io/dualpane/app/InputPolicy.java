package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 输入分工与冲突策略（0.1.74）。
 * 控件和副机是否同时能碰下屏、双端重复事件怎么去重，都从这里读。
 */
final class InputPolicy {
    private static final String PREF = "dp_input_policy";
    private static final int FMT = 1;
    private static volatile InputPolicy instance;

    boolean localTouch = true;
    boolean remoteTouch = false;   // 默认关闭；设置里开"副机接管下屏触控"才生效
    int dedupeMs = 60;
    /** P5 预留：只存值，行为留空 */
    boolean portraitSlotReserved = false;

    private volatile long lastLocalTouchMs = 0;
    private volatile long lastRemoteTouchMs = 0;

    static InputPolicy get() {
        if (instance == null) {
            synchronized (InputPolicy.class) {
                if (instance == null) {
                    Context c = DualPaneApp.context();
                    instance = c == null ? new InputPolicy() : load(c);
                }
            }
        }
        return instance;
    }

    static InputPolicy load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        InputPolicy i = new InputPolicy();
        if (p.getInt("v", 0) >= FMT) {
            i.localTouch = p.getBoolean("local_touch", true);
            i.remoteTouch = p.getBoolean("remote_touch", false);
            i.dedupeMs = Math.max(0, Math.min(500, p.getInt("dedupe_ms", 60)));
            i.portraitSlotReserved = p.getBoolean("portrait_slot_reserved", false);
        }
        instance = i;
        return i;
    }

    void save() {
        Context ctx = DualPaneApp.context();
        if (ctx == null) return;
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt("v", FMT)
                .putBoolean("local_touch", localTouch)
                .putBoolean("remote_touch", remoteTouch)
                .putInt("dedupe_ms", dedupeMs)
                .putBoolean("portrait_slot_reserved", portraitSlotReserved)
                .apply();
    }

    void noteLocalTouch() { lastLocalTouchMs = System.currentTimeMillis(); }
    void noteRemoteTouch() { lastRemoteTouchMs = System.currentTimeMillis(); }

    /** 远端触摸是否应被去重窗口挡掉：最近本机刚碰过就先让本机。 */
    boolean remoteShouldDrop() {
        if (dedupeMs <= 0) return false;
        long now = System.currentTimeMillis();
        return (now - lastLocalTouchMs) < dedupeMs && lastLocalTouchMs > lastRemoteTouchMs;
    }

    void noteLocalKey() { /* 按键走并集，不参与去重，保留入口便于 P4 后续扩展 */ }
}
