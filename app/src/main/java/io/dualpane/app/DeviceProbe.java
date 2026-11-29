package io.dualpane.app;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 设备与 NPU 能力探测：只读、不申请权限、任何一步失败都不抛异常。
 *
 * 目的：在真正去下 QNN SDK 之前，先弄清这台机器上到底有什么——
 *  · 是不是我们以为的那颗 SoC（Build.SOC_MODEL / getprop）
 *  · 系统里有没有 QNN 后端库与 delegate so（决定「直接用」还是「整套打包」）
 *  · VINTF 清单里有没有 neuralnetworks HAL（NNAPI 是否被声明）
 *  · 有没有 GMS（决定 LiteRT 经 Play Services 的 NPU delegate 能不能用）
 *
 * 结果同时写到 外部私有目录/diag-device.txt，界面上一键导出。
 */
final class DeviceProbe {

    private DeviceProbe() {
    }

    /** 采集并落盘，返回全文。调用方须在后台线程执行。 */
    static String collectAndSave(Context ctx) {
        String text = collect(ctx);
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir != null) {
                File f = new File(dir, "diag-device.txt");
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable ignored) {
        }
        return text;
    }

    static String collect(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("DualPane 设备诊断 ")
                .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                .append('\n');

        section(sb, "基本");
        line(sb, "制造商", Build.MANUFACTURER);
        line(sb, "品牌", Build.BRAND);
        line(sb, "型号", Build.MODEL);
        line(sb, "设备代号", Build.DEVICE);
        line(sb, "产品", Build.PRODUCT);
        line(sb, "硬件", Build.HARDWARE);
        line(sb, "主板", Build.BOARD);
        if (Build.VERSION.SDK_INT >= 31) {
            line(sb, "SoC（SOC_MODEL）", Build.SOC_MODEL);
            line(sb, "SoC 厂商", Build.SOC_MANUFACTURER);
        }
        line(sb, "Android", Build.VERSION.RELEASE + "（SDK " + Build.VERSION.SDK_INT + "）");
        line(sb, "安全补丁", Build.VERSION.SECURITY_PATCH);
        line(sb, "ABI", join(Build.SUPPORTED_ABIS));
        line(sb, "CPU 核数", String.valueOf(Runtime.getRuntime().availableProcessors()));
        line(sb, "内存总量", memInfo(ctx));
        line(sb, "GLES", glesInfo(ctx));

        section(sb, "系统属性（过滤：soc/chip/board/hardware/dsp/npu/hexagon/qti）");
        String props = exec("getprop");
        if (props.isEmpty()) {
            line(sb, "(读取失败)", "getprop 无输出");
        } else {
            int hits = 0;
            for (String l : props.split("\n")) {
                String low = l.toLowerCase(Locale.US);
                if (low.contains("soc") || low.contains("chip") || low.contains("board")
                        || low.contains("hardware") || low.contains("dsp") || low.contains("npu")
                        || low.contains("hexagon") || low.contains("qti") || low.contains("msm")
                        || low.contains("sm6") || low.contains("adreno")) {
                    sb.append("  ").append(l.trim()).append('\n');
                    if (++hits >= 40) {
                        sb.append("  …（已截断）\n");
                        break;
                    }
                }
            }
            if (hits == 0) sb.append("  （没有匹配的属性，异常）\n");
        }

        section(sb, "NPU / DSP 相关库（系统分区内）");
        List<String> qnn = new ArrayList<>();
        List<String> snpe = new ArrayList<>();
        List<String> dsp = new ArrayList<>();
        for (String dir : LIB_DIRS) {
            String[] names = listMatching(dir, "qnn", "snpe", "hexagon", "adsp", "cdsprpc", "tflite");
            if (names == null) continue;
            for (String n : names) {
                String full = dir + "/" + n;
                String low = n.toLowerCase(Locale.US);
                if (low.contains("qnn")) qnn.add(full);
                else if (low.contains("snpe")) snpe.add(full);
                else if (low.contains("tflite")) qnn.add(full);
                else dsp.add(full);
            }
        }
        dump(sb, "QNN / TFLite delegate", qnn);
        dump(sb, "SNPE", snpe);
        dump(sb, "DSP / 其它", dsp);

        section(sb, "VINTF 清单（是否声明 neuralnetworks HAL）");
        int nnHits = 0;
        for (String p : VINTF_PATHS) {
            nnHits += countInFile(p, "neuralnetworks");
        }
        line(sb, "neuralnetworks 声明次数", String.valueOf(nnHits));
        if (nnHits > 0) {
            sb.append("  注：声明存在，但具体驱动与速度无法从应用内枚举，需要 adb dumpsys neuralnetworks 才能看到加速器列表\n");
        }

        section(sb, "GMS / 系统特性");
        line(sb, "Google Play 服务", gmsVersion(ctx));
        line(sb, "neuralnetworks 特性", feature(ctx, "android.hardware.neuralnetworks"));
        line(sb, "neural_networks 软件特性", feature(ctx, "android.software.neural_networks"));
        line(sb, "vulkan 版本", feature(ctx, "android.hardware.vulkan.version"));

        section(sb, "结论（按规则自动给出，供 M1 决策）");
        boolean hasQnnLib = !qnn.isEmpty();
        boolean hasDelegate = false;
        boolean hasHtp = false;
        for (String p : qnn) {
            String low = p.toLowerCase(Locale.US);
            if (low.contains("tflite") && low.contains("delegate")) hasDelegate = true;
            if (low.contains("htp")) hasHtp = true;
        }
        sb.append("  · QNN 后端库：").append(hasQnnLib ? "系统内存在（若 HTP 齐备可直接调用）" : "未发现 → 必须整套打包 QNN SDK 产物，或放弃 NPU 走 NNAPI/GPU").append('\n');
        sb.append("  · QNN TFLite delegate：").append(hasDelegate ? "存在" : "未发现（通常要自己塞进 jniLibs）").append('\n');
        sb.append("  · HTP 后端：").append(hasHtp ? "存在" : "未发现").append('\n');
        sb.append("  · NNAPI：").append(nnHits > 0 ? "有 HAL 声明（速度未知）" : "无声明").append('\n');
        sb.append("  · GMS：").append(gmsVersion(ctx).startsWith("未安装") ? "无（LiteRT 经 Play Services 的 NPU delegate 这条路不可用）" : "有（该路径可行）").append('\n');

        return sb.toString();
    }

    private static final String[] LIB_DIRS = {
            "/vendor/lib64", "/vendor/lib",
            "/vendor/lib64/rfsa/adsp", "/vendor/lib/rfsa/adsp", "/vendor/dsp",
            "/odm/lib64", "/odm/lib",
            "/system/lib64", "/system/lib",
            "/system_ext/lib64", "/product/lib64",
    };

    private static final String[] VINTF_PATHS = {
            "/vendor/etc/vintf/manifest.xml",
            "/vendor/etc/vintf/manifest/manifest.xml",
            "/odm/etc/vintf/manifest.xml",
    };

    private static void section(StringBuilder sb, String title) {
        sb.append("\n[").append(title).append("]\n");
    }

    private static void line(StringBuilder sb, String k, String v) {
        sb.append("  ").append(k).append("：").append(v == null || v.isEmpty() ? "（空）" : v).append('\n');
    }

    private static void dump(StringBuilder sb, String title, List<String> items) {
        if (items.isEmpty()) {
            sb.append("  ").append(title).append("：（无）\n");
            return;
        }
        sb.append("  ").append(title).append("（").append(items.size()).append(" 项）\n");
        int n = 0;
        for (String p : items) {
            sb.append("    ").append(p);
            try {
                File f = new File(p);
                if (f.length() > 0) {
                    sb.append("  ").append(String.format(Locale.US, "%.1f KB", f.length() / 1024.0));
                }
            } catch (Throwable ignored) {
            }
            sb.append('\n');
            if (++n >= 20) {
                sb.append("    …（已截断）\n");
                break;
            }
        }
    }

    /** 列目录里名字命中任一关键字（不区分大小写）的文件；目录不可读时返回 null。 */
    private static String[] listMatching(String dir, String... keys) {
        try {
            File d = new File(dir);
            if (!d.isDirectory() || !d.canRead()) return null;
            String[] all = d.list();
            if (all == null) return null;
            List<String> out = new ArrayList<>();
            for (String n : all) {
                String low = n.toLowerCase(Locale.US);
                for (String k : keys) {
                    if (low.contains(k)) {
                        out.add(n);
                        break;
                    }
                }
            }
            return out.isEmpty() ? null : out.toArray(new String[0]);
        } catch (Throwable e) {
            return null;
        }
    }

    private static int countInFile(String path, String needle) {
        try {
            File f = new File(path);
            if (!f.isFile() || !f.canRead()) return 0;
            byte[] buf = new byte[(int) Math.min(f.length(), 512 * 1024)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = in.read(buf);
                if (n <= 0) return 0;
                String s = new String(buf, 0, n, StandardCharsets.UTF_8).toLowerCase(Locale.US);
                int count = 0;
                int idx = 0;
                while ((idx = s.indexOf(needle, idx)) >= 0) {
                    count++;
                    idx += needle.length();
                }
                return count;
            }
        } catch (Throwable e) {
            return 0;
        }
    }

    private static String join(String[] arr) {
        if (arr == null || arr.length == 0) return "（空）";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(arr[i]);
        }
        return sb.toString();
    }

    private static String memInfo(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return String.format(Locale.US, "%.2f GB（可用 %.2f GB）",
                    mi.totalMem / 1073741824.0, mi.availMem / 1073741824.0);
        } catch (Throwable e) {
            return "（读取失败）";
        }
    }

    private static String glesInfo(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            String v = am.getDeviceConfigurationInfo().getGlEsVersion();
            // GPU 名字拿不到（需要 GL 上下文），这里只报 GLES 版本
            return v + "（GPU 名需 GL 上下文，未采）";
        } catch (Throwable e) {
            return "（读取失败）";
        }
    }

    private static String gmsVersion(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo("com.google.android.gms", 0).versionName;
        } catch (Throwable e) {
            return "未安装";
        }
    }

    private static String feature(Context ctx, String name) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm.hasSystemFeature(name) ? "有" : "无";
        } catch (Throwable e) {
            return "（未知）";
        }
    }

    private static String exec(String cmd) {
        StringBuilder out = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(cmd);
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) out.append(l).append('\n');
            }
            p.waitFor();
        } catch (Throwable e) {
            return "";
        }
        return out.toString();
    }
}
