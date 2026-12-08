package io.dualpane.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 已连接设备与角色分配（0.1.138）。
 *
 * 副屏页面加载时就 /api/device/hello 报到，带一个 localStorage 里持久化的 id；
 * 主机按 id 记住「这台设备是显示设备还是手柄 P1~P4」。角色含义：
 *   0 = 显示（看画面）；1~4 = 虚拟手柄 P1~P4（不显示画面也能玩）。
 *
 * 为什么要服务端记：副屏刷新页面、切 Wi-Fi、休眠回来都不该丢角色；
 * 而且角色是「主机说了算」，不能让设备自己声明。
 */
final class Devices {

    static final int ROLE_DISPLAY = 0;
    static final int MAX_SLOT = 4;

    private static final Map<String, Dev> map = new LinkedHashMap<>();
    /** 被主机踢掉设备：90 秒内再来报到直接拒绝，避免刚踢完又自动连回来 */
    private static final Map<String, Long> blocked = new LinkedHashMap<>();
    private static final long BLOCK_MS = 90_000;
    /** 多久没心跳算掉线（页面 8 秒一次心跳） */
    static final long OFFLINE_MS = 20_000;

    private Devices() {}

    static final class Dev {
        String id = "";
        String name = "";
        String kind = "display";   // display / pad / unknown
        int role = ROLE_DISPLAY;
        long seenAt;
    }

    static synchronized String handleHello(String form) {
        Map<String, String> f = parse(form);
        String id = f.get("id");
        if (id == null || id.isEmpty()) id = "dev" + (map.size() + 1);
        Long until = blocked.get(id);
        if (until != null) {
            if (System.currentTimeMillis() < until) {
                return "{\"ok\":false,\"blocked\":true}";
            }
            blocked.remove(id);
        }
        Dev d = map.get(id);
        if (d == null) {
            d = new Dev();
            d.id = id;
            map.put(id, d);
        }
        d.kind = f.getOrDefault("kind", "display");
        String name = f.get("name");
        d.name = (name == null || name.isEmpty()) ? ("设备 " + id) : name;
        d.seenAt = System.currentTimeMillis();
        // 手柄页自己带 player=N 时，首次进来就占这个席位
        String p = f.get("player");
        if (p != null) {
            try {
                int slot = Integer.parseInt(p);
                if (slot >= 1 && slot <= MAX_SLOT) d.role = slot;
            } catch (NumberFormatException ignored) {}
        }
        return toJson(d);
    }

    static synchronized String handleRole(String form) {
        Map<String, String> f = parse(form);
        String id = f.get("id");
        Dev d = id == null ? null : map.get(id);
        if (d == null) return "{\"ok\":false}";
        try {
            int role = Integer.parseInt(f.getOrDefault("role", "0"));
            d.role = Math.max(ROLE_DISPLAY, Math.min(MAX_SLOT, role));
        } catch (NumberFormatException ignored) {}
        d.seenAt = System.currentTimeMillis();
        // 角色是独占的：同一席位只留最后设置的那台，避免两个 P1 打架
        if (d.role >= 1) {
            for (Dev other : map.values()) {
                if (other != d && other.role == d.role) other.role = ROLE_DISPLAY;
            }
        }
        return toJson(d);
    }

    /** 主机主动踢掉一台设备：摘掉记录、关掉它的画面通道、90 秒内拒绝重连。 */
    static synchronized String kick(String id) {
        if (id == null || id.isEmpty()) return "{\"ok\":false}";
        map.remove(id);
        blocked.put(id, System.currentTimeMillis() + BLOCK_MS);
        WebRtcBridge.closeKey(id);   // 副屏页的 cid 就是设备 id
        // 【0.1.192】踢设备必须连它占的 MJPEG 流一起放掉，否则配额还挂着：
        // 用户踢了「在线设备」却依旧是「推流连接数已满」，等于没踢。
        MjpegServer.closeStreamsForCid(id);
        return "{\"ok\":true}";
    }

    static synchronized String listJson() {
        JSONArray arr = new JSONArray();
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Dev>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Dev d = it.next().getValue();
            // 30 秒没心跳就当掉线，清掉避免列表越积越长
            if (now - d.seenAt > 30_000) { it.remove(); continue; }
            arr.put(new JSONObject(toMap(d)));
        }
        return arr.toString();
    }

    static synchronized List<Dev> snapshot() {
        return new ArrayList<>(map.values());
    }

    static synchronized void touch(String id) {
        Dev d = map.get(id);
        if (d != null) d.seenAt = System.currentTimeMillis();
    }

    private static Map<String, Object> toMap(Dev d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.id);
        m.put("name", d.name);
        m.put("kind", d.kind);
        m.put("role", d.role);
        m.put("online", System.currentTimeMillis() - d.seenAt < OFFLINE_MS);
        return m;
    }

    static boolean online(Dev d) {
        return System.currentTimeMillis() - d.seenAt < OFFLINE_MS;
    }

    private static String toJson(Dev d) {
        return new JSONObject(toMap(d)).toString();
    }

    private static Map<String, String> parse(String form) {
        Map<String, String> out = new LinkedHashMap<>();
        if (form == null) return out;
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                out.put(pair.substring(0, eq),
                        java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {
                out.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return out;
    }
}
