package io.dualpane.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** 设置页「按键映射」：点一个 3DS 键 → 按一下键盘/手柄 → 绑定并落盘。 */
public class InputMappingActivity extends Activity {
    private InputMapping mapping;
    private LinearLayout rows;
    private TextView status;
    private String recording;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("按键映射");
        mapping = InputMapping.load(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(24, 26, 32));
        int pad = Math.round(getResources().getDisplayMetrics().density * 14);

        TextView head = new TextView(this);
        head.setText("按键映射（键盘 / 手柄 → 3DS）");
        head.setTextColor(Color.WHITE);
        head.setTextSize(17);
        head.setPadding(pad, pad, pad, pad / 2);
        root.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        status = new TextView(this);
        status.setTextColor(Color.rgb(150, 210, 255));
        status.setTextSize(12);
        status.setPadding(pad, 0, pad, pad / 2);
        root.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(pad, 0, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(rows, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(0, 0, 1f));

        Button reset = new Button(this);
        reset.setText("恢复默认映射");
        reset.setOnClickListener(v -> {
            mapping.reset(this);
            refreshRows();
            Toast.makeText(this, "已恢复默认键位", Toast.LENGTH_SHORT).show();
        });
        root.addView(reset, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        refreshRows();
    }

    private void refreshRows() {
        rows.removeAllViews();
        status.setText(recording == null
                ? "点一个按键进入录制，然后按一下键盘 / 手柄。录制时返回键用于取消。"
                : "正在录制「" + recording + "」… 请按一下物理键（按返回键取消）");
        for (int i = 0; i < InputMapping.NAMES.length; i++) {
            final String name = InputMapping.NAMES[i];
            Button b = new Button(this);
            b.setText(name + "  →  " + mapping.boundKeys(name));
            b.setTextSize(13);
            b.setBackgroundColor(recording != null && recording.equals(name)
                    ? Color.rgb(50, 110, 170) : Color.rgb(48, 52, 60));
            b.setTextColor(Color.WHITE);
            b.setOnClickListener(v -> {
                recording = name;
                refreshRows();
            });
            rows.addView(b, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (recording != null && ev.getAction() == KeyEvent.ACTION_DOWN
                && ev.getRepeatCount() == 0) {
            int code = ev.getKeyCode();
            if (code == KeyEvent.KEYCODE_BACK) {
                recording = null;
                refreshRows();
                return true; // 录制时返回键只用于取消，不退出页面
            }
            mapping.bind(recording, code);
            mapping.save(this);
            String msg = recording + " → "
                    + KeyEvent.keyCodeToString(code).replace("KEYCODE_", "");
            recording = null;
            refreshRows();
            Toast.makeText(this, "已绑定：" + msg, Toast.LENGTH_SHORT).show();
            return true;
        }
        return super.dispatchKeyEvent(ev);
    }
}
