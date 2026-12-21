package io.dualpane.app;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 3DS 密钥与种子库的导入、校验与状态（纯 Java，不碰内核）。
 *
 * 落盘位置必须和内核一致：内核的 SysDataDir = &lt;UserDir&gt;/sysdata，而 UserDir 就是
 * files/saves（见 jni_3ds.cpp::ApplySaveDir），所以这里写 files/saves/sysdata/。
 * 内核在 InitKeys 时会自己读这两个文件，本类只负责「校验 + 原子替换 + 出摘要」。
 *
 * 绝不内置任何密钥：只处理用户自己选的文件，日志和界面都不打印密钥内容。
 */
final class KeyStore {

    static final String AES_FILE = "aes_keys.txt";
    static final String SEED_FILE = "seeddb.bin";

    /** aes_keys.txt 正常也就几十行，给 1MB 已经远超；种子库按 8MB 卡住 */
    private static final int MAX_KEYS_BYTES = 1 << 20;
    private static final int MAX_SEED_BYTES = 8 << 20;

    /** seeddb.bin：4 字节条数 + 12 字节填充，之后每条 0x20（title_id 8 + seed 16 + 保留 8） */
    private static final long SEED_HEADER = 0x10L;
    private static final long SEED_ENTRY = 0x20L;
    private static final int MAX_SEED_COUNT = 1 << 20;

    private static final Pattern SLOT =
            Pattern.compile("slot0x([0-9A-Fa-f]{1,2})Key([XYN])");
    private static final Pattern COMMON = Pattern.compile("common([0-5])");
    private static final Pattern NFC_SECRET =
            Pattern.compile("nfcSecret([01])(Phrase|Seed|HmacKey)");

    /** 上游 release 构建会忽略这几个（ES/NCCH 签名用），保留但不影响解密 */
    private static final String[] PROTECTED = {
            "esRootExp", "esRootMod", "accessDescExp", "accessDescMod", "ncchCfaExp", "ncchCfaMod",
    };

    private static final String[] CONSTANTS = {
            "otpKey", "otpIV", "movableKeyY", "movableCmacY", "dlpKeyY", "nfcKeyY", "nfcIv",
            "dlpChecksumModIv",
    };

    private KeyStore() {}

