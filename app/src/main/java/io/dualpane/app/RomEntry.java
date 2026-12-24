package io.dualpane.app;

/**
 * 库条目（任务 T0-1）。
 *
 * 关键约定：**身份靠 romId，不靠文件名，也不靠全路径**。
 *  - romId 优先用 CRC32（同内容不同文件名可判重）；
 *  - 大文件（>16MB，NDS/3DS）不算 CRC，用「大小 + 文件名哈希」兜底，扫描才不卡；
 *  - 位置用 path（有全盘权限时）或 uri（SAF）二选一，移动后能按相对路径重新对上。
 */
final class RomEntry {

    String romId;
    String system;       // SystemDef.id
    String name;
    long size;
    String path;         // 绝对路径；SAF 条目为 null
    String uri;          // SAF 文档 uri；本地条目为 null
    long mtime;          // 计算 CRC 的缓存键
    long lastPlayed;     // 0 = 没玩过
    boolean favorite;
    boolean missing;     // 上次扫描还在，这次没找到
    long titleId;        // 3DS .cia 解析出的 title id；0 = 没解析/不是 3DS
    int titleKind;       // 0 本体或未知、1 更新包、2 DLC、3 系统标题（见 RomStore.titleKind）

    String key() {
        return path != null ? "p:" + path : "u:" + uri;
    }

    SystemDef def() {
        return SystemDef.byId(system);
    }
}
