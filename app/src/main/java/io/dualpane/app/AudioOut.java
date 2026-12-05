package io.dualpane.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 主机侧音频 + 分发音（0.1.137）。
 *
 * 内核的 PCM 队列只能被读一次，所以这里必须是唯一消费者：读出来以后按
 * {@link #route()} 决定「本机放 / 远端推 / 两端都放」。以前副屏只能静音，
 * 就是因为没有再分发这一层，谁去读谁就独占音频流。
 *
 * 路由存在 dp_pref 的 audioOut：0=仅主机 1=仅副屏 2=两端。
 */
final class AudioOut {

    static final int OUT_HOST = 0;
    static final int OUT_REMOTE = 1;
    static final int OUT_BOTH = 2;

    /** 远端分发口：每读出一块 PCM 就回调一次（不要在里面做耗时操作）。 */
    interface Sink {
        void onPcm(short[] buf, int frames, int rate);
    }

    private static final CopyOnWriteArrayList<Sink> sinks = new CopyOnWriteArrayList<>();
    private static volatile AudioOut current;

    /** 音频抽样率随内核变（melonDS 48k / 3DS 32728），远端也要用它初始化 AudioContext。 */
    static int currentRate = 48000;

    private static final int FRAMES = 512; // 单次读入的帧数（小块+更厚的硬件缓冲，抖动更小）

    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private CoreSource core;
    private volatile boolean hostAudible = true;

    static void addSink(Sink s) {
        if (s != null && !sinks.contains(s)) sinks.add(s);
    }

    static void removeSink(Sink s) {
        sinks.remove(s);
    }

    static int route() {
        Context c = DualPaneApp.context();
        if (c == null) return OUT_HOST;
        return c.getSharedPreferences("dp_pref", Context.MODE_PRIVATE)
                .getInt("audioOut", OUT_HOST);
    }

    static String routeName(int r) {
        switch (r) {
            case OUT_REMOTE: return "仅副屏";
            case OUT_BOTH: return "两端都放";
            default: return "仅主机";
        }
    }

    /** 改路由：落盘 + 立刻作用于正在播的那一路（不用重载 ROM）。 */
    static void setRoute(int r) {
        Context c = DualPaneApp.context();
        if (c != null) {
            c.getSharedPreferences("dp_pref", Context.MODE_PRIVATE).edit()
                    .putInt("audioOut", r < 0 || r > OUT_BOTH ? OUT_HOST : r).apply();
        }
        AudioOut a = current;
        if (a != null) a.applyRoute();
    }

    void start(CoreSource core) {
        stop();
        this.core = core;
        int rate = core != null ? core.audioSampleRate() : 48000;
        currentRate = rate;
        try {
            int minBuf = AudioTrack.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            // 模拟器是按「一帧一帧」往前推的，音频也是成块冒出来的，供给天然有抖动。
            // 硬件缓冲给到 ~120ms（每帧 4 字节 × 帧数），用来吸收一次卡顿（比如某帧跑了 25ms），
            // 否则 AudioTrack 一断供就出「咔咔」声。
            int bufSize = Math.max(minBuf, (int) (rate * 0.12f) * 4);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();
        } catch (Exception e) {
            // 某些设备不接受 32728Hz，宁可静音也不让主机端崩
            stop();
            return;
        }

        applyRoute();
        running = true;
        current = this;
        short[] buffer = new short[FRAMES * 2];
        thread = new Thread(() -> {
            // 音频线程优先级提到 URGENT_AUDIO：NDS 音频是按帧成块冒出来的，
            // 只要这条线程被普通线程挤掉几次，就会听成「拉长、不连贯」。
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            } catch (Throwable ignored) {
            }
            while (running) {
                int n = this.core == null ? 0 : this.core.readAudio(buffer, FRAMES);
                if (n > 0) {
                    if (hostAudible) {
                        try {
                            track.write(buffer, 0, n * 2, AudioTrack.WRITE_BLOCKING);
                        } catch (Exception e) {
                            break;
                        }
                    }
                    if (!sinks.isEmpty() && remoteAudible()) {
                        for (Sink s : sinks) {
                            try {
                                s.onPcm(buffer, n, rate);
                            } catch (Throwable ignored) {}
                        }
                    }
                } else {
                    // 没数据（内核这一帧还没产出音频）就别忙等：睡 1ms 再来，4ms 会明显拖出空档
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }, "audio-out");
        thread.setDaemon(true);
        thread.start();
    }

    private static boolean remoteAudible() {
        int r = route();
        return r == OUT_REMOTE || r == OUT_BOTH;
    }

    /** 路由变化时只调音量门，不重建 AudioTrack（重建会「咔」一声）。 */
    private void applyRoute() {
        int r = route();
        hostAudible = (r == OUT_HOST || r == OUT_BOTH);
        AudioTrack t = track;
        if (t != null) {
            try {
                if (hostAudible) {
                    if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) t.play();
                } else {
                    if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) t.pause();
                }
            } catch (Throwable ignored) {}
        }
    }

    void stop() {
        running = false;
        if (current == this) current = null;
        if (thread != null) {
            Thread t = thread;
            thread = null;
            t.interrupt();
            // 【0.1.89】必须等一下线程真的退出，不能只置标志就走人。
            // 这个线程正在 JNI 里读内核音频（3DS 的 g_sink / melonDS 的 SPU），
            // 主线程紧接着 release() 会把内核对象连同音频缓冲一起销毁 ——
            // 线程还在里面就是 use-after-free，真机上表现为「切内核必闪退」。
            // 300ms 是上限：正常情况下它在 4ms 的轮询粒度内就退了。
            try {
                t.join(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (track != null) {
            try { track.pause(); track.flush(); track.release(); } catch (Exception ignored) {}
            track = null;
        }
    }
}
