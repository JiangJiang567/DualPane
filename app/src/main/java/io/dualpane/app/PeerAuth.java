package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 【0.1.319】对等配对白名单：远端要拉库清单、要让本机当主机，先把设备 ID 记进来。
 *
 * 存字符串集合（设备 ID)，不是 IP —— 换 Wi-Fi、换网段后 IP 会变，ID 不变。
 * 这是新增受控接口的门，**不动**推流那几个老接口：老版本/浏览器副屏照旧能用。
 */
final class PeerAuth {
    private static final String PREF = "dp_peer";
    private static final String KEY_PAIRED = "paired_ids";

    private PeerAuth() {}

    static Set<String> paired(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        // getStringSet 返回的集合不能直接改，复制一份出来
        return new LinkedHashSet<>(sp.getStringSet(KEY_PAIRED, new HashSet<String>()));
    }

    static boolean isPaired(Context c, String id) {
        return id != null && !id.isEmpty() && paired(c).contains(id);
    }

    static void pair(Context c, String id) {
        if (id == null || id.isEmpty()) return;
        Set<String> s = paired(c);
        if (s.add(id)) {
            c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putStringSet(KEY_PAIRED, s).apply();
        }
    }

    static void unpair(Context c, String id) {
        Set<String> s = paired(c);
        if (s.remove(id)) {
            c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putStringSet(KEY_PAIRED, s).apply();
        }
    }

    static int count(Context c) {
        return paired(c).size();
    }

    private static final String KEY_CODE = "pair_code";

    /** 本机配对码：4 位数字，首次用时随机生成，显示在设置页，对方输入即配对。 */
    static synchronized String code(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String v = sp.getString(KEY_CODE, "");
        if (v == null || v.length() != 4) {
            v = String.format(java.util.Locale.US, "%04d", new java.util.Random().nextInt(10000));
            sp.edit().putString(KEY_CODE, v).apply();
        }
        return v;
    }

    /** 换一个码：已配对的列表不清，只是新设备要用新码。 */
    static synchronized String renewCode(Context c) {
        String v = String.format(java.util.Locale.US, "%04d", new java.util.Random().nextInt(10000));
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_CODE, v).apply();
        return v;
    }
}
