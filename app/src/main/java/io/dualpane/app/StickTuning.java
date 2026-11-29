package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 摇杆手感：死区 + 低通滤波。放在主机端而不是网页端，是为了让 MJPEG 与 WebRTC
 * 两条链路共用同一套手感，也让参数能存下来（一次调好，换副屏不用再调）。
 *
 * 网页只负责把摇杆归一化坐标发上来，这里决定「多小的位移算没动」和「抖动能滤多少」。
 */
public final class StickTuning {

    private static final String PREF = "dp_stick";
    private static final String KEY_DZ = "deadzone";
    private static final String KEY_SM = "smoothing";

    /** 死区半径，0..0.4：小于这个位移直接归零（手指微抖不会让角色乱走） */
    private static volatile float deadzone = 0.10f;
    /** 平滑程度，0..0.95：越大越顺、但越迟钝 */
    private static volatile float smoothing = 0.35f;

    private static float lastX = 0f;
    private static float lastY = 0f;

    private StickTuning() {
    }

    public static synchronized void load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        deadzone = sp.getFloat(KEY_DZ, deadzone);
        smoothing = sp.getFloat(KEY_SM, smoothing);
    }

    public static float deadzone() {
        return deadzone;
    }

    public static float smoothing() {
        return smoothing;
    }

    /** 面板改参数：越界直接夹住，不用报错，摇杆参数本来就是个手感旋钮 */
    public static synchronized void set(float dz, float sm) {
        deadzone = dz < 0f ? 0f : (dz > 0.4f ? 0.4f : dz);
        smoothing = sm < 0f ? 0f : (sm > 0.95f ? 0.95f : sm);
    }

    public static synchronized void save(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putFloat(KEY_DZ, deadzone)
                .putFloat(KEY_SM, smoothing)
                .apply();
    }

    /** 输入原始 -1..1，返回处理后的 -1..1。XY 一起算，避免斜向位移被单轴死区切歪。 */
    public static synchronized float[] apply(float x, float y) {
        float mag = (float) Math.hypot(x, y);
        if (mag > 1f) {
            x /= mag;
            y /= mag;
            mag = 1f;
        }
        if (mag < deadzone) {
            lastX = 0f;
            lastY = 0f;
            return new float[]{0f, 0f};
        }
        // 死区外重新归一到 0..1，不会一离开死区就跳到满偏
        float k = (mag - deadzone) / (1f - deadzone) / mag;
        float tx = x * k;
        float ty = y * k;
        float alpha = 1f - smoothing;
        lastX = lastX + (tx - lastX) * alpha;
        lastY = lastY + (ty - lastY) * alpha;
        if (Math.abs(lastX) < 0.001f) lastX = 0f;
        if (Math.abs(lastY) < 0.001f) lastY = 0f;
        return new float[]{lastX, lastY};
    }

    /** 摇杆复位（松手 / 换 ROM / 内核重启时清掉滤波残留） */
    public static synchronized void reset() {
        lastX = 0f;
        lastY = 0f;
    }
}
