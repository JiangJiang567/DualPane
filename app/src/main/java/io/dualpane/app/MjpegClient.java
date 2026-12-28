package io.dualpane.app;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 原生 MJPEG 拉流客户端：直接吃主机的 /stream，完全不经过 WebView。
 *
 * 【为什么要有它】副屏页原来是 WebView 加载 rtc.html，车机那种老内核里
 * inset:/gap:/clamp() 整条声明失效，页面塌成一团。换页面档只能缓解，
 * 因为 WebView 版本在车机/电视上通常锁死出厂、关着自动更新。
 * 走原生以后，渲染只依赖 Canvas + BitmapFactory，跟系统内核彻底无关。
 *
 * 【分帧只认 Content-Length】服务端每条帧都带 Content-Length（见 MjpegServer
 * 的 --dpframe 分支），必须用它切，绝不能去 JPEG 里找 FFD9 —— 熵编码数据里
 * 出现 FFD9 的概率不低，猜边界迟早错位。
 *
 * 【只留最新帧的事不在这层做】这里只管按顺序把帧递出去。解码比网络慢时，
 * 由 ScreenView 侧的引用替换丢掉积压帧，这样延迟才不会越滚越大。
 */
public class MjpegClient implements Runnable {

    /** 帧与状态回调，都在拉流线程上调用，UI 侧自行切主线程。 */
    public interface Sink {
        void onFrame(byte[] jpeg, long recvAtMs);

        void onState(String text, boolean live);
    }

    private static final int HEAD_MAX = 4096;
    private static final int CONNECT_TIMEOUT = 1500;
    private static final long BACKOFF_MIN = 300;
    private static final long BACKOFF_MAX = 3000;

    private final String host;      // 形如 192.168.3.106:8080
    private final String sid;       // top / bottom / both
    private final String cid;       // 本机标识，服务端按 cid+sid 顶掉旧流
    private final int w, h, maxFps;
    private final Sink sink;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile HttpURLConnection conn;
    private volatile Thread thread;

    public MjpegClient(String host, String sid, String cid, int w, int h, int maxFps, Sink sink) {
        this.host = host;
        this.sid = sid;
        this.cid = cid;
        this.w = w;
        this.h = h;
        this.maxFps = maxFps;
        this.sink = sink;
    }

    public synchronized void start() {
        if (running.getAndSet(true)) return;
        thread = new Thread(this, "dp-mjpeg");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running.set(false);
        HttpURLConnection c = conn;
        if (c != null) {
            // disconnect 会打断阻塞中的 read，这是唯一能立刻停下来的手段
            try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
        Thread t = thread;
        if (t != null) t.interrupt();
        thread = null;
    }

    @Override
    public void run() {
        long backoff = BACKOFF_MIN;
        while (running.get()) {
            try {
                pull();
                backoff = BACKOFF_MIN;
            } catch (Throwable e) {
                if (!running.get()) break;
                state("重连中 · " + brief(e), false);
                sleep(backoff);
                backoff = Math.min(BACKOFF_MAX, backoff * 2);
            }
        }
    }

    private void pull() throws IOException {
        // 注意参数名是 fps（MJPEG 节的限流），不是 max_fps —— 服务端只认前者
        String url = "http://" + host + "/stream"
                + "?sid=" + enc(sid)
                + "&cid=" + enc(cid)
                + "&w=" + w + "&h=" + h
                + "&fps=" + maxFps;
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        synchronized (this) {
            if (!running.get()) {
                c.disconnect();
                return;
            }
            conn = c;
        }
        try {
            c.setConnectTimeout(CONNECT_TIMEOUT);
            // 0 = 不超时：服务端在没有新帧时会挂着不写，设了超时会被误判成断流
            c.setReadTimeout(0);
            c.setUseCaches(false);
            c.setRequestProperty("Connection", "close");
            c.setRequestProperty("Accept", "multipart/x-mixed-replace,*/*");

            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);

            state("已连接", true);
            InputStream in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
            long n = 0;
            byte[] jpeg;
            while (running.get() && (jpeg = nextFrame(in)) != null) {
                n++;
                sink.onFrame(jpeg, System.currentTimeMillis());
            }
            if (running.get()) throw new IOException("连接被对端关闭");
        } finally {
            synchronized (this) {
                if (conn == c) conn = null;
            }
            try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 读一帧。帧头形如：
     * --dpframe CRLF Content-Type: image/jpeg CRLF Content-Length: N CRLF CRLF <N 字节>
     * 返回 null 表示流已正常结束。
     */
    private byte[] nextFrame(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder(256);
        int run = 0;    // 连续匹配 \r\n\r\n 的进度
        int b;
        while (true) {
            b = in.read();
            if (b < 0) return null;
            head.append((char) b);
            if (b == '\r') {
                run = (run == 0 || run == 2) ? run + 1 : 1;
            } else if (b == '\n') {
                run = (run == 1 || run == 3) ? run + 1 : 0;
            } else {
                run = 0;
            }
            if (run == 4) break;
            if (head.length() > HEAD_MAX) throw new IOException("帧头异常");
        }

        int len = contentLength(head.toString());
        if (len <= 0) throw new IOException("帧头缺 Content-Length");
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            if (!running.get()) return null;
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new IOException("帧被截断 " + off + "/" + len);
            off += n;
        }
        return buf;
    }

    private int contentLength(String head) {
        int i = head.indexOf("Content-Length:");
        if (i < 0) {
            i = head.indexOf("content-length:");
            if (i < 0) return -1;
        }
        i += "Content-Length:".length();
        int end = head.indexOf("\r\n", i);
        String v = (end > 0 ? head.substring(i, end) : head.substring(i)).trim();
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void state(String text, boolean live) {
        try {
            sink.onState(text, live);
        } catch (Throwable ignored) {
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static String brief(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        return m.length() > 40 ? m.substring(0, 40) : m;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
