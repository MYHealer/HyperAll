package dev.hyperall.hook;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import java.lang.reflect.Method;

import dev.hyperall.FileLog;
import io.github.libxposed.api.XposedInterface;

/**
 * CommonScope (天鑫同屏器) 进程 hook
 *
 * 用 LSPosed hook CommonScope app 的 ActivityBSDMain，
 * 当它被 MiLink 的"投屏"请求启动时，自动触发 NSP 投屏。
 *
 * 利用了 CommonScope app 已加载的 libnsp.so native 库，
 * 用户不需要手动操作 app。
 */
public class CommonScopeHook {

    private static final String TAG = "HyperAll.CommonScope";

    public static final String ACTION_START_CAST = "hyperall.cast.START";
    public static final String EXTRA_DONGLE_IP = "dongle_ip";

    private static volatile boolean sInstalled = false;

    /**
     * 在 CommonScope 进程安装 hook
     */
    public static void install(XposedInterface iface, ClassLoader classLoader) {
        if (sInstalled) {
            FileLog.d(TAG, "install: already installed");
            return;
        }
        sInstalled = true;

        try {
            hookActivityAutoCast(iface, classLoader);
            FileLog.i(TAG, "CommonScope hooks installed");
        } catch (Throwable t) {
            FileLog.e(TAG, "install failed", t);
        }
    }

    /**
     * Hook ActivityBSDMain.onCreate
     * 检测 hyperall_auto_cast 标志，自动触发投屏
     */
    private static void hookActivityAutoCast(XposedInterface iface, ClassLoader classLoader) {
        try {
            Class<?> activityClass = classLoader.loadClass(
                    "com.mirroring.suit.activity.ActivityBSDMain");

            Method onCreateMethod = activityClass.getDeclaredMethod("onCreate", Bundle.class);

            iface.hook(onCreateMethod)
                    .setId("hyperall_commonscope_autocast")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();

                        Object thisObj = chain.getThisObject();
                        if (thisObj instanceof Activity) {
                            Activity act = (Activity) thisObj;
                            Intent intent = act.getIntent();
                            if (intent != null && intent.getBooleanExtra("hyperall_auto_cast", false)) {
                                String dongleIp = intent.getStringExtra(EXTRA_DONGLE_IP);
                                FileLog.i(TAG, "Auto cast detected, dongle=" + dongleIp);

                                // 延迟 2 秒等 UI 加载，然后触发投屏
                                act.getWindow().getDecorView().postDelayed(() -> {
                                    triggerCast(act);
                                }, 2000);
                            }
                        }
                        return result;
                    });

            FileLog.i(TAG, "ActivityBSDMain.onCreate hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Activity hook failed", t);
        }
    }

    /**
     * 触发投屏 — 反射调用 ActivityBSDMain 的投屏方法
     * 优先 o0() (toggle), 其次 requestProjection 流程
     */
    private static void triggerCast(Activity activity) {
        try {
            // 方法1: o0() — 开始投屏按钮的点击处理
            try {
                Method o0 = activity.getClass().getDeclaredMethod("o0");
                o0.setAccessible(true);
                o0.invoke(activity);
                FileLog.i(TAG, "Triggered o0() cast");
                return;
            } catch (NoSuchMethodException e) {
                FileLog.d(TAG, "o0() not found");
            }

            // 方法2: e0() — requestProjection
            try {
                Method e0 = activity.getClass().getDeclaredMethod("e0");
                e0.setAccessible(true);
                e0.invoke(activity);
                FileLog.i(TAG, "Triggered e0() requestProjection");
                return;
            } catch (NoSuchMethodException e) {
                FileLog.d(TAG, "e0() not found");
            }

            // 方法3: 直接启动 MainService
            try {
                Class<?> serviceClass = activity.getClass().getClassLoader()
                        .loadClass("com.mirroring.suit.activity.MainService");
                Intent si = new Intent(activity, serviceClass);
                activity.startService(si);
                FileLog.i(TAG, "Started MainService directly");
            } catch (Throwable t) {
                FileLog.e(TAG, "MainService start failed", t);
            }
        } catch (Throwable t) {
            FileLog.e(TAG, "triggerCast failed", t);
        }
    }
}