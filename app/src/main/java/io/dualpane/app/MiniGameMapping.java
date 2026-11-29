package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.SparseIntArray;
import android.view.InputDevice;
import android.view.KeyEvent;

import java.util.Map;

/**
 * 彩蛋小游戏：物理键盘 / 手柄 → 游戏动作的映射表（0.1.75 新增）。
 *
 * 与 3DS 的 {@link InputMapping} 完全独立（动作语义不同：呼吸/爆气/疾行/暂停）。
 * 默认：十字键+WASD=方向，A/Space=呼吸，B/X=爆气，Shift=疾行，Start/Esc=暂停。
 * 用户可在游戏说明页「按键设置」里录制覆盖，落盘后重进生效。
 */
final class MiniGameMapping {
    static final int UP = 1, DOWN = 2, LEFT = 3, RIGHT = 4;
    static final int BREATH = 5, BURST = 6, BOOST = 7, PAUSE = 8;

    static final String[] NAMES = {
            "方向·上", "方向·下", "方向·左", "方向·右",
            "呼吸", "爆气", "疾行", "暂停"
    };
    static final int[] ACTIONS = {UP, DOWN, LEFT, RIGHT, BREATH, BURST, BOOST, PAUSE};

    private static final String PREF = "dp_minigame_mapping";
    private static final int FMT = 1;

    private final SparseIntArray keyToAction = new SparseIntArray();

    static MiniGameMapping load(Context ctx) {
        MiniGameMapping m = new MiniGameMapping();
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (p.getInt("v", 0) < FMT) {
            m.setDefaults();
            m.save(ctx);
            return m;
        }
        for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
            if (!e.getKey().startsWith("k") || !(e.getValue() instanceof Integer)) continue;
            try {
                int code = Integer.parseInt(e.getKey().substring(1));
                m.keyToAction.put(code, (Integer) e.getValue());
            } catch (Throwable ignored) {
            }
        }
        return m;
    }

    private void setDefaults() {
        keyToAction.clear();
        keyToAction.put(KeyEvent.KEYCODE_DPAD_UP, UP);
        keyToAction.put(KeyEvent.KEYCODE_W, UP);
        keyToAction.put(KeyEvent.KEYCODE_DPAD_DOWN, DOWN);
        keyToAction.put(KeyEvent.KEYCODE_S, DOWN);
        keyToAction.put(KeyEvent.KEYCODE_DPAD_LEFT, LEFT);
        keyToAction.put(KeyEvent.KEYCODE_A, LEFT);
        keyToAction.put(KeyEvent.KEYCODE_DPAD_RIGHT, RIGHT);
        keyToAction.put(KeyEvent.KEYCODE_D, RIGHT);
        keyToAction.put(KeyEvent.KEYCODE_BUTTON_A, BREATH);   // 手柄 A = 呼吸（用户定稿）
        keyToAction.put(KeyEvent.KEYCODE_SPACE, BREATH);
        keyToAction.put(KeyEvent.KEYCODE_BUTTON_B, BURST);    // 手柄 B = 爆气（用户定稿）
        keyToAction.put(KeyEvent.KEYCODE_X, BURST);
        keyToAction.put(KeyEvent.KEYCODE_BUTTON_R1, BOOST);
        keyToAction.put(KeyEvent.KEYCODE_SHIFT_LEFT, BOOST);
        keyToAction.put(KeyEvent.KEYCODE_SHIFT_RIGHT, BOOST);
        keyToAction.put(KeyEvent.KEYCODE_BUTTON_START, PAUSE);
        keyToAction.put(KeyEvent.KEYCODE_ESCAPE, PAUSE);
    }

    void save(Context ctx) {
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit();
        ed.clear().putInt("v", FMT);
        for (int i = 0; i < keyToAction.size(); i++) {
            ed.putInt("k" + keyToAction.keyAt(i), keyToAction.valueAt(i));
        }
        ed.apply();
    }

    /** 物理键 → 动作常量；未绑定返回 0 */
    int actionFor(int keyCode) {
        return keyToAction.get(keyCode, 0);
    }

    void reset(Context ctx) {
        setDefaults();
        save(ctx);
    }

    /** 录制绑定：同一动作改绑新键，原键让位，避免一键双触发。 */
    void bind(String name, int keyCode) {
        int act = actionByName(name);
        if (act == 0) return;
        for (int i = keyToAction.size() - 1; i >= 0; i--) {
            if (keyToAction.valueAt(i) == act) keyToAction.removeAt(i);
        }
        keyToAction.put(keyCode, act);
    }

    static int actionByName(String name) {
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].equals(name)) return ACTIONS[i];
        }
        return 0;
    }

    int actionFor(KeyEvent ev) {
        if (ev == null) return 0;
        return keyToAction.get(ev.getKeyCode(), 0);
    }

    static boolean isPhysical(KeyEvent ev) {
        if (ev == null) return false;
        int src = ev.getSource();
        return (src & (InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_GAMEPAD
                | InputDevice.SOURCE_JOYSTICK | InputDevice.SOURCE_DPAD)) != 0
                || ev.getKeyCode() != KeyEvent.KEYCODE_UNKNOWN;
    }

    /** 设置页显示：列出绑定到某动作的物理键名（最多 3 个）。 */
    String boundKeys(String name) {
        int act = actionByName(name);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (int i = 0; i < keyToAction.size() && n < 3; i++) {
            if (keyToAction.valueAt(i) != act) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(KeyEvent.keyCodeToString(keyToAction.keyAt(i)).replace("KEYCODE_", ""));
            n++;
        }
        return sb.length() > 0 ? sb.toString() : "—";
    }
}
