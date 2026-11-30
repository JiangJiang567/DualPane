package io.dualpane.app;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 虚拟按键的布局层（0.1.101）。
 *
 * 负责四件事，模拟器与小游戏共用：
 *  1. 登记按键（名字 → 视图 + 基础旋转）
 *  2. 布局模式下的「长按后拖动」
 *  3. 全体旋转 / 位置复位
 *  4. 把 AdjustBus 里的偏移应用到视图
 *
 * 位置数据只有一份（AdjustBus 的 dp_adjust），且按键名两边一致
 * （方向 dpadP.up/down/left/right、Start startP），所以任一边调完，
 * 另一边进来读同一份数据就是同步的。
 */
final class KeyPadLayout {

    /** 宿主提供的反馈通道（Toast 需要 Activity 上下文语义，交给调用方） */
    interface Feedback {
        void toast(String msg);
    }

    private static final long LONG_PRESS_MS = 420;

    private final Context ctx;
    private final Feedback fb;
    private final List<Object[]> keys = new ArrayList<>();

    private boolean mode;
    private View dragKey;
    private long downAt;
    private float lastX, lastY;
    private String selected;

    KeyPadLayout(Context ctx, Feedback fb) {
        this.ctx = ctx;
        this.fb = fb;
    }

    /** 登记一个可编辑按键单元：名字、视图、基础旋转（0.1.72 起全部正立，baseRot=0） */
    View reg(String name, View v, float baseRot) {
        v.setTag(name);
        keys.add(new Object[]{name, v, baseRot});
        return v;
    }

    Object[] find(String name) {
        for (Object[] e : keys) {
            if (name.equals(e[0])) return e;
        }
        return null;
    }

    List<Object[]> keys() {
        return keys;
    }

    /** 把 AdjustBus 里的 dx/dy/rot 应用到所有按键（拖动时逐帧调用） */
    void apply() {
        for (Object[] e : keys) {
            String name = (String) e[0];
            View v = (View) e[1];
            float base = (Float) e[2];
            float[] k = AdjustBus.key(name);
            v.setRotation(base + k[2]);
            v.setTranslationX(KeyPadSkin.dp(ctx, Math.round(k[0])));
            v.setTranslationY(KeyPadSkin.dp(ctx, Math.round(k[1])));
        }
    }

    /** 全体按键一起转（用户口径：单键只调位置，方向整体转） */
    void rotateAll(int deg) {
        for (Object[] e : keys) {
            String name = (String) e[0];
            float[] k = AdjustBus.key(name);
            int next = (((int) k[2] + deg) % 360 + 360) % 360;
            AdjustBus.setKeyRot(name, next);
        }
        apply();
    }

    /** 当前整体旋转角（取第一个已登记按键的值，没登记则为 0） */
    int currentRot() {
        if (keys.isEmpty()) return 0;
        return (int) AdjustBus.key((String) keys.get(0)[0])[2];
    }

    /** 位置全部归零（不动旋转） */
    void resetPositions() {
        AdjustBus.resetKeys();
        apply();
    }

    boolean isMode() {
        return mode;
    }

    void setMode(boolean on) {
        mode = on;
        if (!on) {
            dragKey = null;
            selected = null;
        }
    }

    String selectedKey() {
        return selected;
    }

    /**
     * 布局模式下按键的触摸处理。
     *
     * 必须「按住超过 LONG_PRESS_MS」才开始拖，避免误拖；
     * 松手时若没拖成，只是一下轻点 → 选中这个键（便于接着整体转方向）。
     *
     * @return true 表示已消费（调用方不要再往游戏传键值）
     */
    boolean onTouch(View v, String name, MotionEvent ev) {
        if (!mode) return false;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downAt = System.currentTimeMillis();
                lastX = ev.getRawX();
                lastY = ev.getRawY();
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (dragKey != v) {
                    if (System.currentTimeMillis() - downAt < LONG_PRESS_MS) return true;
                    dragKey = v;
                    lastX = ev.getRawX();
                    lastY = ev.getRawY();
                }
                float f = Math.max(0.05f, ctx.getResources().getDisplayMetrics().density);
                float fx = (ev.getRawX() - lastX) / f;
                float fy = (ev.getRawY() - lastY) / f;
                lastX = ev.getRawX();
                lastY = ev.getRawY();
                float[] k = AdjustBus.key(name);
                AdjustBus.setKeyOffset(name, k[0] + fx, k[1] + fy);
                apply();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragKey == v) {
                    dragKey = null;
                    AdjustBus.save(ctx);
                } else {
                    selected = name;
                    if (fb != null) fb.toast("已选中 " + name + "（可返回面板整体转方向）");
                }
                return true;
            default:
                return true;
        }
    }

    /** 拖动结束时落盘（屏幕拖动等场景由调用方触发） */
    void persist() {
        AdjustBus.save(ctx);
    }

    static void shortToast(Context c, String msg) {
        try {
            Toast.makeText(c, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
