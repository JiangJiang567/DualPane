package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.SparseIntArray;
import android.view.InputDevice;
import android.view.KeyEvent;

import java.util.Map;

/**
 * 物理键盘 / 手柄 → 3DS 按键位掩码的映射表（0.1.72 新增）。
 *
 * 位序与 EmulatorActivity 的 A/B/START/… 常量一致，复用 MjpegServer.setHostMask 的并集入口。
 * 默认给一套常用键位；用户在设置页「按键映射」里点录制即可覆盖，落盘后重进仍生效。
 */
final class InputMapping {
    static final int A = 1;
    static final int B = 1 << 1;
    static final int SELECT = 1 << 2;
    static final int START = 1 << 3;
    static final int RIGHT = 1 << 4;
    static final int LEFT = 1 << 5;
    static final int UP = 1 << 6;
    static final int DOWN = 1 << 7;
    static final int R = 1 << 8;
    static final int L = 1 << 9;
    static final int X = 1 << 10;
    static final int Y = 1 << 11;

    /** 设置页列表顺序：名字 + 位掩码 */
    static final String[] NAMES = {
            "十字上", "十字下", "十字左", "十字右",
            "A", "B", "X", "Y", "L", "R", "Start", "Select"
    };
    static final int[] BITS = {
            UP, DOWN, LEFT, RIGHT, A, B, X, Y, L, R, START, SELECT
    };

    private static final String PREF = "dp_input_mapping";
    private static final int FMT = 1;

    private final SparseIntArray keyToBit = new SparseIntArray();

    static InputMapping load(Context ctx) {
        InputMapping m = new InputMapping();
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
                m.keyToBit.put(code, (Integer) e.getValue());
            } catch (Throwable ignored) {
            }
        }
        return m;
    }

    private void setDefaults() {
        keyToBit.clear();
        keyToBit.put(KeyEvent.KEYCODE_DPAD_UP, UP);
        keyToBit.put(KeyEvent.KEYCODE_DPAD_DOWN, DOWN);
        keyToBit.put(KeyEvent.KEYCODE_DPAD_LEFT, LEFT);
        keyToBit.put(KeyEvent.KEYCODE_DPAD_RIGHT, RIGHT);
        keyToBit.put(KeyEvent.KEYCODE_A, A);
        keyToBit.put(KeyEvent.KEYCODE_B, B);
        keyToBit.put(KeyEvent.KEYCODE_X, X);
        keyToBit.put(KeyEvent.KEYCODE_Y, Y);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_A, A);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_B, B);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_X, X);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_Y, Y);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_L1, L);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_L2, L);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_R1, R);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_R2, R);
        keyToBit.put(KeyEvent.KEYCODE_Q, L);
        keyToBit.put(KeyEvent.KEYCODE_E, R);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_START, START);
        keyToBit.put(KeyEvent.KEYCODE_BUTTON_SELECT, SELECT);
        keyToBit.put(KeyEvent.KEYCODE_SPACE, START);
        keyToBit.put(KeyEvent.KEYCODE_SHIFT_LEFT, SELECT);
    }

    void save(Context ctx) {
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit();
        ed.clear().putInt("v", FMT);
        for (int i = 0; i < keyToBit.size(); i++) {
            ed.putInt("k" + keyToBit.keyAt(i), keyToBit.valueAt(i));
        }
        ed.apply();
    }

    void reset(Context ctx) {
        setDefaults();
        save(ctx);
    }

    /** 录制绑定：同一物理键改绑到新位；原键位若已绑同一个目标则先让位，避免一键双触发。 */
    void bind(String name, int keyCode) {
        int bit = bitByName(name);
        if (bit == 0) return;
        for (int i = keyToBit.size() - 1; i >= 0; i--) {
            if (keyToBit.valueAt(i) == bit) keyToBit.removeAt(i);
        }
        keyToBit.put(keyCode, bit);
    }

    static int bitByName(String name) {
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].equals(name)) return BITS[i];
        }
        return 0;
    }

    int bitFor(KeyEvent ev) {
        if (ev == null) return 0;
        return keyToBit.get(ev.getKeyCode(), 0);
    }

    /** 键盘 / 手柄事件都算外部输入；触摸事件不走这里。 */
    static boolean isPhysical(KeyEvent ev) {
        if (ev == null) return false;
        int src = ev.getSource();
        return (src & (InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_GAMEPAD
                | InputDevice.SOURCE_JOYSTICK | InputDevice.SOURCE_DPAD)) != 0
                || ev.getKeyCode() != KeyEvent.KEYCODE_UNKNOWN;
    }

    /** 设置页显示用：列出绑定到某个 3DS 键的物理键名（最多 2 个）。 */
    String boundKeys(String name) {
        int bit = bitByName(name);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keyToBit.size(); i++) {
            if (keyToBit.valueAt(i) != bit) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(KeyEvent.keyCodeToString(keyToBit.keyAt(i))
                    .replace("KEYCODE_", ""));
        }
        return sb.length() == 0 ? "未绑定" : sb.toString();
    }

    /** 导出到按键布局 JSON，字段名直接叫 input_mapping。 */
    String exportJson() {
        StringBuilder sb = new StringBuilder("{\n");
        for (int i = 0; i < keyToBit.size(); i++) {
            String target = "未知";
            for (int j = 0; j < BITS.length; j++) {
                if (BITS[j] == keyToBit.valueAt(i)) target = NAMES[j];
            }
            sb.append("    \"").append(KeyEvent.keyCodeToString(keyToBit.keyAt(i)))
                    .append("\": \"").append(target).append("\"")
                    .append(i + 1 < keyToBit.size() ? ",\n" : "\n");
        }
        sb.append("  }");
        return sb.toString();
    }
}
