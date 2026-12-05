package io.dualpane.app;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 远端音频（0.1.137）：把主机 PCM 按 1024 帧一块（48k 下约 21ms）推给副屏。
 *
 * 为什么不用 WebRTC 音轨：WebRTC 的音频入口只认麦克风，要把内核 PCM 塞进去得自己
 * 实现 AudioDeviceModule，代价和风险都不划算。这里走 WebSocket 传裸 PCM：
 * 48k 立体声 16bit ≈ 1.5Mbps，5GHz 局域网完全吃得下，客户端用 WebAudio 排队播放。
 * 协议留了升级口：第一条是 JSON 头，之后全是二进制；将来换 Opus 只改这一段。
 *
 * 迟到的处理原则和视频一致：宁可丢块，不排队。单客户端队列超过 6 块就丢最旧的，
 * 否则声音会越放越晚，最后和画面差出半秒。
 */
final class RemoteAudio implements AudioOut.Sink {

    private static final RemoteAudio INSTANCE = new RemoteAudio();

    /** 每块 1024 帧（48k 下约 21ms，32728 下约 31ms） */
    private static final int CHUNK_FRAMES = 1024;
    private static final int CHUNK_SHORTS = CHUNK_FRAMES * 2;
    /** 单客户端最多排 6 块（≈128ms） */
    private static final int MAX_QUEUE = 6;

    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private final short[] acc = new short[CHUNK_SHORTS * 8];
    private int accN;
    private volatile int rate = 48000;

    /** 统一在主机侧重采样到 48k：浏览器 AudioContext 基本只能跑 44.1k/48k，
     *  3DS 的 32728Hz 直接送过去会变快、变尖。 */
    private static final int OUT_RATE = 48000;
    private final short[] rsBuf = new short[CHUNK_SHORTS * 8];
    private double srcPos;
    private int lastRate;

    private RemoteAudio() {}

    static RemoteAudio get() { return INSTANCE; }

    /** 服务端起来时挂一次，之后 AudioOut 每读出一块 PCM 都会送到这里。 */
    static void ensureAttached() { AudioOut.addSink(INSTANCE); }

    int clientCount() { return clients.size(); }

    int sampleRate() { return rate; }

    @Override
    public void onPcm(short[] buf, int frames, int rate) {
        if (rate != lastRate) { srcPos = 0; lastRate = rate; }
        this.rate = OUT_RATE;   // 对外一律 48k
        if (clients.isEmpty()) { accN = 0; return; }
        short[] data = buf;
        int n = frames;
        if (rate != OUT_RATE) {
            n = resample(buf, frames, rate);
            data = rsBuf;
        }
        int total = n * 2;
        int off = 0;
        while (off < total) {
            int can = Math.min(CHUNK_SHORTS - accN, total - off);
            System.arraycopy(data, off, acc, accN, can);
            accN += can;
            off += can;
            if (accN >= CHUNK_SHORTS) {
                flushChunk();
                accN = 0;
            }
        }
    }

    /** 线性插值重采样，保留跨块相位，避免块边界出现「咔哒」声。 */
    private int resample(short[] buf, int frames, int rate) {
        double step = (double) rate / OUT_RATE;
        int out = 0;
        double p = srcPos;
        while (p < frames - 1 && (out + 1) * 2 < rsBuf.length) {
            int i = (int) p;
            int j = i + 1;
            float t = (float) (p - i);
            short l0 = buf[i * 2], l1 = buf[j * 2];
            short r0 = buf[i * 2 + 1], r1 = buf[j * 2 + 1];
            rsBuf[out * 2] = (short) (l0 + (l1 - l0) * t);
            rsBuf[out * 2 + 1] = (short) (r0 + (r1 - r0) * t);
            out++;
            p += step;
        }
        srcPos = p - frames;
        return out;
    }

    private void flushChunk() {
        byte[] bytes = new byte[CHUNK_SHORTS * 2];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer().put(acc, 0, CHUNK_SHORTS);
        for (Client c : clients) c.enqueue(bytes);
    }

    /** 一条 /ws-audio 连接：发完头就一直往客户端灌块，直到对端断开。 */
    void accept(OutputStream out) {
        Client c = new Client(out);
        clients.add(c);
        try {
            WsStreamer.writeText(out, "{\"rate\":" + rate + ",\"ch\":2}");
            c.pump();
        } catch (Throwable ignored) {
        } finally {
            clients.remove(c);
        }
    }

    private static final class Client {
        private final OutputStream out;
        private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        private boolean closed;

        Client(OutputStream out) { this.out = out; }

        void enqueue(byte[] b) {
            synchronized (queue) {
                if (closed) return;
                while (queue.size() >= MAX_QUEUE) queue.pollFirst();
                queue.addLast(b);
                queue.notifyAll();
            }
        }

        void pump() throws IOException {
            while (true) {
                byte[] chunk;
                synchronized (queue) {
                    while (queue.isEmpty() && !closed) {
                        try {
                            queue.wait(300);
                        } catch (InterruptedException e) {
                            closed = true;
                        }
                    }
                    chunk = queue.pollFirst();
                }
                if (chunk == null) {
                    // 队列长时间没数据（内核暂停/静音段），照样往下走，别空转
                    continue;
                }
                try {
                    WsStreamer.writeBinary(out, chunk);
                } catch (IOException e) {
                    synchronized (queue) { closed = true; }
                    throw e;
                }
            }
        }
    }
}