    static File dir(Context c) {
        File saves = new File(c.getExternalFilesDir(null), "saves");
        File d = new File(saves, "sysdata");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    // ---- 导入 ----

    static final class Result {
        final boolean ok;
        final String text;
        Result(boolean ok, String text) {
            this.ok = ok;
            this.text = text;
        }
    }

    static Result importKeys(Context c, Uri uri) {
        byte[] data = readAll(c.getContentResolver(), uri, MAX_KEYS_BYTES);
        if (data == null || data.length == 0) {
            return new Result(false, "读不到所选文件，或超过了 1MB 上限（SAF 授权可能已失效，请重新选）");
        }
        String text = new String(data, StandardCharsets.UTF_8);
        if (text.length() > 0 && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }

        StringBuilder normalized = new StringBuilder(text.length() + 32);
        Stats st = parse(text, normalized);
        if (st.valid == 0) {
            String hint = st.badSamples.isEmpty() ? "文件里没有 slot0x..KeyX/Y/N、common0-5 这类行"
                    : "示例坏行：" + st.badSamples.get(0);
            return new Result(false, "没识别到任何密钥行 —— " + hint);
        }

        File tmp = new File(dir(c), AES_FILE + ".tmp");
        try {
            write(tmp, normalized.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return new Result(false, "写临时文件失败：" + msg(e));
        }
        if (!replace(tmp, new File(dir(c), AES_FILE))) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return new Result(false, "替换 aes_keys.txt 失败（存储不可写或被占用）");
        }
        // 【0.1.307】内核上游的文件名是 keys.txt（common_paths.h::KEYS_FILE），App 这边一直写
        // aes_keys.txt —— 结果「主页显示 Secure1 ✓、内核却报 KeyX missing」。内核现在两个名都读，
        // 这里再落一份同名副本，保证换了内核版本或用户手动换成上游 keys.txt 时都能用。
        try {
            write(new File(dir(c), "keys.txt"), normalized.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // 副本失败不影响主文件
        }
        return new Result(true, "已导入密钥 " + st.valid + " 条" + st.describeMissing()
                + (st.bad > 0 ? "；跳过 " + st.bad + " 行无法识别的内容" : "")
                + (st.ignoredProtected > 0 ? "；" + st.ignoredProtected + " 条签名键会被内核忽略" : "")
                + (st.injectedAesHeader ? "；已自动补 :AES 段头" : ""));
    }

    static Result importSeedDb(Context c, Uri uri) {
        byte[] data = readAll(c.getContentResolver(), uri, MAX_SEED_BYTES);
        if (data == null || data.length == 0) {
            return new Result(false, "读不到所选文件，或超过了 8MB 上限（SAF 授权可能已失效，请重新选）");
        }
        if (data.length < SEED_HEADER) {
            return new Result(false, "文件太小（" + data.length + " 字节），不是 seeddb.bin");
        }
        long count = le32(data, 0);
        if (count > MAX_SEED_COUNT) {
            return new Result(false, "头部条数 " + count + " 不合理，文件可能不是 seeddb.bin");
        }
        long want = SEED_HEADER + count * SEED_ENTRY;
        if (data.length != want) {
            return new Result(false, "结构对不上：头部写着 " + count + " 条（应为 " + want
                    + " 字节），实际 " + data.length + " 字节");
        }

        File tmp = new File(dir(c), SEED_FILE + ".tmp");
        try {
            write(tmp, data);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return new Result(false, "写临时文件失败：" + msg(e));
        }
        if (!replace(tmp, new File(dir(c), SEED_FILE))) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return new Result(false, "替换 seeddb.bin 失败（存储不可写或被占用）");
        }
        return new Result(true, "已导入种子库 " + count + " 条（只有带 seed 标志的标题才用得上）");
    }

    // ---- 状态 ----

    static final class Status {
        boolean keysFile, seedFile;
        int keyCount, seedCount, commonCount;
        boolean secure1, secure2, secure3, secure4, generatorConstant, injectedAesHeader;
        int bad, ignoredProtected;
    }

    static Status status(Context c) {
        Status s = new Status();
        File keys = new File(dir(c), AES_FILE);
        if (keys.exists() && keys.length() > 0 && keys.length() <= MAX_KEYS_BYTES) {
            s.keysFile = true;
            String text = readText(keys);
            Stats st = parse(text, null);
            s.keyCount = st.valid;
            s.bad = st.bad;
            s.ignoredProtected = st.ignoredProtected;
            s.secure1 = st.slotX.contains("2C");
            s.secure2 = st.slotX.contains("25");
            s.secure3 = st.slotX.contains("18");
            s.secure4 = st.slotX.contains("1B");
            s.generatorConstant = st.generatorConstant;
            s.commonCount = st.common.size();
        }
        File seeds = new File(dir(c), SEED_FILE);
        if (seeds.exists() && seeds.length() >= SEED_HEADER) {
            try (InputStream in = new FileInputStream(seeds)) {
                byte[] head = new byte[(int) SEED_HEADER];
                int n = in.read(head);
                if (n == SEED_HEADER) {
                    long count = le32(head, 0);
                    if (count >= 0 && count <= MAX_SEED_COUNT
                            && seeds.length() == SEED_HEADER + count * SEED_ENTRY) {
                        s.seedFile = true;
                        s.seedCount = (int) count;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return s;
    }

    /** 主界面状态区一行摘要（不暴露任何密钥内容）。 */
    static String brief(Context c) {
        Status s = status(c);
        if (!s.keysFile) {
            return "3DS 密钥：未导入（加密镜像打不开，解密镜像不受影响）";
        }
        StringBuilder sb = new StringBuilder("3DS 密钥：").append(s.keyCount).append(" 条");
        sb.append(" · Secure1 ").append(s.secure1 ? "✓" : "✗");
        sb.append(" Secure2 ").append(s.secure2 ? "✓" : "✗");
        sb.append(" Secure3 ").append(s.secure3 ? "✓" : "✗");
        sb.append(" Secure4 ").append(s.secure4 ? "✓" : "✗");
        sb.append(" 常量 ").append(s.generatorConstant ? "✓" : "✗");
        sb.append(" common ").append(s.commonCount);
        sb.append(" · 种子 ").append(s.seedFile ? s.seedCount : 0);
        String miss = missingHint(s);
        if (!miss.isEmpty()) sb.append("\n　　还缺：").append(miss);
        return sb.toString();
    }

    /** /api/state 里的 keys 字段（网页参数面板直接显示）。 */
    static String json(Context c) {
        Status s = status(c);
        String note = missingHint(s);
        return "{\"present\":" + s.keysFile
                + ",\"count\":" + s.keyCount
                + ",\"secure1\":" + s.secure1
                + ",\"secure2\":" + s.secure2
                + ",\"secure3\":" + s.secure3
                + ",\"secure4\":" + s.secure4
                + ",\"gen\":" + s.generatorConstant
                + ",\"common\":" + s.commonCount
                + ",\"seeds\":" + s.seedCount
                + ",\"bad\":" + s.bad
                + ",\"note\":\"" + escape(note) + "\"}";
    }

    private static String missingHint(Status s) {
        if (!s.keysFile) return "aes_keys.txt（可由自己的 boot9.bin 生成）";
        List<String> missing = new ArrayList<>();
        if (!s.generatorConstant) missing.add("generatorConstant");
        if (!s.secure1) missing.add("Secure1 KeyX");
        if (s.commonCount == 0) missing.add("common0");
        if (!s.secure2) missing.add("Secure2 KeyX（后期/New 3DS 标题需要）");
        if (!s.secure3) missing.add("Secure3 KeyX（部分更新后的标题需要）");
        if (!s.secure4) missing.add("Secure4 KeyX（少数新标题需要）");
        if (!s.seedFile) missing.add("seeddb.bin（seed 标志的标题才需要）");
        return String.join("、", missing);
    }

    // ---- 解析 ----

    private static final class Stats {
        int valid, bad, ignoredProtected;
        boolean generatorConstant, injectedAesHeader;
        final Set<String> slotX = new LinkedHashSet<>();
        final Set<Integer> common = new LinkedHashSet<>();
        final List<String> badSamples = new ArrayList<>();

        String describeMissing() {
            List<String> missing = new ArrayList<>();
            if (!generatorConstant) missing.add("generatorConstant（缺它推不出 normal key）");
            if (!slotX.contains("2C")) missing.add("Secure1 KeyX");
            if (common.isEmpty()) missing.add("common0");
            return missing.isEmpty() ? "" : "，但仍缺 " + String.join("、", missing);
        }
    }

    /**
     * 逐行按上游 LoadPresetKeys 的规则解析：只认 `:AES` 段里的 `名字=值`。
     * normalized 非空时顺手重写一份「内核一定能读到」的文本（必要时补 :AES 段头、丢掉坏行）。
     */
    private static Stats parse(String text, StringBuilder normalized) {
        Stats st = new Stats();
        String mode = "";
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                if (normalized != null) normalized.append('\n');
                continue;
            }
            if (line.startsWith("#")) {
                if (normalized != null) normalized.append(line).append('\n');
                continue;
            }
            if (line.startsWith(":")) {
                mode = line.substring(1).trim();
                if (normalized != null) normalized.append(line).append('\n');
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                st.bad++;
                sample(st, line);
                continue;
            }
            String name = line.substring(0, eq).trim();
            String value = sanitizeValue(line.substring(eq + 1));
            if (!isHex(value, 4)) {
                st.bad++;
                sample(st, line);
                continue;
            }

            boolean known;
            boolean needsAes = true;
            if (name.equals("generatorConstant")) {
                known = isKeyLength(value);
                st.generatorConstant = known;
            } else if (isOneOf(name, CONSTANTS)) {
                known = isKeyLength(value);
            } else {
                Matcher m = SLOT.matcher(name);
                Matcher cm = COMMON.matcher(name);
                Matcher nm = NFC_SECRET.matcher(name);
                if (m.matches()) {
                    int slot = Integer.parseInt(m.group(1), 16);
                    known = slot < 0x40 && isKeyLength(value);
                    if (known && m.group(2).equals("X")) st.slotX.add(hex2(slot));
                } else if (cm.matches()) {
                    known = isKeyLength(value);
                    if (known) st.common.add(Integer.parseInt(cm.group(1)));
                } else if (nm.matches()) {
                    known = value.length() >= 16 && value.length() % 2 == 0;
                } else if (isOneOf(name, PROTECTED)) {
                    st.ignoredProtected++;
                    known = isKeyLength(value);
                    needsAes = false;
                } else {
                    known = false;
                }
            }

            if (!known) {
                st.bad++;
                sample(st, line);
                continue;
            }
            st.valid++;

            if (normalized != null) {
                if (needsAes && !mode.equals("AES")) {
                    normalized.append(":AES\n");
                    mode = "AES";
                    st.injectedAesHeader = true;
                }
                normalized.append(name).append('=').append(value).append('\n');
            }
        }
        if (normalized != null && normalized.length() == 0) {
            normalized.append('\n');
        }
        return st;
    }

    private static void sample(Stats st, String line) {
        if (st.badSamples.size() < 3) {
            st.badSamples.add(line.length() > 40 ? line.substring(0, 40) + "…" : line);
        }
    }

    private static String sanitizeValue(String v) {
        String s = v.trim();
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash).trim();
        return s.replace(" ", "").replace("\t", "");
    }

    private static boolean isHex(String s, int minLen) {
        if (s.length() < minLen || s.length() % 2 != 0) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            boolean ok = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isKeyLength(String s) {
        return s.length() == 32 && isHex(s, 32);
    }

    private static boolean isOneOf(String name, String[] list) {
        for (String item : list) if (item.equals(name)) return true;
        return false;
    }

    private static String hex2(int v) {
        return String.format(java.util.Locale.US, "%02X", v);
    }

    // ---- 文件与字节 ----

    private static byte[] readAll(ContentResolver cr, Uri uri, int cap) {
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[64 * 1024];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > cap) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static String readText(File f) {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(f.length(), MAX_KEYS_BYTES));
            byte[] buf = new byte[16 * 1024];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_KEYS_BYTES) break;
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static void write(File f, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            out.write(data);
            out.flush();
            try {
                out.getFD().sync();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean replace(File tmp, File dst) {
        if (!tmp.exists()) return false;
        // Android 上 rename 是 POSIX rename，能直接原子覆盖已有的目标文件
        if (tmp.renameTo(dst)) return true;
        if (dst.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
        }
        if (tmp.renameTo(dst)) return true;
        // 某些存储卷 rename 会失败，退一步按字节拷
        try {
            write(dst, readAllBytes(tmp));
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] readAllBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(f.length(), 16));
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    private static long le32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static String msg(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
