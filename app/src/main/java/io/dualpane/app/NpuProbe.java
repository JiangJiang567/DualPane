package io.dualpane.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * M1 的 LiteRT NPU 可达性探测（全反射，编译期不依赖 litert/Environment 类）。
 *
 * 背景（来自 play-services-litert-17.0.0.aar 的反编译事实）：
 * - GMS AAR 只提供桩：com.google.android.gms.litert.LiteRt.initialize(Context) 返回
 *   Task&lt;com.google.ai.edge.litert.Environment&gt;。
 * - Environment / LiteRtInitializationOptions 类**不随 APK 打包**，由 Play services
 *   （PODAI）运行时下发。这正是报告 §3.3 说的「有 GMS 也不保证可用」。
 *
 * 因此这里做两件事，全部如实记录、不假设可用：
 *   1) Play services 版本 / LiteRt 类是否存在（GMS 是否完整）
 *   2) 反射调用 initialize，等待完成，记录：成功 / 超时 / 异常与错误码；
 *      成功后 dump Environment 的类与方法，判断能否枚举 accelerator（NPU）。
 *
 * 注意：探测只到「Environment 能否初始化 + 有哪些方法」。真正「能否把 FSRCNN 完整委托
 * 到 Hexagon NPU、委托后是否比 CPU 快」需要 tflite 模型 + 推理计时，属 M1.1
 * （本机无 TensorFlow 无法把 .pb 转 .tflite，故本版不含），报告中如实标注。
 */
final class NpuProbe {
    private static final String TAG = "NpuProbe";

    static final class Result {
        final StringBuilder log = new StringBuilder();
        boolean gmsPresent;
        boolean litertClassPresent;
        boolean initSucceeded;
        boolean npuHint;      // Environment 方法/字段里出现 npu/accelerator 迹象

        void line(String s) { log.append(s).append('\n'); Log.i(TAG, s); }
        @Override public String toString() { return log.toString(); }
    }

    static Result probe(Context ctx) {
        Result r = new Result();
        r.line("=== LiteRT NPU 可达性探测（M1 / play-services-litert 17.0.0）===");

        // 1) Play services 是否安装、版本
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo("com.google.android.gms", 0);
            r.gmsPresent = true;
            r.line("GMS: 已安装, versionName=" + pi.versionName + ", versionCode=" + pi.versionCode);
        } catch (PackageManager.NameNotFoundException e) {
            r.line("GMS: 未安装 —— NPU delegate 必经 Play services 下发，判定不可用");
            return r;
        }

        // 2) LiteRt 桩类是否存在（编译期我们通过反射，运行期看 GMS/APK 是否提供）
        Class<?> litertCls = null;
        try {
            litertCls = Class.forName("com.google.android.gms.litert.LiteRt");
            r.litertClassPresent = true;
            r.line("LiteRt 桩类: 存在 (" + litertCls.getName() + ")");
        } catch (Throwable t) {
            r.line("LiteRt 桩类: 不存在 —— " + t);
            return r;
        }

        // 3) 反射调用 LiteRt.initialize(Context) → Task<Environment>
        Object task;
        try {
            Method init = litertCls.getMethod("initialize", Context.class);
            task = init.invoke(null, ctx);
            r.line("initialize(ctx) 调用: 成功, 返回 " + (task == null ? "null" : task.getClass().getName()));
        } catch (Throwable t) {
            r.line("initialize(ctx) 调用失败: " + rootCause(t));
            return r;
        }
        if (task == null) { r.line("initialize 返回 null —— 异常"); return r; }

