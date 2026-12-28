package io.dualpane.app;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 【0.1.319】远端主机遥控：服务线程收到 `/api/host/start` 后，把活交给前台 Activity 去做
 * —— 载 ROM、起副屏都得在主线程、还得有界面确认。
 *
 * 没有前台 Activity 就明说「主机端没打开界面」，不假装成功：宁可让远端看到一句真话，
 * 也不要它以为已经在推流、实际一片黑。
 */
final class HostCommand {
    static final String TAG = "DpHostCmd";
    private static volatile Hook hook;

    interface Hook {
        /** 由实现方自己切主线程；返回给远端的 JSON（成功带 padUrl，失败带 err）。 */
        String startHost(String romId);
    }

    private HostCommand() {}

    static void setHook(Hook h) {
        hook = h;
    }

    static void clearHook(Hook h) {
        if (hook == h) hook = null;
    }

    static String start(String romId) {
        Hook h = hook;
        if (h == null) {
            return "{\"ok\":false,\"err\":\"主机端没有打开 DualPane 界面，先让对端把 App 开到前台\"}";
        }
        final String[] res = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                res[0] = h.startHost(romId);
            } catch (Throwable e) {
                res[0] = "{\"ok\":false,\"err\":\"" + String.valueOf(e).replace('"', '\'') + "\"}";
            } finally {
                latch.countDown();
            }
        }, "dp-host-cmd");
        t.setDaemon(true);
        t.start();
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                return "{\"ok\":false,\"err\":\"等主机确认超时（30 秒）\"}";
            }
        } catch (InterruptedException ignored) {
        }
        return res[0] == null ? "{\"ok\":false,\"err\":\"主机没有返回结果\"}" : res[0];
    }
}
