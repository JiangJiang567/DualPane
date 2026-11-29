package io.dualpane.app;

import android.app.Application;

/**
 * 只为尽早装崩溃记录器：Application.onCreate 比任何 Activity 都早，
 * 这样 MainActivity 静态初始化之后的崩溃都能落盘。
 */
public class DualPaneApp extends Application {

    private static android.content.Context appContext;

    public static android.content.Context context() {
        return appContext;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        appContext = getApplicationContext();
        RemoteProfile.load(this);   // 副屏独立布局在进程启动时就加载
        InputPolicy.load(this);     // 输入分工与去重写在进程启动时就加载
        CrashLog.install(this);
    }
}