        // 4) 等待 Task 完成。Task 是 GMS 的 com.google.android.gms.tasks.Task，
        //    用反射拿 addOnSuccessListener/addOnFailureListener + CountDownLatch。
        final AtomicReference<Object> envRef = new AtomicReference<>();
        final AtomicReference<Throwable> errRef = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            // task.addOnSuccessListener(OnSuccessListener) —— 参数是接口，找只有一个参数的重载
            Method addSuccess = findSingleArg(task.getClass(), "addOnSuccessListener");
            Method addFailure = findSingleArg(task.getClass(), "addOnFailureListener");
            if (addSuccess == null || addFailure == null) {
                r.line("Task 接口未找到 addOnSuccessListener/addOnFailureListener —— 无法等待初始化");
                dumpTaskClass(task, r);
                return r;
            }
            Object successListener = java.lang.reflect.Proxy.newProxyInstance(
                    ctx.getClassLoader(), new Class<?>[]{addSuccess.getParameterTypes()[0]},
                    (proxy, method, args) -> {
                        if ("onSuccess".equals(method.getName())) { envRef.set(args[0]); latch.countDown(); }
                        return null;
                    });
            Object failureListener = java.lang.reflect.Proxy.newProxyInstance(
                    ctx.getClassLoader(), new Class<?>[]{addFailure.getParameterTypes()[0]},
                    (proxy, method, args) -> {
                        if ("onFailure".equals(method.getName())) { errRef.set((Throwable) args[0]); latch.countDown(); }
                        return null;
                    });
            addSuccess.invoke(task, successListener);
            addFailure.invoke(task, failureListener);
            boolean done = latch.await(20, TimeUnit.SECONDS);
            if (!done) {
                r.line("initialize 超时（20s 未完成）—— Play services 可能未下发 litert 模块");
                return r;
            }
        } catch (Throwable t) {
            r.line("等待 Task 失败: " + rootCause(t));
            return r;
        }

        if (errRef.get() != null) {
            r.initSucceeded = false;
            r.line("initialize 失败: " + rootCause(errRef.get()));
            r.line("→ 典型原因：Play services 版本过低 / LitertRuntime 模块未下发 / 芯片不在支持清单");
            return r;
        }
        Object env = envRef.get();
        if (env == null) {
            r.line("initialize 成功回调返回 null —— 异常");
            return r;
        }
        r.initSucceeded = true;
        r.line("initialize 成功: Environment = " + env.getClass().getName());

        // 5) dump Environment 方法与字段，找 accelerator / NPU 迹象
        try {
            Class<?> ec = env.getClass();
            List<String> hits = new ArrayList<>();
            for (Method m : ec.getMethods()) {
                String sig = m.getName();
                if (sig.toLowerCase().contains("accel") || sig.toLowerCase().contains("npu")
                        || sig.toLowerCase().contains("delegate")) {
                    hits.add("method " + sig + Arrays.toString(m.getParameterTypes()));
                }
            }
            for (Field f : ec.getFields()) {
                String sig = f.getName();
                if (sig.toLowerCase().contains("accel") || sig.toLowerCase().contains("npu")
                        || sig.toLowerCase().contains("gpu") || sig.toLowerCase().contains("cpu")) {
                    try { hits.add("field " + sig + "=" + f.get(null)); } catch (Throwable ignore) {}
                }
            }
            r.npuHint = !hits.isEmpty();
            if (r.npuHint) {
                r.line("Environment 里发现 accelerator 相关 API（说明 delegate 机制可用，是否含 NPU 需下一步委托验证）:");
                for (String h : hits) r.line("  " + h);
            } else {
                r.line("Environment 未暴露 accelerator/NPU 方法（可能需通过 CompiledModel 选项指定，见 M1.1）");
            }
            // 顺带列出全部 public 方法，便于现场判断 API 形态
            r.line("Environment public 方法清单:");
            for (Method m : ec.getMethods()) r.line("  " + m.getName() + Arrays.toString(m.getParameterTypes()));
        } catch (Throwable t) {
            r.line("dump Environment 失败: " + rootCause(t));
        }

        r.line("=== 结论 ===");
        r.line("Environment 初始化: " + (r.initSucceeded ? "成功" : "失败"));
        r.line("NPU delegate 委托验证: 未含（需 tflite 模型，M1.1）");
        r.line("注：本机旧调研已证 FSRCNN/ESPCN 在 256×192 画质≈bicubic，即使 NPU 可用收益也可能接近 0。");
        return r;
    }

    /** 找名为 name、恰好一个参数的公开方法（OnSuccessListener/OnFailureListener 接口）。 */
    private static Method findSingleArg(Class<?> cls, String name) {
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 1) return m;
        }
        return null;
    }

    private static void dumpTaskClass(Object task, Result r) {
        try {
            for (Method m : task.getClass().getMethods()) r.line("  Task method: " + m.getName());
        } catch (Throwable ignore) {}
    }

    private static String rootCause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null) c = c.getCause();
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }
}
