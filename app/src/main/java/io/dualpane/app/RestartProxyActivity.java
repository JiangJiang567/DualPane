package io.dualpane.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.TextView;

/**
 * 【0.1.239】「换渲染后端要重启 App」的落地垫片。
 *
 * 背景：GL 与 Vulkan 是两份 .so，同一进程只能装一份，切后端必须起新进程；
 * 而「自己 kill 自己 + 闹钟把自己拉回来」在 ColorOS 上必然被拦：
 * 自启动没开的应用，进程一死系统就把它的 alarm 一起删了（logcat 里那句
 * `OplusHansManager: onUidGone() ... is allowed boot start, do not remove its alarm`
 * 就是这个策略的痕迹），所以闹钟根本不会响。
 *
 * 办法：另起一个**独立子进程**的小 Activity 当垫片——
 * 它在屏幕上就是可见的前台窗口，于是由它来开 MainActivity 属于「前台应用启动 Activity」，
 * 不受后台启动限制；主进程自己按 120ms 后退出，旧 .so 随之消失，新进程装另一份 .so。
 *
 * 额外好处：垫片本身就是一句「正在重启…」，用户看到的是有交代的重启，而不是闪退到桌面。
 */
public class RestartProxyActivity extends Activity {

    private static final String EXTRA_MAIN_PID = "mainPid";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private long deadline;
    private int mainPid;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        mainPid = getIntent() != null ? getIntent().getIntExtra(EXTRA_MAIN_PID, 0) : 0;
        deadline = System.currentTimeMillis() + 4000L;

        TextView tv = new TextView(this);
        tv.setText("正在重启 DualPane…");
        tv.setTextColor(0xFFC9CDD4);
        tv.setTextSize(18f);
        tv.setGravity(Gravity.CENTER);
        tv.setBackgroundColor(0xFF10131A);
        setContentView(tv, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ui.post(waitMainGone);
    }

    private final Runnable waitMainGone = new Runnable() {
        @Override
        public void run() {
            boolean gone = mainPid <= 0 || !procAlive(mainPid);
            if (!gone && System.currentTimeMillis() < deadline) {
                ui.postDelayed(this, 50);
                return;
            }
            relaunch();
        }
    };

    private static boolean procAlive(int pid) {
        try {
            return new java.io.File("/proc/" + pid).exists();
        } catch (Throwable e) {
            return false;
        }
    }

    private void relaunch() {
        try {
            Intent it = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (it != null) {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivity(it);
            }
        } catch (Throwable e) {
            CrashLog.note("restart-proxy", e);
        }
        finish();
    }
}
