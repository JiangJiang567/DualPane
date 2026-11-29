package io.dualpane.app;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/**
 * 主机侧音频：把当前内核的输出写到 AudioTrack。
 * melonDS 是 48kHz，3DS 的 DSP 是 32728Hz —— 采样率由 CoreSource 自己报。
 * 音频只在主机生成一份，副屏端不出声（与策划案里「音频单一来源」一致）。
 */
final class AudioOut {

    private static final int FRAMES = 512; // 单次读入的帧数（小块+更厚的硬件缓冲，抖动更小）

    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private CoreSource core;

    void start(CoreSource core) {
        stop();
        this.core = core;
        int rate = core != null ? core.audioSampleRate() : 48000;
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

        running = true;
        short[] buffer = new short[FRAMES * 2];
        thread = new Thread(() -> {
            while (running) {
                int n = this.core == null ? 0 : this.core.readAudio(buffer, FRAMES);
                if (n > 0) {
                    try {
                        track.write(buffer, 0, n * 2, AudioTrack.WRITE_BLOCKING);
                    } catch (Exception e) {
                        break;
                    }
                } else {
                    try {
                        Thread.sleep(4);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }, "audio-out");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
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
