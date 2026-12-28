package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Locale;
import java.util.UUID;

/**
 * 【0.1.319】局域网对等身份：稳定设备 ID + 好认的设备名。
 *
 * 起因：副屏扫描只按 IP 列条，同一台设备多网卡/多网段会出好几条，用户根本不知道该选哪个。
 * ID 存 prefs（卸载重装才变），不用 ANDROID_ID —— 分应用取值可能不同，部分机型还会重置。
 */
final class PeerId {
    private static final String PREF = "dp_peer";
    private static final String KEY_ID = "peer_id";
    private static volatile String cachedId;

    private PeerId() {}

    static synchronized String get(Context ctx) {
        if (cachedId != null) return cachedId;
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String id = sp.getString(KEY_ID, "");
        if (id == null || id.length() < 8) {
            id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            sp.edit().putString(KEY_ID, id).apply();
        }
        cachedId = id;
        return id;
    }

    /** 设备名：「厂商 型号」，型号自带厂商前缀时不重复（OPPO K12s 而不是 OPPO OPPO K12s）。 */
    static String name() {
        String man = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String mod = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (mod.isEmpty()) return man.isEmpty() ? "未知设备" : man;
        if (man.isEmpty()) return mod;
        String manLow = man.toLowerCase(Locale.ROOT);
        if (mod.toLowerCase(Locale.ROOT).startsWith(manLow)) return mod;
        man = Character.toUpperCase(man.charAt(0)) + man.substring(1);
        return man + " " + mod;
    }

    static String versionName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    @SuppressWarnings("deprecation")
    static int versionCode(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }
}
