package io.dualpane.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 【0.1.319】对等客户端：跟另一台 DualPane 对话。
 *
 * - 配对：拿对方设置页上的 4 位码换白名单条目（POST /api/peer/pair）
 * - 拉库：GET /api/peer/roms（带 X-DP-Peer，未配对返回 needPair）
 * - 拉 ROM：GET /rom/&lt;id&gt; 存本地 .part 再改名，落进 roms/&lt;sys&gt;/ 后重扫库
 * - 遥控：POST /api/host/start，让对端载 ROM 并回副屏地址
 *
 * 只做「拉」，不做「推」：推的那条老路（/api/rom/upload）浏览器副屏页也在用，别搅。
 */
final class PeerRemote {
    static final String TAG = "DpPeerRemote";

    /** 远端一条 ROM：字段跟 /api/emu/roms 对齐，够显示和下载用。 */
    static final class Rom {
        String id = "";
        String name = "";
        String sys = "";
        long size = 0;
        boolean runnable = true;

        String label() {
            return name + "  " + mb(size);
        }
    }

    interface Progress {
        /** got/total 字节；eta 是给人看的一句话（可能为「估算中」）。 */
        void onProgress(long got, long total, String eta);
    }

    interface Cancel {
        boolean cancelled();
    }

    private PeerRemote() {}

