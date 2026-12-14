package io.dualpane.app;

import java.io.File;
import java.util.Locale;

/**
 * 【0.1.272】3DS 着色器缓存清理。
 *
 * 为什么要有它：Android 16 上 adb 已经删不了 app 的 ext_data_rw 目录（全部 Permission denied），
 * release 包又不能 run-as —— 想拿「冷启动」数据只能让 App 自己动手。
 *
 * 缓存布局（内核按 title + 驱动指纹落盘）：
 *   saves/shaders/vulkan/pipeline/00040000000AFD00-514344010000.bin
 *   saves/shaders/vulkan/transferable/00040000000AFD00_vs.vkch（另外 fs/gs/pl 各一份）
 *   saves/shaders/opengl/transferable/…、opengl/precompiled/…
 * 所以按文件名前缀（8 位十六进制 title）就能精确清某一款，0 表示全清。
 */
final class ShaderCache {

    /** 上一次 clear() 的结果，UI 直接拿来显示。 */
    static long lastFiles;
    static long lastBytes;

    private ShaderCache() {
    }

    /** title id 是 64 位：全 0 的半个别丢（00040000000AFD00 必须 16 位，8 位会变成 40000000AFD00 对不上文件名）。 */
    private static String hex(long tid) {
        return tid > 0xFFFFFFFFL ? String.format(Locale.ROOT, "%016X", tid)
                : String.format(Locale.ROOT, "%08X", tid);
    }

    /** titleId=0 → 全清。返回一行 JSON，UI 和 /api/clear-shaders 都用它。 */
    static String clear(long titleId) {
        String prefix = titleId == 0 ? null : hex(titleId);
        long[] acc = new long[2];   // [0]=文件数 [1]=字节
        File base = new File(DualPaneApp.context().getExternalFilesDir(null), "saves/shaders");
        // vulkan 是 3DS 主用后端；opengl 侧也清，免得切回 GL 又吃一份旧缓存
        for (String sub : new String[]{"vulkan/pipeline", "vulkan/transferable",
                "opengl/transferable", "opengl/precompiled"}) {
            sweep(new File(base, sub), prefix, acc);
        }
        String tid = titleId == 0 ? "ALL" : hex(titleId);
        lastFiles = acc[0];
        lastBytes = acc[1];
        String kb = String.format(Locale.ROOT, "%.1f", acc[1] / 1024.0 / 1024.0);
        BootTrace.stage(DualPaneApp.context(),
                "着色器缓存：清 " + tid + " 删 " + acc[0] + " 个文件 " + kb + "MB");
        return "{\"ok\":1,\"tid\":\"" + tid + "\",\"files\":" + acc[0]
                + ",\"mb\":" + kb + "}";
    }

    private static void sweep(File dir, String prefix, long[] acc) {
        if (dir == null || !dir.exists()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                sweep(f, prefix, acc);
                continue;
            }
            String n = f.getName();
            if (prefix != null && !n.startsWith(prefix)) continue;
            long len = f.length();
            if (f.delete()) {
                acc[0]++;
                acc[1] += len;
            }
        }
    }
}
