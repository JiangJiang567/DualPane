package io.dualpane.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * 一条 WebSocket 推流连接：把「某块屏幕的最新 JPEG」按二进制帧推给副屏。
 * 比 MJPEG over HTTP 少一层 multipart 头，客户端用 canvas 直接画，
 * 丢帧策略是「永远只发最新一帧」，慢的终端自然降帧而不会堆积延迟。
 * 传输替身：M1 会把这里的 JPEG 换成 H.264/VP8 码流，握手与丢帧逻辑不变。
 */
final class WsStreamer {

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private WsStreamer() {}

    static boolean isWebSocket(String upgradeHeader) {
        return upgradeHeader != null && upgradeHeader.toLowerCase().contains("websocket");
    }

    static void handshake(OutputStream out, String key) throws IOException {
        String accept;
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((key.trim() + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            accept = Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IOException("sha1", e);
        }
        out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** 阻塞推流，直到对端断开或服务停止。 */
    static void pump(OutputStream out, MjpegServer server, String sid, InputStream in) throws IOException {
        byte[] last = null;
        while (server.isRunning()) {
            byte[] frame = server.frameFor(sid);
            if (frame == null || frame == last) {
                sleepQuietly(3);
                continue;
            }
            last = frame;
            try {
                writeFrame(out, frame);
            } catch (IOException e) {
                return;
            }
        }
    }

    /** 二进制帧（音频块也走这里）。 */
    static void writeBinary(OutputStream out, byte[] payload) throws IOException {
        out.write(0x82); // FIN + binary
        writeLength(out, payload.length);
        out.write(payload);
        out.flush();
    }

    /** 文本帧：/ws-audio 的第一条是 {"rate":48000,"ch":2}。 */
    static void writeText(OutputStream out, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        out.write(0x81); // FIN + text
        writeLength(out, payload.length);
        out.write(payload);
        out.flush();
    }

    private static void writeLength(OutputStream out, int len) throws IOException {
        if (len < 126) {
            out.write(len);
        } else if (len < 65536) {
            out.write(126);
            out.write(len >> 8);
            out.write(len & 0xFF);
        } else {
            out.write(127);
            for (int shift = 56; shift >= 0; shift -= 8) out.write((len >> shift) & 0xFF);
        }
    }

    private static void writeFrame(OutputStream out, byte[] payload) throws IOException {
        writeBinary(out, payload);
    }

    /** 读一个客户端帧（通常是 ping/close），只做最小处理，避免 TCP 缓冲区塞满。 */
    static void drain(InputStream in) {
        // 目前副屏不回传数据，输入走 /api/touch 与 /api/key，这里留空实现
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