    private static String mb(long bytes) {
        if (bytes <= 0) return "0MB";
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1fGB", bytes / (1024.0 * 1024 * 1024));
        }
        return ((bytes + 1048575) / 1048576) + "MB";
    }

    private static HttpURLConnection open(String ip, int port, String path, String method, String myId)
            throws Exception {
        URL u = new URL("http", ip, port, path.startsWith("/") ? path : "/" + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(4000);
        c.setReadTimeout(20000);
        if (myId != null && !myId.isEmpty()) c.setRequestProperty("X-DP-Peer", myId);
        return c;
    }

    private static String readText(HttpURLConnection c) throws Exception {
        InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        try (InputStream is = new BufferedInputStream(in)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** 配对：码对返回 true。 */
    static boolean pair(ClientActivity.Peer p, String myId, String code) throws Exception {
        HttpURLConnection c = open(p.ip, p.port, "/api/peer/pair", "POST", myId);
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            String body = "{\"id\":\"" + myId + "\",\"code\":\"" + code + "\"}";
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            return new JSONObject(readText(c)).optBoolean("ok");
        } finally {
            c.disconnect();
        }
    }

    /** 拉远端库；返回原始 JSON，调用方自己看 needPair / ok。 */
    static JSONObject romsJson(ClientActivity.Peer p, String myId) throws Exception {
        HttpURLConnection c = open(p.ip, p.port, "/api/peer/roms", "GET", myId);
        try {
            return new JSONObject(readText(c));
        } finally {
            c.disconnect();
        }
    }

    /** 把 roms 里的 items 拆成列表。 */
    static List<Rom> parseRoms(JSONObject o) {
        List<Rom> out = new ArrayList<>();
        JSONObject roms = o == null ? null : o.optJSONObject("roms");
        JSONArray arr = roms == null ? null : roms.optJSONArray("items");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject e = arr.optJSONObject(i);
            if (e == null) continue;
            Rom r = new Rom();
            r.id = e.optString("id", "");
            r.name = e.optString("name", "");
            r.sys = e.optString("sys", "");
            r.size = e.optLong("size", 0);
            r.runnable = e.optBoolean("runnable", true);
            if (e.optBoolean("missing", false)) continue;
            if (r.id.isEmpty() || r.name.isEmpty()) continue;
            out.add(r);
        }
        return out;
    }

    /** 让对端当主机：返回对端给的 JSON（含 padUrl 或 err）。 */
    static JSONObject hostStart(ClientActivity.Peer p, String myId, String romId) throws Exception {
        HttpURLConnection c = open(p.ip, p.port, "/api/host/start", "POST", myId);
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            String body = "{\"romId\":\"" + romId + "\"}";
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            return new JSONObject(readText(c));
        } finally {
            c.disconnect();
        }
    }

    /**
     * 拉 ROM 到本机：写完 .part 再改名（断线不污染库），落进去后立刻重扫。
     *
     * ETA 用滑动平均而不是「总字节 / 首秒速率」：Wi-Fi 前两秒通常虚高，按首秒算出来的
     * 时间会明显偏乐观，用户以为快好了结果还要等一倍。
     */
    static File download(ClientActivity.Peer p, String myId, Rom r, Progress cb, Cancel cancel)
            throws Exception {
        android.content.Context ctx = DualPaneApp.context();
        Library lib = MjpegServer.lib();
        if (lib == null) throw new java.io.IOException("本机游戏库还没就绪");
        String sys = r.sys == null || r.sys.isEmpty() ? "other" : r.sys;
        File dir = new File(new File(lib.root(), "roms"), sys);
        if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("建目录失败：" + dir);
        File target = new File(dir, safeName(r.name));
        if (target.isFile() && target.length() == r.size && r.size > 0) {
            // 同名同大小 = 已经有了，不必再拉一遍
            return target;
        }
        long usable = dir.getUsableSpace();
        if (r.size > 0 && usable > 0 && r.size + 64L * 1024 * 1024 > usable) {
            throw new java.io.IOException("空间不够：要 " + mb(r.size) + "，可用 " + mb(usable));
        }

        File part = new File(dir, target.getName() + ".part");
        String path = "/rom/" + URLEncoder.encode(r.id, "UTF-8");
        HttpURLConnection c = open(p.ip, p.port, path, "GET", myId);
        InputStream in = null;
        try {
            int code = c.getResponseCode();
            if (code >= 400) throw new java.io.IOException("对端拒绝：" + readText(c));
            long total = c.getContentLengthLong();
            if (total <= 0) total = r.size;
            in = new BufferedInputStream(c.getInputStream(), 65536);
            long got = 0;
            double rate = 0;              // 字节/毫秒 的滑动平均
            long markAt = System.currentTimeMillis();
            long markBytes = 0;
            long lastCb = 0;
            try (FileOutputStream fo = new FileOutputStream(part)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    got += n;
                    if (cancel != null && cancel.cancelled()) {
                        throw new InterruptedIOException();
                    }
                    long now = System.currentTimeMillis();
                    if (now - markAt >= 500) {
                        double inst = (got - markBytes) / (double) Math.max(1, now - markAt);
                        rate = rate <= 0 ? inst : rate * 0.7 + inst * 0.3;
                        markAt = now;
                        markBytes = got;
                    }
                    if (cb != null && now - lastCb >= 1000) {
                        lastCb = now;
                        cb.onProgress(got, total, eta(got, total, rate));
                    }
                }
                fo.getFD().sync();
            }
            if (total > 0 && got < total - 1024) {
                part.delete();
                throw new java.io.IOException("只收到 " + mb(got) + " / " + mb(total) + "，已丢弃残包");
            }
            if (!part.renameTo(target)) {
                part.delete();
                throw new java.io.IOException("改名失败：" + target);
            }
            lib.scan(ctx);
            return target;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            c.disconnect();
        }
    }

    /** Java 里没有专门的「用户取消」异常，借一个用。 */
    static final class InterruptedIOException extends java.io.IOException {
        InterruptedIOException() { super("已取消"); }
    }

    private static String eta(long got, long total, double bytesPerMs) {
        if (total <= 0) return "已收 " + mb(got);
        long left = total - got;
        if (bytesPerMs <= 0.01) return mb(got) + " / " + mb(total) + " · 估算中";
        long sec = Math.round(left / bytesPerMs / 1000.0);
        String t = sec < 60 ? sec + " 秒" : (sec / 60) + " 分 " + (sec % 60) + " 秒";
        return mb(got) + " / " + mb(total) + " · 约剩 " + t;
    }

    private static String safeName(String name) {
        String n = name == null ? "rom.bin" : name.trim();
        n = n.replace('/', '_').replace('\\', '_');
        if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "rom.bin";
        return n;
    }
}
