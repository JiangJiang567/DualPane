package io.dualpane.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.List;

/**
 * ROM 的存放与选择记录：
 * - 单个 ROM 用 SAF 选文件，Uri 持久化；
 * - 也可以选一个目录，下次启动直接列出目录里的 .nds/.dsi 让用户挑。
 * 一切都走 SAF，不需要存储权限，也不用把 ROM 拷进应用目录。
 */
final class RomStore {

    private static final String PREFS = "dualpane_rom";
    private static final String KEY_ROM = "rom_uri";
    private static final String KEY_TREE = "tree_uri";
    private static final String KEY_NAME = "rom_name";

    private RomStore() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void saveRom(Context context, Uri uri, String name) {
        prefs(context).edit().putString(KEY_ROM, uri.toString()).putString(KEY_NAME, name).apply();
    }

    static Uri rom(Context context) {
        String value = prefs(context).getString(KEY_ROM, null);
        return value == null ? null : Uri.parse(value);
    }

    static String romName(Context context) {
        return prefs(context).getString(KEY_NAME, "");
    }

    static void saveTree(Context context, Uri uri) {
        prefs(context).edit().putString(KEY_TREE, uri.toString()).apply();
    }

    static Uri tree(Context context) {
        String value = prefs(context).getString(KEY_TREE, null);
        return value == null ? null : Uri.parse(value);
    }

    /** 3DS 系 ROM 后缀判断（放在这里是为了「列目录」时不触发原生库加载）。 */
    static boolean is3dsName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase();
        return lower.endsWith(".3ds") || lower.endsWith(".cci") || lower.endsWith(".cxi")
                || lower.endsWith(".app") || lower.endsWith(".cia") || lower.endsWith(".3dsx");
    }

    static final class Entry {
        final Uri uri;
        final String name;
        final long size;
        Entry(Uri uri, String name, long size) { this.uri = uri; this.name = name; this.size = size; }
    }

    /** 列出用户选定目录下可直接运行的 ROM（不进子目录，先做一层）。 */
    static List<Entry> listRoms(Context context, Uri treeUri) {
        List<Entry> out = new ArrayList<>();
        if (treeUri == null) return out;
        String docId;
        try {
            docId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (Exception e) {
            return out;
        }
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        ContentResolver cr = context.getContentResolver();
        try (Cursor c = cr.query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (c == null) return out;
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                long size = c.isNull(2) ? 0 : c.getLong(2);
                if (name == null) continue;
                String lower = name.toLowerCase();
                if (!lower.endsWith(".nds") && !lower.endsWith(".dsi")
                        && !is3dsName(lower)) continue;
                out.add(new Entry(DocumentsContract.buildDocumentUriUsingTree(treeUri, id), name, size));
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}
