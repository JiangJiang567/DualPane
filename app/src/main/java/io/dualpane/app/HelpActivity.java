package io.dualpane.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;

/**
 * 【0.1.210】内置说明书：直接读 APK 里的 assets/web/help.html。
 *
 * 不走 http://127.0.0.1 的原因：说明书要保证「服务没起来 / 没载游戏」也能打开，
 * 而且离线、零依赖。同一个文件浏览器侧也能通过 /help 打开，内容只有一份。
 */
public class HelpActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WebView wv = new WebView(this);
        wv.setBackgroundColor(Color.rgb(13, 16, 20));
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(false);
        // 只读文档：关掉缩放、文件访问之外的能力，避免顺手把这里变成第二个入口面
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(false);
        s.setDomStorageEnabled(false);
        wv.loadUrl("file:///android_asset/web/help.html");
        setContentView(wv);
    }
}
