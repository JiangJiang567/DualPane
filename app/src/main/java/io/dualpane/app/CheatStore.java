package io.dualpane.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 0.1.114：一条金手指。
 *
 * 两边内核的代码格式不同，这里只存文本，具体怎么解释交给内核：
 *  - NDS（melonDS AREngine）：ARDS 格式，一行两段 8 位十六进制，`#` 后是注释；
 *  - 3DS（azahar CheatEngine）：Gateway 格式，同样是 8+8，但指令集不同（D3/D6/D7/D8…）。
 * 所以「粘贴什么代码」由用户按机种决定，UI 只给格式提示。
 */
final class CheatEntry {
    String name = "";
    String code = "";
    boolean enabled = true;
    /**
     * 【0.1.267】来源：`nds/BKEE.txt` / `nds/usrcheat.dat` / `3ds/00040000000AFD00.txt`，
     * 手动粘贴的条目为 null。有了它，面板才能按来源分组，也才能在用户换库之后判断
     * 「这条是文件来的（可以跟着文件更新）还是我自己写的（别动）」。
     */
    String source = null;

    CheatEntry() {
    }

    CheatEntry(String name, String code, boolean enabled) {
        this.name = name;
        this.code = code;
        this.enabled = enabled;
    }

    /// 代码里有效行（去掉空行/注释），用于判空与展示
    int lineCount() {
        int n = 0;
        for (String line : code.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#") && !t.startsWith("//")) n++;
        }
        return n;
    }

    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("code", code);
            o.put("enabled", enabled);
            if (source != null && !source.isEmpty()) o.put("src", source);
        } catch (Exception ignored) {
        }
        return o;
    }

    static CheatEntry fromJson(JSONObject o) {
        CheatEntry e = new CheatEntry();
        e.name = o.optString("name", "");
        e.code = o.optString("code", "");
        e.enabled = o.optBoolean("enabled", true);
        e.source = o.optString("src", null);
        return e;
    }
}

/**
 * 金手指的落盘与下发。
 *
 * 存放位置：`<存档目录>/cheats/<romKey>.json`（我们自己的库），
 * 3DS 还要额外生成 `<存档目录>/cheats/<TITLEID>.txt`（内核只认这个路径）。
 * NDS 不需要中间文件：直接把启用项通过 JNI 塞进 AREngine。
 */
final class CheatStore {

    private CheatStore() {
    }

    static File dirOf(File saveDir) {
        File dir = new File(saveDir, "cheats");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    static List<CheatEntry> load(File dir, String key) {
        List<CheatEntry> list = new ArrayList<>();
        if (key == null || key.isEmpty()) return list;
        File f = new File(dir, key + ".json");
        if (!f.isFile()) return list;
        try {
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONArray arr = new JSONArray(text);
            for (int i = 0; i < arr.length(); i++) {
                list.add(CheatEntry.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignored) {
            // 文件坏了就当没有，不能因为一条金手指把游戏拖挂
        }
        return list;
    }

    static void save(File dir, String key, List<CheatEntry> list) {
        if (key == null || key.isEmpty()) return;
        JSONArray arr = new JSONArray();
        for (CheatEntry e : list) arr.put(e.toJson());
        File f = new File(dir, key + ".json");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /**
     * 生成 3DS 内核认识的 Gateway 文本。只写启用项 —— 内核会把文件里出现的每条都当独立 cheat，
     * 启用靠 `*citra_enabled` 标记；我们直接只输出启用的，省得两边状态不一致。
     */
    static String toGatewayText(List<CheatEntry> list) {
        StringBuilder sb = new StringBuilder();
        for (CheatEntry e : list) {
            if (!e.enabled) continue;
            String name = e.name == null || e.name.trim().isEmpty() ? "cheat" : e.name.trim();
            // 名字里的方括号会破坏 [name] 解析，换成全角
            name = name.replace('[', '（').replace(']', '）');
            sb.append('[').append(name).append("]\n");
            sb.append("*citra_enabled\n");
            boolean any = false;
            for (String line : e.code.split("\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("*") || t.startsWith("#") || t.startsWith("[")) continue;
                sb.append(t).append('\n');
                any = true;
            }
            if (any) sb.append('\n');
        }
        return sb.toString();
    }
}
