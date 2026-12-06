package io.dualpane.app;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;

import java.io.File;

/**
 * 【0.1.145+lib27】「体温」探针：把 热状态 / 大核频率 / 温区温度 塞进性能日志。
 *
 * 为什么需要它：3DS 投到车机 + 后台连拍之后，内核单帧从 26ms 涨到 160ms，光看耗时
 * 只能判断「算得慢了」，分不清是热降频、还是省电模式/后台限额在压频。
 * 加上这三个读数，卡顿现场就能直接对上「频率掉了 / 热状态升了」，不用再靠猜。
 *
 * 全部只读、不要权限：热状态走 PowerManager 公开 API，频率/温度读 sysfs，
 * 读不到就输出 n/a，任何异常都吞掉，不影响帧循环。
 */
final class Thermo {

    private static boolean inited;
    /** 主频最高那颗核的 scaling_cur_freq（kHz） */
    private static String freqPath;
    private static long freqMaxKhz;
    /** 挑中的温区 temp 文件 */
    private static String tempPath;

    private Thermo() {
    }

    private static void init() {
        if (inited) return;
        inited = true;

        // 1) 大核：挑 cpuinfo_max_freq 最大、且当前频率可读的那颗核
        try {
            File[] cpus = new File("/sys/devices/system/cpu").listFiles(
                    (d, n) -> n.matches("cpu[0-9]+"));
            long best = -1;
            if (cpus != null) {
                for (File c : cpus) {
                    File cur = new File(c, "cpufreq/scaling_cur_freq");
                    if (!cur.canRead()) continue;
                    long khz = readLong(new File(c, "cpufreq/cpuinfo_max_freq"));
                    if (khz > best) {
                        best = khz;
                        freqPath = cur.getAbsolutePath();
                    }
                }
            }
            freqMaxKhz = best > 0 ? best : 0;
        } catch (Throwable ignored) {
        }

        // 2) 温区：先找 SoC/CPU 类的强匹配，找不到再退让到 ap/cpu 这类弱匹配
        try {
            File[] zones = new File("/sys/class/thermal").listFiles(
                    (d, n) -> n.startsWith("thermal_zone"));
            String weak = null;
            if (zones != null) {
                for (File z : zones) {
                    String type = readText(new File(z, "type"));
                    if (type == null) continue;
                    String t = type.toLowerCase();
                    File f = new File(z, "temp");
                    if (!f.canRead()) continue;
                    if (t.contains("soc") || t.contains("mtkts") || t.contains("tsens")
                            || t.contains("cpu_therm")) {
                        tempPath = f.getAbsolutePath();
                        break;
                    }
                    if (weak == null && (t.contains("cpu") || t.contains("ap"))) {
                        weak = f.getAbsolutePath();
                    }
                }
            }
            if (tempPath == null) tempPath = weak;
        } catch (Throwable ignored) {
        }
    }

    /** 一行摘要：「 热=2(中度) 大核=1862/2400MHz 温=42℃」 */
    static String summary() {
        init();
        StringBuilder sb = new StringBuilder(48);
        int st = thermalStatus();
        sb.append(" 热=").append(st < 0 ? "n/a" : st + "(" + statusName(st) + ")");
        long khz = freqPath == null ? -1 : readLong(new File(freqPath));
        if (khz > 0) {
            sb.append(" 大核=").append(khz / 1000);
            if (freqMaxKhz > 0) sb.append('/').append(freqMaxKhz / 1000);
            sb.append("MHz");
        } else {
            sb.append(" 大核=n/a");
        }
        double c = temperatureC();
        if (!Double.isNaN(c)) sb.append(" 温=").append(Math.round(c)).append('℃');
        return sb.toString();
    }

    /** 0~6（Android 10+）；拿不到返回 -1 */
    static int thermalStatus() {
        if (Build.VERSION.SDK_INT < 29) return -1;
        try {
            Context c = DualPaneApp.context();
            if (c == null) return -1;
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm == null ? -1 : pm.getCurrentThermalStatus();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String statusName(int s) {
        switch (s) {
            case 0: return "正常";
            case 1: return "轻";
            case 2: return "中";
            case 3: return "重";
            case 4: return "极重";
            case 5: return "紧急";
            case 6: return "关机";
            default: return "?";
        }
    }

    /**
     * 热状态一变就写一条阶段日志：这是最早的「要开始降频了」信号，
     * 比等到 fps 掉下去再查崩溃包更早。
     */
    static void listenStatus() {
        if (Build.VERSION.SDK_INT < 29) return;
        try {
            Context c = DualPaneApp.context();
            if (c == null) return;
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            pm.addThermalStatusListener(status ->
                    BootTrace.stage(DualPaneApp.context(),
                            "thermal: 热状态 → " + status + "(" + statusName(status) + ")" + summary()));
        } catch (Throwable ignored) {
        }
    }

    // ---- sysfs 小工具 ----

    private static double temperatureC() {
        if (tempPath == null) return Double.NaN;
        long v = readLong(new File(tempPath));
        if (v <= 0) return Double.NaN;
        // 多数平台是毫摄氏度（42000），少数直接给摄氏度（42）
        return v > 1000 ? v / 1000.0 : v;
    }

    private static long readLong(File f) {
        String s = readText(f);
        if (s == null) return -1;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String readText(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[64];
            int n = in.read(buf);
            return n <= 0 ? null : new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
