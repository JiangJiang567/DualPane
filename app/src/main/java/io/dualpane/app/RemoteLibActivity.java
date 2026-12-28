package io.dualpane.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 【0.1.319】对等双机：看另一台装了什么。
 *
 * 这里刻意做成独立页，不往主游戏库里混条目 —— 主库牵扯运行路线、DLC 过滤、去重一堆逻辑，
 * 混进去以后「这条到底在本机还是对方机」会天天被问。独立页只有两个动作：拉到本机、或让对方当主机。
 */
public class RemoteLibActivity extends Activity {

    static final String EXTRA_IP = "peerIp";
    static final String EXTRA_PORT = "peerPort";
    static final String EXTRA_NAME = "peerName";

    private ClientActivity.Peer peer;
    private String myId;
    private final List<PeerRemote.Rom> roms = new ArrayList<>();
    private TextView head;
    private BaseAdapter adapter;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        peer = new ClientActivity.Peer();
        peer.ip = getIntent().getStringExtra(EXTRA_IP);
        peer.port = getIntent().getIntExtra(EXTRA_PORT, MjpegServer.PORT);
        peer.name = getIntent().getStringExtra(EXTRA_NAME);
        myId = PeerId.get(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        head = new TextView(this);
        head.setTextSize(15f);
        head.setText("正在读 " + (peer.name == null ? "另一台" : peer.name) + " 的库…");
        root.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ListView lv = new ListView(this);
        adapter = new BaseAdapter() {
            public int getCount() { return roms.size(); }
            public Object getItem(int i) { return roms.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View v, ViewGroup parent) {
                LinearLayout row = new LinearLayout(RemoteLibActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(pad / 2, pad / 2, pad / 2, pad / 2);
                TextView t1 = new TextView(RemoteLibActivity.this);
                t1.setTextSize(16f);
                t1.setText(roms.get(i).name);
                TextView t2 = new TextView(RemoteLibActivity.this);
                t2.setTextSize(12f);
                t2.setText(roms.get(i).sys.toUpperCase(Locale.ROOT) + " · " + mb(roms.get(i).size)
                        + (roms.get(i).runnable ? "" : " · 需在主机上装"));
                row.addView(t1);
                row.addView(t2);
                return row;
            }
        };
        lv.setAdapter(adapter);
        lv.setOnItemClickListener((AdapterView<?> av, View v, int i, long id) -> pick(roms.get(i)));
        root.addView(lv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        load();
    }

    private static String mb(long bytes) {
        if (bytes <= 0) return "大小未知";
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1fGB", bytes / (1024.0 * 1024 * 1024));
        }
        return ((bytes + 1048575) / 1048576) + "MB";
    }

    private void ui(Runnable r) {
        runOnUiThread(r);
    }

    private void load() {
        final String who = peer.name == null ? "另一台" : peer.name;
        new Thread(() -> {
            try {
                JSONObject o = PeerRemote.romsJson(peer, myId);
                if (o.optBoolean("needPair")) {
                    ui(() -> askCode(o.optString("name", who)));
                    return;
                }
                if (!o.optBoolean("ok", false)) {
                    ui(() -> fail(o.optString("err", "对端拒绝了请求")));
                    return;
                }
                final List<PeerRemote.Rom> list = PeerRemote.parseRoms(o);
                ui(() -> show(list));
            } catch (Throwable e) {
                ui(() -> fail(String.valueOf(e)));
            }
        }, "dp-peer-lib").start();
    }

    private void fail(String why) {
        head.setText("读不到 " + (peer.name == null ? "另一台" : peer.name) + " 的库：" + why);
    }

    private void show(List<PeerRemote.Rom> list) {
        roms.clear();
        roms.addAll(list);
        adapter.notifyDataSetChanged();
        head.setText(list.isEmpty()
                ? (peer.name == null ? "另一台" : peer.name) + " 的库是空的"
                : (peer.name == null ? "另一台" : peer.name) + " 上有 " + list.size()
                        + " 个 ROM · 点一条选怎么办");
    }

    /** 未配对：输入对方设置页上的 4 位码。 */
    private void askCode(String who) {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("4 位数字");
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(this)
                .setTitle("先配个对")
                .setMessage("在「" + who + "」的 DualPane 设置页里，能看到这台的配对码（4 位数字），填进来即可。"
                        + "只输一次，之后这对方就在白名单里。")
                .setView(input)
                .setPositiveButton("配对", (d, w) -> {
                    final String code = input.getText().toString().trim();
                    if (code.isEmpty()) {
                        Toast.makeText(this, "码不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    new Thread(() -> {
                        try {
                            boolean ok = PeerRemote.pair(peer, myId, code);
                            ui(() -> {
                                if (ok) {
                                    Toast.makeText(this, "配对成功", Toast.LENGTH_SHORT).show();
                                    load();
                                } else {
                                    Toast.makeText(this, "配对码不对，再核对一下", Toast.LENGTH_LONG).show();
                                    askCode(who);
                                }
                            });
                        } catch (Throwable e) {
                            ui(() -> Toast.makeText(this, "配对失败：" + e, Toast.LENGTH_LONG).show());
                        }
                    }, "dp-peer-pair").start();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pick(final PeerRemote.Rom r) {
        new AlertDialog.Builder(this)
                .setTitle(r.name)
                .setMessage("在「" + (peer.name == null ? "另一台" : peer.name) + "」上，" + mb(r.size)
                        + "。\n\n拉到本机：原样搬一份进本机库，之后本机自己跑。\n"
                        + "让对方当主机：那边开始跑，这台只当副屏。")
                .setPositiveButton("拉到本机", (d, w) -> confirmDownload(r))
                .setNeutralButton("让对方当主机", (d, w) -> startOnPeer(r))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 大文件先算个预估：让用户自己判断值不值，而不是闷头传十分钟。 */
    private void confirmDownload(final PeerRemote.Rom r) {
        String guess = mb(r.size);
        long sec = r.size > 0 ? Math.round(r.size / (5.0 * 1024 * 1024)) : 0;
        String eta = sec > 0
                ? ("按 2.4G Wi-Fi 估摸着 " + (sec < 60 ? sec + " 秒" : (sec / 60 + 1) + " 分钟") + "，5G 会快得多")
                : "网速好几分钟内能完";
        new AlertDialog.Builder(this)
                .setTitle("拉到本机")
                .setMessage(r.name + "\n" + guess + "\n\n" + eta + "。传完自动进本机库，可删。")
                .setPositiveButton("开始", (d, w) -> doDownload(r))
                .setNegativeButton("算了", null)
                .show();
    }

    private void doDownload(final PeerRemote.Rom r) {
        final boolean[] cancel = {false};
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("正在拉取")
                .setMessage("准备中…")
                .setNegativeButton("取消", (d, w) -> cancel[0] = true)
                .setCancelable(false)
                .create();
        dlg.show();
        new Thread(() -> {
            try {
                File f = PeerRemote.download(peer, myId, r, (got, total, eta) ->
                        ui(() -> {
                            if (dlg.isShowing()) dlg.setMessage(eta);
                        }), () -> cancel[0]);
                ui(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    Toast.makeText(this, "已拉过来：" + f.getName() + "（已进本机库）",
                            Toast.LENGTH_LONG).show();
                });
            } catch (Throwable e) {
                ui(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    Toast.makeText(this, "拉取失败：" + e, Toast.LENGTH_LONG).show();
                });
            }
        }, "dp-peer-dl").start();
    }

    private void startOnPeer(final PeerRemote.Rom r) {
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("让对方当主机")
                .setMessage("正在请「" + (peer.name == null ? "另一台" : peer.name) + "」载入 " + r.name
                        + "…\n对方会弹窗确认，点「允许」才开始。")
                .setNegativeButton("取消", null)
                .create();
        dlg.show();
        new Thread(() -> {
            try {
                JSONObject o = PeerRemote.hostStart(peer, myId, r.id);
                final String err = o.optString("err", "");
                final boolean ok = o.optBoolean("ok", false);
                ui(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    if (!ok) {
                        Toast.makeText(this, "对方没开始：" + (err.isEmpty() ? "未知原因" : err),
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (peer.ip != null && !peer.ip.isEmpty()) {
                        String host = peer.ip + ":" + peer.port;
                        PadClientActivity.save(this, host, PadClientActivity.slot(this));
                        Intent it = new Intent(this, PadClientActivity.class);
                        it.putExtra(PadClientActivity.EXTRA_HOST, host);
                        it.putExtra(PadClientActivity.EXTRA_SLOT, PadClientActivity.slot(this));
                        startActivity(it);
                        finish();
                    } else {
                        Toast.makeText(this, "对方已开始，但在扫描结果里没有它的 IP，回去重扫一次",
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable e) {
                ui(() -> {
                    if (dlg.isShowing()) dlg.dismiss();
                    Toast.makeText(this, "请求失败：" + e, Toast.LENGTH_LONG).show();
                });
            }
        }, "dp-peer-host").start();
    }
}
