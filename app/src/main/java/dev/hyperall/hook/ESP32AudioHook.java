package dev.hyperall.hook;

import android.media.projection.MediaProjection;
import android.util.Log;

import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import dev.hyperall.FileLog;
import dev.hyperall.model.ESP32DeviceConfig;
import io.github.libxposed.api.XposedInterface;

/**
 * ESP32 音频控制器
 * 拦截 MiPlay 音频推送，改为标准 DLNA 命令发送到 ESP32
 *
 * MiPlay 使用私有 Lyra 协议，ESP32 只支持标准 DLNA。
 * 需要在两层拦截:
 *   1. AudioServiceControl.f()/.J() - 音乐来源切换 (play/stop)
 *   2. g.circulateService() - 音频推送 (drag-to-cast)
 */
public class ESP32AudioHook {

    private static final String TAG = "HyperAll.Audio";

    private static volatile String sRealIp = null;
    private static volatile int sRealPort = 8080;
    private static volatile boolean sEsp32Playing = false;
    private static volatile boolean sEsp32Stopped = false;
    /** 流断开时的 UI 重置回调（由 VM.k hook 设置） */
    private static volatile Runnable sStreamDisconnectCb = null;
    /** 健康检测线程 */
    private static volatile Thread sHealthMonitorThread = null;

    /** 由 SSDP 发现回调更新真实 IP */
    public static void updateRealIp(String ip, int port) {
        sRealIp = ip;
        sRealPort = port;
        FileLog.i(TAG, "Real IP updated: " + ip + ":" + port);
    }

    /**
     * 启动 ESP32 健康检测线程
     * 每 5 秒 TCP 探测一次设备，连续 2 次失败 → 自动断开并重置 UI
     *
     * 场景: ESP32 断电/断网后，HTTP 客户端永远不会连接，
     *       sOnAllClientsDisconnected 不会触发，需要主动检测
     */
    private static void startHealthMonitor(ESP32DeviceConfig config) {
        stopHealthMonitor();
        Thread t = new Thread(() -> {
            int failCount = 0;
            // 初始连接宽限: 给 ESP32 最多 15 秒建立首次 HTTP 连接
            for (int i = 0; i < 3 && sEsp32Playing; i++) {
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                if (!sEsp32Playing) return;
                // 检查是否有 HTTP 客户端已连接（AudioStreamService 的客户端 = ESP32 已开始拉流）
                if (AudioStreamService.hasClients()) {
                    FileLog.i(TAG, "Health: ESP32 connected via HTTP, monitor idle");
                    failCount = 0;
                    break;
                }
                // 没有客户端，尝试 TCP 探测 DLNA 端口
                if (!tcpProbe(sRealIp != null ? sRealIp : config.ip, sRealPort, 3000)) {
                    failCount++;
                    FileLog.w(TAG, "Health: probe fail " + failCount + "/2");
                } else {
                    failCount = 0; // 设备可达但还没拉流，重置计数
                }
                if (failCount >= 2) {
                    FileLog.e(TAG, "Health: ESP32 unreachable, auto-disconnecting");
                    triggerAutoDisconnect();
                    return;
                }
            }

            // 持续监控: 设备已连接后，每 5 秒检测一次
            while (sEsp32Playing) {
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                if (!sEsp32Playing) return;

                String ip = sRealIp != null ? sRealIp : config.ip;
                if (!tcpProbe(ip, sRealPort, 3000)) {
                    failCount++;
                    FileLog.w(TAG, "Health: probe fail " + failCount + "/2");
                } else {
                    failCount = 0;
                }
                if (failCount >= 2) {
                    FileLog.e(TAG, "Health: ESP32 lost, auto-disconnecting");
                    triggerAutoDisconnect();
                    return;
                }
            }
        }, "esp32-health");
        t.setDaemon(true);
        sHealthMonitorThread = t;
        t.start();
        FileLog.i(TAG, "Health monitor started");
    }

    /** 停止健康检测 */
    private static void stopHealthMonitor() {
        Thread t = sHealthMonitorThread;
        if (t != null && t.isAlive()) {
            t.interrupt();
        }
        sHealthMonitorThread = null;
    }

    /** TCP 探测: 尝试连接目标端口 */
    private static boolean tcpProbe(String ip, int port, int timeoutMs) {
        if (ip == null) return false;
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 自动断开: 停止音频流 + 重置 UI 到 DISCONNECTED */
    private static void triggerAutoDisconnect() {
        sEsp32Playing = false;
        sEsp32Stopped = true;
        stopHealthMonitor();
        AudioStreamService.stop();
        // 优先用 sStreamDisconnectCb（包含 VM.f(cdi, 0) UI 重置）
        Runnable cb = sStreamDisconnectCb;
        if (cb != null) {
            sStreamDisconnectCb = null;
            cb.run();
        } else {
            // fallback: 直接暂停媒体
            pauseMediaApp();
        }
    }

    /** 暂停当前媒体播放，避免 REMOTE_SUBMIX 停止后扬声器突然大声播放 */
    private static void pauseMediaApp() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object currentApp = atClass.getMethod("currentApplication").invoke(null);
            if (currentApp instanceof android.app.Application) {
                android.content.Context ctx = ((android.app.Application) currentApp);
                android.media.AudioManager am = (android.media.AudioManager)
                        ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
                if (am != null) {
                    long now = android.os.SystemClock.uptimeMillis();
                    android.view.KeyEvent down = new android.view.KeyEvent(now, now,
                            android.view.KeyEvent.ACTION_DOWN,
                            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0);
                    android.view.KeyEvent up = new android.view.KeyEvent(now, now,
                            android.view.KeyEvent.ACTION_UP,
                            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0);
                    am.dispatchMediaKeyEvent(down);
                    am.dispatchMediaKeyEvent(up);
                    Log.i(TAG, "Media PAUSE dispatched");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "pauseMediaApp failed: " + t.getMessage());
        }
    }

    private static String getDeviceId(Object cdi, Class<?> cdiClass) {
        try {
            return (String) cdiClass.getField("id").get(cdi);
        } catch (NoSuchFieldException e) {
            try {
                java.lang.reflect.Field f = cdiClass.getDeclaredField("f11877id");
                f.setAccessible(true);
                return (String) f.get(cdi);
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Hook MPACirculateDetailViewModel.k() (castAudio) 和 c0() (stopAudioCasting)
     * 这是从 UI 到 AudioServiceControl 的入口点
     * 添加诊断 hook 来追踪为什么 AudioServiceControl hook 没触发
     */
    public static void installViewModelHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        Log.i(TAG, "installViewModelHook START");
        try {
            Class<?> vmClass = classLoader.loadClass(
                    "com.miui.circulate.world.miplay.MPACirculateDetailViewModel");
            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");

            // 先列出所有方法，找到正确的名称
            Log.i(TAG, "VM methods (" + vmClass.getDeclaredMethods().length + "):");
            FileLog.i(TAG, "VM methods (" + vmClass.getDeclaredMethods().length + "):");
            for (Method m : vmClass.getDeclaredMethods()) {
                String sig = m.getName() + "(";
                Class<?>[] params = m.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    if (i > 0) sig += ", ";
                    sig += params[i].getSimpleName();
                }
                sig += ") → " + m.getReturnType().getSimpleName();
                Log.d(TAG, "  VM: " + sig);
                FileLog.d(TAG, "  VM: " + sig);
            }

            // Hook 所有无参方法（可能是 castAudio/stopAudio 等）
            for (Method m : vmClass.getDeclaredMethods()) {
                if (m.getParameterCount() != 0) continue;
                String name = m.getName();
                // 跳过 getter 和 observer 方法
                if (name.startsWith("get") || name.startsWith("on") || name.startsWith("is")) continue;
                final String mName = name;
                try {
                    iface.hook(m)
                            .setId("hyperall_vm_" + name)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                FileLog.i(TAG, ">>> VM." + mName + "() called");
                                return chain.proceed();
                            });
                    Log.i(TAG, "Hooked VM." + name);
                } catch (Throwable ignored) {}
            }

            // Hook 所有带 CirculateDeviceInfo 参数的方法
            for (Method m : vmClass.getDeclaredMethods()) {
                boolean hasCdi = false;
                for (Class<?> p : m.getParameterTypes()) {
                    if (p.getName().contains("CirculateDeviceInfo")) { hasCdi = true; break; }
                }
                if (!hasCdi) continue;
                final String name = m.getName();
                final int pCount = m.getParameterCount();
                try {
                    iface.hook(m)
                            .setId("hyperall_vm_cdi_" + name)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                StringBuilder args = new StringBuilder();
                                for (int i = 0; i < chain.getArgs().size(); i++) {
                                    if (i > 0) args.append(", ");
                                    Object arg = chain.getArg(i);
                                    if (arg instanceof String) args.append("\"").append(arg).append("\"");
                                    else if (arg != null) args.append(arg.getClass().getSimpleName());
                                    else args.append("null");
                                }
                                FileLog.i(TAG, ">>> VM." + name + "() args=[" + args + "]");
                                // 对 ESP32 设备：不拦截，让原生流程走通
                                // DLNA 已在 ASC.play hook 中后台启动
                                Object cdi = chain.getArg(0);
                                if (cdi != null && name.equals("k")) {
                                    String devId = getDeviceId(cdi, cdiClass);
                                    if (config.uid.equals(devId)) {
                                        FileLog.i(TAG, ">>> VM.k(ESP32) → set CONNECTED immediately");
                                        sEsp32Stopped = false;
                                        // 保存 VM 实例和 CDI，供流断开时重置 UI
                                        final Object vmInstance = chain.getThisObject();
                                        final Object cdiRef = cdi;
                                        final Class<?> vmClassRef = vmClass;
                                        final Class<?> cdiClassRef = cdiClass;
                                        sStreamDisconnectCb = () -> {
                                            try {
                                                sEsp32Playing = false;
                                                sEsp32Stopped = true;
                                                stopHealthMonitor();
                                                // 先暂停音乐 App，避免 REMOTE_SUBMIX 停止后扬声器突然大声播放
                                                pauseMediaApp();
                                                AudioStreamService.stop();
                                                Method onConnect = vmClassRef.getDeclaredMethod("f", cdiClassRef, int.class);
                                                onConnect.invoke(vmInstance, cdiRef, 0);
                                                Log.i(TAG, "Stream disconnected → paused media + UI set DISCONNECTED");
                                            } catch (Throwable t) {
                                                Log.w(TAG, "Disconnect cb failed: " + t.getMessage());
                                            }
                                        };
                                        // 立即设 CONNECTED，跳过 CONNECTING 转圈
                                        try {
                                            Object vm = chain.getThisObject();
                                            Method onConnect = vmClass.getDeclaredMethod("f", cdiClass, int.class);
                                            onConnect.invoke(vm, cdi, 2);
                                        } catch (Throwable ignored) {}
                                    }
                                }
                                // 阻止原生 MiPlay 失败将 ESP32 设为 DISCONNECTED
                                if (cdi != null && name.equals("f") && pCount == 2) {
                                    String devId = getDeviceId(cdi, cdiClass);
                                    if (config.uid.equals(devId)) {
                                        int state = (int) chain.getArg(1);
                                        if (state == 0 && !sEsp32Stopped) {
                                            FileLog.i(TAG, ">>> VM.f(ESP32, 0) BLOCKED — not user stop");
                                            return null;
                                        }
                                    }
                                }
                                return chain.proceed();
                            });
                    Log.i(TAG, "Hooked VM." + name + " (has CDI)");
                } catch (Throwable ignored) {}
            }

            // Hook k(CDI) = castAudio
            // ESP32 时：设 CONNECTED + 启动 DLNA，不走原生 MiPlay
            try {
                for (Method m : vmClass.getDeclaredMethods()) {
                    if (m.getName().equals("k") && m.getParameterCount() == 1
                            && m.getParameterTypes()[0].getName().contains("CirculateDeviceInfo")) {
                        iface.hook(m)
                                .setId("hyperall_vm_k_cast")
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept(chain -> {
                                    Object cdi = chain.getArg(0);
                                    String devId = getDeviceId(cdi, cdiClass);
                                    if (config.uid.equals(devId)) {
                                        FileLog.i(TAG, ">>> VM.k(ESP32) → CONNECTED + DLNA, skip native");
                                        sEsp32Stopped = false;
                                        sEsp32Playing = true;
                                        // 立即设 CONNECTED
                                        try {
                                            Object vm = chain.getThisObject();
                                            Method onConnect = vmClass.getDeclaredMethod("f", cdiClass, int.class);
                                            onConnect.invoke(vm, cdi, 2);
                                        } catch (Throwable ignored) {}
                                        // 启动 DLNA
                                        try {
                                            Class<?> ascClass = classLoader.loadClass("com.miui.circulate.api.protocol.audio.e");
                                            Object asc = null;
                                            for (Field f : vmClass.getDeclaredFields()) {
                                                f.setAccessible(true);
                                                Object val = f.get(chain.getThisObject());
                                                if (val != null && ascClass.isInstance(val)) {
                                                    asc = val;
                                                    break;
                                                }
                                            }
                                            startDlnaStreamInBackground(asc, config, classLoader);
                                        } catch (Throwable ignored) {}
                                        return null; // 不走原生 MiPlay
                                    }
                                    return chain.proceed();
                                });
                        FileLog.i(TAG, "Hooked VM.k (castAudio, skip native for ESP32)");
                        break;
                    }
                }
            } catch (Throwable ignored) {}

            // Hook b0() — 超时计时器
            // ESP32 时：取消超时（我们已经手动设置了 CONNECTED，不需要等超时）
            try {
                for (Method m : vmClass.getDeclaredMethods()) {
                    if (m.getName().equals("b0") && m.getParameterCount() == 6) {
                        iface.hook(m)
                                .setId("hyperall_vm_b0_log")
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept(chain -> {
                                    String uuid = (String) chain.getArg(1);
                                    if (config.uid.equals(uuid)) {
                                        FileLog.i(TAG, ">>> VM.b0(ESP32) → cancel timeout (already CONNECTED)");
                                        return null; // 不启动超时协程
                                    }
                                    return chain.proceed();
                                });
                        FileLog.i(TAG, "Hooked VM.b0 (cancel for ESP32)");
                        break;
                    }
                }
            } catch (Throwable ignored) {}

            // Hook c0(CDI) = stopAudioCasting — 用户主动停止
            // ESP32 时：发 DLNA Stop + 停音频流 + 设 DISCONNECTED
            try {
                for (Method m : vmClass.getDeclaredMethods()) {
                    if (m.getName().equals("c0") && m.getParameterCount() == 1
                            && m.getParameterTypes()[0].getName().contains("CirculateDeviceInfo")) {
                        iface.hook(m)
                                .setId("hyperall_vm_c0_stop")
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept(chain -> {
                                    Object cdi = chain.getArg(0);
                                    String devId = getDeviceId(cdi, cdiClass);
                                    if (config.uid.equals(devId)) {
                                        FileLog.i(TAG, ">>> VM.c0(ESP32) stopAudioCasting → DLNA Stop + DISCONNECTED");
                                        sEsp32Playing = false;
                                        sEsp32Stopped = true;
                                        sStreamDisconnectCb = null;  // 正常停止，清掉断流回调
                                        stopHealthMonitor();
                                        pauseMediaApp();
                                        sendDlnaStop(config);
                                        AudioStreamService.stop();
                                        // 设 UI 为 DISCONNECTED
                                        try {
                                            Object vm = chain.getThisObject();
                                            Method onConnect = vmClass.getDeclaredMethod("f", cdiClass, int.class);
                                            onConnect.invoke(vm, cdi, 0);
                                            FileLog.i(TAG, ">>> VM.f(ESP32, 0) DISCONNECTED");
                                        } catch (Throwable t) {
                                            FileLog.w(TAG, ">>> VM.f(0) failed: " + t.getMessage());
                                        }
                                    }
                                    return null; // 不走原生 MiPlay stop
                                });
                        FileLog.i(TAG, "Hooked VM.c0 (stopAudioCasting)");
                        break;
                    }
                }
            } catch (Throwable ignored) {}

            // Hook 所有带 int 参数的方法（音乐来源切换可能用 int 选择设备）
            for (Method m : vmClass.getDeclaredMethods()) {
                if (m.getParameterCount() == 0) continue;
                boolean hasCdi = false;
                for (Class<?> p : m.getParameterTypes()) {
                    if (p.getName().contains("CirculateDeviceInfo")) { hasCdi = true; break; }
                }
                if (hasCdi) continue; // 已经 hook 过了
                final String name = m.getName();
                final int pCount = m.getParameterCount();
                StringBuilder sig = new StringBuilder();
                for (int i = 0; i < m.getParameterTypes().length; i++) {
                    if (i > 0) sig.append(", ");
                    sig.append(m.getParameterTypes()[i].getSimpleName());
                }
                final String sigStr = sig.toString();
                try {
                    iface.hook(m)
                            .setId("hyperall_vm_arg_" + name + "_" + pCount)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                StringBuilder args = new StringBuilder();
                                for (int i = 0; i < chain.getArgs().size(); i++) {
                                    if (i > 0) args.append(", ");
                                    Object arg = chain.getArg(i);
                                    if (arg instanceof String) args.append("\"").append(arg).append("\"");
                                    else if (arg != null) args.append(arg.toString());
                                    else args.append("null");
                                }
                                FileLog.i(TAG, ">>> VM." + name + "(" + sigStr + ") args=[" + args + "]");
                                return chain.proceed();
                            });
                } catch (Throwable ignored) {}
            }

            FileLog.i(TAG, "ViewModel hooks registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "ViewModel hook failed", t);
        }
    }

    /**
     * Hook MediaProjectionManager 以捕获 MiLink 的 MediaProjection
     * MiLink 做投屏时会创建 MediaProjection，我们可以复用它做音频捕获
     */
    public static void installMediaProjectionHook(
            XposedInterface iface,
            ClassLoader classLoader
    ) {
        Log.i(TAG, "installMediaProjectionHook START");
        try {
            // Hook MediaProjection 创建
            Class<?> mpmClass = Class.forName("android.media.projection.MediaProjectionManager");
            for (java.lang.reflect.Method m : mpmClass.getDeclaredMethods()) {
                if (m.getName().equals("getMediaProjection") && m.getParameterCount() == 2) {
                    final String mName = m.getName();
                    iface.hook(m)
                            .setId("hyperall_mpm_getProjection")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                if (result instanceof MediaProjection) {
                                    Log.i(TAG, "Captured MediaProjection (not used, using REMOTE_SUBMIX)");
                                    FileLog.i(TAG, "Captured MediaProjection (not used)");
                                }
                                return result;
                            });
                    Log.i(TAG, "Hooked MediaProjectionManager.getMediaProjection");
                    FileLog.i(TAG, "Hooked MediaProjectionManager.getMediaProjection");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "MediaProjection hook failed: " + t.getMessage());
            FileLog.w(TAG, "MediaProjection hook failed: " + t.getMessage());
        }
    }

    /**
     * 运行时搜索 MiPlay 类 — 当 play 被触发时调用
     * MiPlay SDK 类通过独立 ClassLoader 延迟加载，初始 hook 时找不到
     */
    private static volatile boolean sMiPlayDiscovered = false;
    private static void discoverMiPlayClasses(ClassLoader classLoader) {
        if (sMiPlayDiscovered) return;
        sMiPlayDiscovered = true;
        Log.i(TAG, "=== Runtime MiPlay class discovery ===");
        FileLog.i(TAG, "=== Runtime MiPlay class discovery ===");
        try {
            // 尝试多个 ClassLoader
            ClassLoader[] loaders = {
                classLoader,
                Thread.currentThread().getContextClassLoader(),
                ClassLoader.getSystemClassLoader(),
            };

            String[] candidates = {
                // com.miui.miplay.audio (已知)
                "com.miui.miplay.audio.a", "com.miui.miplay.audio.b",
                "com.miui.miplay.audio.c", "com.miui.miplay.audio.d",
                "com.miui.miplay.audio.e", "com.miui.miplay.audio.f",
                "com.miui.miplay.audio.g", "com.miui.miplay.audio.h",
                // com.miui.circulate.miplay (log tag: Cir_Miplay_*)
                "com.miui.circulate.miplay.MiPlayClient",
                "com.miui.circulate.miplay.SmartPlayClient",
                "com.miui.circulate.miplay.MiPlayDeviceManager",
                "com.miui.circulate.miplay.DeviceManager",
                "com.miui.circulate.miplay.MiplayClientProxy",
                "com.miui.circulate.miplay.MiPlayAudioService",
                "com.miui.circulate.miplay.a", "com.miui.circulate.miplay.b",
                "com.miui.circulate.miplay.c", "com.miui.circulate.miplay.d",
                // com.miui.circulate.api.protocol.audio (ASC 所在包)
                "com.miui.circulate.api.protocol.audio.MiPlayClient",
                "com.miui.circulate.api.protocol.audio.a",
                "com.miui.circulate.api.protocol.audio.b",
                "com.miui.circulate.api.protocol.audio.c",
                "com.miui.circulate.api.protocol.audio.d",
                "com.miui.circulate.api.protocol.audio.f",
                "com.miui.circulate.api.protocol.audio.g",
                "com.miui.circulate.api.protocol.audio.h",
                // com.xiaomi.miplay
                "com.xiaomi.miplay.MiPlayClientSDK",
                "com.xiaomi.miplay.audio.DeviceManager",
                "com.xiaomi.miplay.audio.SmartPlayClient",
                // MiPlayClientSDK (log tag)
                "com.miui.miplay.MiPlayClientSDK",
                "com.miui.miplay.sdk.MiPlayClientSDK",
                // MiPlayProxyDeviceManager (log tag)
                "com.miui.circulate.miplay.MiPlayProxyDeviceManager",
                "com.miui.circulate.api.protocol.audio.MiPlayProxyDeviceManager",
            };

            for (ClassLoader cl : loaders) {
                if (cl == null) continue;
                Log.i(TAG, "Searching with CL: " + cl.getClass().getName());
                for (String name : candidates) {
                    try {
                        Class<?> cls = cl.loadClass(name);
                        Log.i(TAG, "FOUND: " + name + " methods=" + cls.getDeclaredMethods().length);
                        FileLog.i(TAG, "FOUND MiPlay class: " + name + " methods=" + cls.getDeclaredMethods().length);
                        for (Method m : cls.getDeclaredMethods()) {
                            Log.d(TAG, "  " + m.getName() + "(" + m.getParameterCount() + ") → " + m.getReturnType().getSimpleName());
                        }
                    } catch (ClassNotFoundException ignored) {}
                }
            }

            // 尝试通过 forName 用 boot ClassLoader
            for (String name : candidates) {
                try {
                    Class<?> cls = Class.forName(name);
                    Log.i(TAG, "FOUND via forName: " + name);
                    FileLog.i(TAG, "FOUND via forName: " + name);
                } catch (ClassNotFoundException ignored) {}
            }
        } catch (Throwable t) {
            Log.e(TAG, "MiPlay class discovery error", t);
            FileLog.e(TAG, "MiPlay class discovery error", t);
        }
        Log.i(TAG, "=== MiPlay class discovery complete ===");
        FileLog.i(TAG, "=== MiPlay class discovery complete ===");
    }

    /**
     * 搜索 MiPlay 包中所有可能的设备管理类
     * 遍历 com.miui.miplay.audio 包的常见混淆名
     */
    public static void installMiPlayClassDiscovery(
            XposedInterface iface,
            ClassLoader classLoader
    ) {
        Log.i(TAG, "installMiPlayClassDiscovery START");
        // 搜索 com.miui.miplay.audio 包下的所有单字母类（R8 混淆惯例）
        String pkg = "com.miui.miplay.audio.";
        String[] names = {
            "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m",
            "n", "o", "p", "q", "r", "s", "t", "u", "v", "w", "x", "y", "z",
            "A", "B", "C", "D", "E", "F", "G", "H",
            // 双字母
            "aa", "ab", "ac", "ad", "ae", "af", "ag", "ah", "ai", "aj",
            "ba", "bb", "bc", "bd", "be", "bf", "bg", "bh",
        };

        for (String name : names) {
            try {
                Class<?> cls = classLoader.loadClass(pkg + name);
                // 检查是否包含设备相关字段
                boolean hasDeviceField = false;
                boolean hasNative = false;
                int fieldCount = cls.getDeclaredFields().length;
                int methodCount = cls.getDeclaredMethods().length;

                for (Field f : cls.getDeclaredFields()) {
                    String fn = f.getName().toLowerCase();
                    if (fn.contains("device") || fn.contains("midevice") || fn.contains("devicelist")
                            || fn.contains("mdns") || fn.contains("discovery") || fn.contains("found")) {
                        hasDeviceField = true;
                        break;
                    }
                }

                for (Method m : cls.getDeclaredMethods()) {
                    if (java.lang.reflect.Modifier.isNative(m.getModifiers())) {
                        hasNative = true;
                        break;
                    }
                }

                if (hasDeviceField || hasNative || fieldCount > 5) {
                    Log.i(TAG, "MiPlay class " + pkg + name + ": fields=" + fieldCount
                            + " methods=" + methodCount
                            + " hasDeviceField=" + hasDeviceField + " hasNative=" + hasNative);
                    FileLog.i(TAG, "MiPlay class " + pkg + name + ": fields=" + fieldCount
                            + " methods=" + methodCount
                            + " hasDeviceField=" + hasDeviceField + " hasNative=" + hasNative);

                    // 列出字段
                    for (Field f : cls.getDeclaredFields()) {
                        Log.d(TAG, "  field: " + f.getName() + " : " + f.getType().getSimpleName());
                    }
                    // 列出方法
                    for (Method m : cls.getDeclaredMethods()) {
                        Log.d(TAG, "  method: " + m.getName() + "(" + m.getParameterCount() + ") → " + m.getReturnType().getSimpleName());
                    }
                }
            } catch (ClassNotFoundException ignored) {}
        }
        Log.i(TAG, "MiPlay class discovery complete");
    }

    /**
     * Hook AudioServiceControl 的实际方法签名（R8 混淆后）
     * 诊断发现: q(CDI)=play, M(CDI)=stop, N(String)=checkConnect
     */
    public static void installAudioServiceControlHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        Log.i(TAG, "installAudioServiceControlHook START");
        try {
            Class<?> ascClass = classLoader.loadClass("com.miui.circulate.api.protocol.audio.e");
            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");
            Log.i(TAG, "ASC class loaded: " + ascClass.getName() + " methods=" + ascClass.getDeclaredMethods().length);

            // Hook q(CirculateDeviceInfo) = play (投屏到音箱)
            Method playMethod = ascClass.getDeclaredMethod("q", cdiClass);
            iface.hook(playMethod)
                    .setId("hyperall_asc_play")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object cdi = chain.getArg(0);
                        String id = cdi != null ? getDeviceId(cdi, cdiClass) : "null";
                        Log.i(TAG, ">>> ASC.play(q) called, deviceId=" + id);
                        FileLog.i(TAG, ">>> ASC.play(q) called, deviceId=" + id);
                        if (cdi != null && config.uid.equals(id)) {
                            if (!sEsp32Playing && !sEsp32Stopped) {
                                Log.i(TAG, ">>> ESP32 play via ASC.q → start DLNA");
                                FileLog.i(TAG, ">>> ESP32 play via ASC.q → start DLNA");
                                Object asc = chain.getThisObject();
                                startDlnaStreamInBackground(asc, config, classLoader);
                                sEsp32Playing = true;
                            }
                        }
                        return chain.proceed(); // 始终让原生流程走通
                    });

            // Hook M(CirculateDeviceInfo) — 这是检查方法，不是 stop！
            // M(CDI) = N(CDI.id) = f11596e && !"local_device_id".equals(id)
            // 对 ESP32 返回 false（告诉原生"是本地设备"），不做任何 stop 操作
            Method checkRemoteMethod = ascClass.getDeclaredMethod("M", cdiClass);
            iface.hook(checkRemoteMethod)
                    .setId("hyperall_asc_check_remote")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object cdi = chain.getArg(0);
                        if (cdi != null) {
                            String id = getDeviceId(cdi, cdiClass);
                            if (config.uid.equals(id)) {
                                FileLog.i(TAG, ">>> ASC.M(ESP32) → return false (is local device)");
                                return false;
                            }
                        }
                        return chain.proceed();
                    });

            // Hook N(String) = checkConnect by UUID
            // 只记录，返回 true 表示设备可用
            Method checkMethod = ascClass.getDeclaredMethod("N", String.class);
            iface.hook(checkMethod)
                    .setId("hyperall_asc_check")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        String uuid = (String) chain.getArg(0);
                        if (config.uid.equals(uuid)) {
                            FileLog.i(TAG, ">>> AudioServiceControl.N(check) for ESP32");
                            // 不拦截，让原生流程处理
                        }
                        return chain.proceed();
                    });

            FileLog.i(TAG, "AudioServiceControl hooks registered (q=play, M=stop, N=check)");

            // Hook isSupportAudioSwitch — 让 MiLink 认为 ESP32 支持音乐来源切换
            hookIsSupportAudioSwitch(iface, classLoader, config);

        } catch (Throwable t) {
            FileLog.e(TAG, "AudioServiceControl hook failed", t);
        }
    }

    /**
     * Hook isSupportAudioSwitch — 让 MiLink 认为 ESP32 支持音乐来源切换
     * 从 HyperEars 学到：hookMxBluetoothManager / MxBluetoothService 的 isSupportAudioSwitch(String address)
     * 返回 1 表示支持音频切换
     */
    private static void hookIsSupportAudioSwitch(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        // 搜索所有包含 isSupportAudioSwitch 的类
        String[] candidates = {
            "com.miui.circulate.api.protocol.audio.e",  // ASC
            "com.miui.circulate.api.service.o",          // CDM
            "com.miui.circulate.api.service.g",          // Proxy
            "com.miui.circulate.world.miplay.MPACirculateDetailViewModel",
            "com.xiaomi.milink.MxBluetoothManager",
            "com.xiaomi.milink.MxBluetoothService",
            "com.miui.circulate.api.protocol.impl.b",
            "com.miui.circulate.api.protocol.impl.c",
        };

        for (String className : candidates) {
            try {
                Class<?> cls = classLoader.loadClass(className);
                for (Method m : cls.getDeclaredMethods()) {
                    if (m.getName().equals("isSupportAudioSwitch")) {
                        FileLog.i(TAG, "Found isSupportAudioSwitch in " + className + " params=" + m.getParameterCount());
                        final String cn = className;
                        iface.hook(m)
                                .setId("hyperall_audio_switch_" + className.substring(className.lastIndexOf('.') + 1))
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept(chain -> {
                                    FileLog.i(TAG, ">>> isSupportAudioSwitch(" + cn + ") args=" + chain.getArgs());
                                    Object result = chain.proceed();
                                    FileLog.i(TAG, ">>> isSupportAudioSwitch → " + result);
                                    return result;
                                });
                    }
                }
            } catch (ClassNotFoundException ignored) {}
        }

        // 也搜索 ViewModel 中的所有方法
        try {
            Class<?> vmClass = classLoader.loadClass(
                    "com.miui.circulate.world.miplay.MPACirculateDetailViewModel");
            for (Method m : vmClass.getDeclaredMethods()) {
                String name = m.getName().toLowerCase();
                if (name.contains("support") || name.contains("audioswitch") || name.contains("switch")) {
                    FileLog.i(TAG, "VM switch-related: " + m.getName() + "(" + m.getParameterCount() + ") → " + m.getReturnType().getSimpleName());
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Hook com.milink.util.a1.i(Context, boolean) — routecast 音频路由开关
     * MiLink 通过此方法设置 routecast=on;uid=<uid>;device=remote_submix
     * 当 ESP32 小米音箱模式活跃时，拦截此调用防止抢占 REMOTE_SUBMIX 音频源
     *
     * 参见 FULL_ANALYSIS.md #20: a1.i() → AudioManager.setParameters("routecast=on;...")
     */
    public static void installRoutecastHook(XposedInterface iface, ClassLoader classLoader) {
        try {
            Class<?> a1Class = classLoader.loadClass("com.milink.util.a1");
            // i(Context, boolean) 是 routecast 开关方法
            for (Method m : a1Class.getDeclaredMethods()) {
                if (m.getName().equals("i") && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == android.content.Context.class
                        && m.getParameterTypes()[1] == boolean.class) {
                    iface.hook(m)
                            .setId("hyperall_routecast_block")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                if (sEsp32Playing) {
                                    boolean enable = (boolean) chain.getArg(1);
                                    FileLog.i(TAG, ">>> a1.i(routecast=" + enable + ") BLOCKED — ESP32 speaker active");
                                    return null; // 阻止 routecast 切换
                                }
                                return chain.proceed();
                            });
                    FileLog.i(TAG, "Hooked a1.i() routecast guard");
                    Log.i(TAG, "Hooked a1.i() routecast guard");
                    break;
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "Routecast hook failed: " + t.getMessage());
            Log.w(TAG, "Routecast hook failed: " + t.getMessage());
        }
    }

    /**
     * Hook setAudioPlayDelayTime — 降低 MiPlay 音频延迟
     * 默认延迟很大（~200ms+），改为 50ms 减少音箱模式的延迟
     * 参考: MiPlayFix_Module (edgeofendlessworld/MiPlayFix_Module)
     */
    public static void installAudioDelayHook(XposedInterface iface, ClassLoader classLoader) {
        try {
            Class<?> cls = Class.forName(
                    "com.xiaomi.miplay.mylibrary.mirror.MultiMirrorControl", false, classLoader);
            java.lang.reflect.Method method = cls.getDeclaredMethod(
                    "setAudioPlayDelayTime", long.class, int.class);
            iface.hook(method)
                    .setId("hyperall_audio_delay")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object[] args = chain.getArgs().toArray();
                        int originalDelay = (int) args[1];
                        args[1] = 50000; // 50ms (单位: 微秒)
                        Log.i(TAG, "Audio delay: " + originalDelay + " → 50000us (50ms)");
                        return chain.proceed(args);
                    });
            Log.i(TAG, "Hooked setAudioPlayDelayTime");
        } catch (Throwable t) {
            Log.w(TAG, "Audio delay hook failed: " + t.getMessage());
        }
    }

    /**
     * Hook MiPlayClient 的方法来抓取音频 URL
     * MiPlayClient 字段 a 在 ASC 中，负责实际的 MiPlay 协议通信
     */
    public static void installMiPlayClientHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        Log.i(TAG, "installMiPlayClientHook START");
        try {
            Class<?> mpClass = classLoader.loadClass("com.miui.circulate.api.protocol.audio.MiPlayClient");

            // Hook 所有带 String 参数的方法（可能是 URL）
            for (Method m : mpClass.getDeclaredMethods()) {
                boolean hasString = false;
                for (Class<?> p : m.getParameterTypes()) {
                    if (p == String.class) { hasString = true; break; }
                }
                if (!hasString) continue;

                final String name = m.getName();
                final int pCount = m.getParameterCount();
                try {
                    iface.hook(m)
                            .setId("hyperall_mpc_" + name)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                List<Object> args = chain.getArgs();
                                for (int i = 0; i < args.size(); i++) {
                                    Object arg = args.get(i);
                                    if (arg instanceof String) {
                                        String s = (String) arg;
                                        if (s.length() > 10) {
                                            FileLog.i(TAG, "MiPlayClient." + name + "() arg[" + i + "] = " + s);
                                        }
                                    }
                                }
                                return chain.proceed();
                            });
                } catch (Throwable ignored) {}
            }

            FileLog.i(TAG, "MiPlayClient hooks registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "MiPlayClient hook failed", t);
        }
    }

    /**
     * Hook MiPlay DeviceManager 的 getDevices 方法
     * 直接注入 ESP32 到 MiPlay 设备列表，绕过 mDNS 发现
     *
     * 策略:
     * 1. 搜索 com.miui.miplay.audio 包下的所有类
     * 2. 找到包含 "mMiDeviceList" 或类似字段的类
     * 3. Hook getDevices / getDeviceList / getOnlineDevices 方法
     * 4. 拦截返回值，注入 ESP32 设备
     */
    public static void installMiPlayDeviceManagerHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        Log.i(TAG, "installMiPlayDeviceManagerHook START");
        try {
            // 尝试查找 MiPlay DeviceManager 类
            String[] candidates = {
                "com.miui.miplay.audio.DeviceManager",
                "com.miui.miplay.audio.MiDeviceManager",
                "com.miui.miplay.audio.b",
                "com.miui.miplay.audio.c",
                "com.miui.miplay.audio.d",
                "com.miui.miplay.audio.e",
                "com.miui.miplay.audio.f",
                "com.miui.miplay.audio.g",
                "com.miui.miplay.audio.h",
            };

            Class<?> dmClass = null;
            for (String name : candidates) {
                try {
                    dmClass = classLoader.loadClass(name);
                    // 验证是否是 DeviceManager：检查字段
                    boolean hasDeviceField = false;
                    for (Field f : dmClass.getDeclaredFields()) {
                        String fn = f.getName().toLowerCase();
                        if (fn.contains("device") || fn.contains("midevice") || fn.contains("list")) {
                            hasDeviceField = true;
                            break;
                        }
                    }
                    if (hasDeviceField) {
                        Log.i(TAG, "Found MiPlay DeviceManager: " + name);
                        FileLog.i(TAG, "Found MiPlay DeviceManager: " + name);
                        break;
                    }
                    dmClass = null; // 不是 DeviceManager，继续搜索
                } catch (ClassNotFoundException ignored) {}
            }

            if (dmClass == null) {
                // 搜索包含 "DeviceManager" 的类
                Log.w(TAG, "MiPlay DeviceManager class not found in candidates");
                FileLog.w(TAG, "MiPlay DeviceManager class not found in candidates");
                // 尝试通过 MiPlayAudioService 找到 DeviceManager
                try {
                    Class<?> masClass = classLoader.loadClass("com.miui.miplay.audio.MiPlayAudioService");
                    Log.i(TAG, "MiPlayAudioService found, scanning fields...");
                    for (java.lang.reflect.Field f : masClass.getDeclaredFields()) {
                        String typeName = f.getType().getName();
                        Log.i(TAG, "  MiPlayAudioService field: " + f.getName() + " type=" + typeName);
                        FileLog.i(TAG, "Found DeviceManager field in MiPlayAudioService: " + f.getName() + " type=" + typeName);
                        // 如果找到可能是 DeviceManager 的字段，hook 其类型的方法
                        if (!typeName.startsWith("android.") && !typeName.startsWith("java.")) {
                            try {
                                Class<?> fieldType = f.getType();
                                for (Method m : fieldType.getDeclaredMethods()) {
                                    String mn = m.getName().toLowerCase();
                                    if (mn.contains("getdevice") || mn.contains("getlist") || mn.contains("getonline")) {
                                        Log.i(TAG, "  Found device method: " + m.getName() + " in " + typeName);
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable ignored) {}
                return;
            }

            // 列出所有字段和方法
            Log.i(TAG, "DeviceManager " + dmClass.getName() + " fields:");
            for (Field f : dmClass.getDeclaredFields()) {
                Log.i(TAG, "  " + f.getName() + " : " + f.getType().getSimpleName());
            }
            Log.i(TAG, "DeviceManager methods:");
            for (Method m : dmClass.getDeclaredMethods()) {
                Log.i(TAG, "  " + m.getName() + "(" + m.getParameterCount() + ") → " + m.getReturnType().getSimpleName());
            }

            // Hook 所有可能返回设备列表的方法
            for (Method m : dmClass.getDeclaredMethods()) {
                String name = m.getName();
                Class<?> retType = m.getReturnType();
                int pCount = m.getParameterCount();

                // 匹配: getDevices(), getDeviceList(), getOnlineDevices() 等
                boolean shouldHook = false;
                if (pCount == 0 && (retType == List.class || retType == java.util.Collection.class
                        || retType == Object.class || retType == Object[].class)) {
                    shouldHook = true;
                }
                // 也 hook getDevice(String) 方法
                if (pCount == 1 && m.getParameterTypes()[0] == String.class) {
                    shouldHook = true;
                }

                if (shouldHook) {
                    final String mName = name;
                    try {
                        iface.hook(m)
                                .setId("hyperall_mpc_dm_" + name)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept(chain -> {
                                    Object result = chain.proceed();
                                    Log.i(TAG, "DeviceManager." + mName + "() called, result="
                                            + (result != null ? result.getClass().getSimpleName() : "null"));
                                    FileLog.i(TAG, "DeviceManager." + mName + "() called, result="
                                            + (result != null ? result.getClass().getSimpleName() : "null"));
                                    return result;
                                });
                        Log.i(TAG, "Hooked DeviceManager." + name);
                    } catch (Throwable hookEx) {
                        Log.w(TAG, "Failed to hook DeviceManager." + name + ": " + hookEx.getMessage());
                    }
                }
            }

            // 额外: hook 所有 native 方法（mDNS 发现可能在 native 层）
            for (Method m : dmClass.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isNative(m.getModifiers())) {
                    final String mName = m.getName();
                    try {
                        iface.hook(m)
                                .setId("hyperall_mpc_dm_native_" + mName)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept(chain -> {
                                    Log.i(TAG, "NATIVE DeviceManager." + mName + "() called");
                                    Object result = chain.proceed();
                                    Log.i(TAG, "NATIVE DeviceManager." + mName + "() → " + (result != null ? result : "null"));
                                    return result;
                                });
                        Log.i(TAG, "Hooked NATIVE DeviceManager." + mName);
                    } catch (Throwable ignored) {}
                }
            }

            Log.i(TAG, "MiPlay DeviceManager hooks registered");
            FileLog.i(TAG, "MiPlay DeviceManager hooks registered");
        } catch (Throwable t) {
            Log.e(TAG, "MiPlay DeviceManager hook failed", t);
            FileLog.e(TAG, "MiPlay DeviceManager hook failed", t);
        }
    }

    /**
     * Hook MiPlay 原生 mDNS 库的 JNI 接口
     * 追踪设备发现流程，找到 mMiDeviceList 为空的原因
     */
    public static void installNativeMdnsHook(
            XposedInterface iface,
            ClassLoader classLoader
    ) {
        Log.i(TAG, "installNativeMdnsHook START");
        try {
            // 搜索包含 native 方法的类（mDNS 发现通常在 native 层）
            String[] candidates = {
                "com.miui.miplay.audio.MiPlayAudioClient",
                "com.miui.miplay.audio.SmartPlayClient",
                "com.miui.miplay.audio.MiplayClientProxy",
                "com.miui.miplay.audio.MiPlayAudioService",
                // 额外候选
                "com.miui.miplay.audio.a",
                "com.miui.miplay.audio.i",
                "com.miui.miplay.audio.j",
                "com.miui.miplay.audio.k",
            };

            for (String className : candidates) {
                try {
                    Class<?> cls = classLoader.loadClass(className);
                    boolean hasNative = false;
                    int methodCount = cls.getDeclaredMethods().length;
                    Log.i(TAG, "Scanning " + className + " (" + methodCount + " methods)");
                    for (Method m : cls.getDeclaredMethods()) {
                        if (java.lang.reflect.Modifier.isNative(m.getModifiers())) {
                            hasNative = true;
                            final String mName = m.getName();
                            final String cName = className;
                            final int pCount = m.getParameterCount();
                            try {
                                iface.hook(m)
                                        .setId("hyperall_native_" + className.substring(className.lastIndexOf('.') + 1) + "_" + mName)
                                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                        .intercept(chain -> {
                                            StringBuilder args = new StringBuilder();
                                            for (int i = 0; i < chain.getArgs().size(); i++) {
                                                if (i > 0) args.append(", ");
                                                Object arg = chain.getArg(i);
                                                if (arg instanceof String) {
                                                    args.append("\"").append(arg).append("\"");
                                                } else if (arg != null) {
                                                    args.append(arg.getClass().getSimpleName());
                                                } else {
                                                    args.append("null");
                                                }
                                            }
                                            Log.i(TAG, "NATIVE " + cName.substring(cName.lastIndexOf('.') + 1)
                                                    + "." + mName + "(" + args + ")");
                                            FileLog.i(TAG, "NATIVE " + cName.substring(cName.lastIndexOf('.') + 1)
                                                    + "." + mName + "(" + args + ")");
                                            Object result = chain.proceed();
                                            if (result != null) {
                                                Log.d(TAG, "  NATIVE → " + result);
                                            }
                                            return result;
                                        });
                                Log.i(TAG, "Hooked native: " + mName + " in " + className);
                            } catch (Throwable hookEx) {
                                Log.w(TAG, "Failed to hook native " + mName + ": " + hookEx.getMessage());
                            }
                        }
                    }
                    if (hasNative) {
                        Log.i(TAG, "Native hooks for " + className.substring(className.lastIndexOf('.') + 1));
                        FileLog.i(TAG, "Native hooks for " + className.substring(className.lastIndexOf('.') + 1));
                    }
                } catch (ClassNotFoundException ignored) {}
            }

            Log.i(TAG, "Native mDNS hooks registered");
            FileLog.i(TAG, "Native mDNS hooks registered");
        } catch (Throwable t) {
            Log.e(TAG, "Native mDNS hook failed", t);
            FileLog.e(TAG, "Native mDNS hook failed", t);
        }
    }

    /**
     * Hook g.circulateService() - 拦截音频推送请求
     */
    public static void installCirculateServiceHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> proxyClass = classLoader.loadClass("com.miui.circulate.api.service.g");
            Method csMethod = proxyClass.getDeclaredMethod("circulateService",
                    List.class, List.class,
                    classLoader.loadClass("com.miui.circulate.api.bean.CirculateParam"));

            iface.hook(csMethod)
                    .setId("hyperall_esp32_audio")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // 参数: list=源设备, list2=目标设备列表, circulateParam=参数
                        Object targets = chain.getArg(1);
                        if (targets instanceof List) {
                            for (Object device : (List<?>) targets) {
                                try {
                                    String id = (String) device.getClass().getField("id").get(device);
                                    if (config.uid.equals(id)) {
                                        FileLog.i(TAG, "ESP32 audio push detected! Intercepting MiPlay...");
                                        handleESP32AudioPush(chain, classLoader, config, device);
                                        return null; // 跳过原始 MiPlay 调用
                                    }
                                } catch (Throwable ignored) {}
                            }
                        }
                        return chain.proceed(); // 非 ESP32，正常处理
                    });

            FileLog.i(TAG, "CirculateService hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "CirculateService hook failed", t);
        }
    }

    /**
     * 处理 ESP32 音频推送
     * 1. 发送 DLNA SetAVTransportURI + Play 到 ESP32
     * 2. 模拟连接状态回调，让 UI 显示播放控制卡片
     */
    private static void handleESP32AudioPush(
            XposedInterface.Chain chain,
            ClassLoader classLoader,
            ESP32DeviceConfig config,
            Object targetDevice
    ) {
        try {
            // 获取 CirculateParam 中的音频 URL
            Object circulateParam = chain.getArg(2);
            String audioUrl = extractAudioUrl(circulateParam, classLoader);
            FileLog.i(TAG, "Audio URL: " + audioUrl);

            // 获取当前播放的媒体信息（歌名、封面等）
            String mediaMetadata = extractMediaMetadata(circulateParam, classLoader);
            FileLog.i(TAG, "Media metadata: " + mediaMetadata);

            // 发送 DLNA 命令到 ESP32
            sendDlnaPlay(config, audioUrl, mediaMetadata);

            // 模拟连接成功回调
            simulateConnected(chain, classLoader, config, targetDevice);

        } catch (Throwable t) {
            FileLog.e(TAG, "handleESP32AudioPush failed", t);
        }
    }

    /**
     * 从 CirculateParam 提取音频 URL
     */
    private static String extractAudioUrl(Object circulateParam, ClassLoader classLoader) {
        try {
            // CirculateParam 有 url 字段或通过 CirculateServiceInfo 获取
            Class<?> cpClass = circulateParam.getClass();
            for (Field f : cpClass.getDeclaredFields()) {
                if (f.getType() == String.class) {
                    f.setAccessible(true);
                    String val = (String) f.get(circulateParam);
                    if (val != null && (val.startsWith("http://") || val.startsWith("https://"))) {
                        return val;
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "extractAudioUrl failed", t);
        }
        return null;
    }

    /**
     * Dump 对象的所有字段值（用于调试）
     */
    private static void dumpObject(Object obj, String label, int depth) {
        if (obj == null || depth > 2) return;
        try {
            for (java.lang.reflect.Field f : obj.getClass().getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    String valStr;
                    if (val == null) {
                        valStr = "null";
                    } else if (val instanceof String) {
                        valStr = "\"" + val + "\"";
                    } else if (val instanceof java.util.Map) {
                        java.util.Map<?, ?> m = (java.util.Map<?, ?>) val;
                        valStr = "Map(size=" + m.size() + ")";
                        if (!m.isEmpty() && depth < 2) {
                            for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
                                Log.i(TAG, label + "." + f.getName() + "[" + e.getKey() + "] = " + e.getValue());
                                FileLog.i(TAG, label + "." + f.getName() + "[" + e.getKey() + "] = " + e.getValue());
                            }
                        }
                    } else if (val instanceof java.util.Collection) {
                        valStr = val.getClass().getSimpleName() + "(size=" + ((java.util.Collection<?>) val).size() + ")";
                    } else {
                        valStr = val.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(val));
                    }
                    Log.i(TAG, label + "." + f.getName() + " : " + f.getType().getSimpleName() + " = " + valStr);
                    FileLog.i(TAG, label + "." + f.getName() + " : " + f.getType().getSimpleName() + " = " + valStr);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 深度搜索对象中的 URL（递归遍历所有字段、Map、List）
     */
    private static String deepSearchUrl(Object obj, int depth) {
        if (obj == null || depth > 4) return null;
        try {
            Class<?> cls = obj.getClass();

            // String 直接检查
            if (obj instanceof String) {
                String s = (String) obj;
                if (s.startsWith("http://") || s.startsWith("https://")) {
                    Log.i(TAG, "  URL found (depth=" + depth + "): " + s.substring(0, Math.min(s.length(), 120)));
                    FileLog.i(TAG, "  URL found: " + s.substring(0, Math.min(s.length(), 120)));
                    return s;
                }
                return null;
            }

            // Map
            if (obj instanceof java.util.Map) {
                java.util.Map<?, ?> map = (java.util.Map<?, ?>) obj;
                for (java.util.Map.Entry<?, ?> entry : map.entrySet()) {
                    String key = entry.getKey() != null ? entry.getKey().toString() : "null";
                    Object val = entry.getValue();
                    if (val instanceof String) {
                        String s = (String) val;
                        if (s.startsWith("http://") || s.startsWith("https://")) {
                            Log.i(TAG, "  URL in Map[" + key + "]: " + s.substring(0, Math.min(s.length(), 120)));
                            FileLog.i(TAG, "  URL in Map[" + key + "]: " + s.substring(0, Math.min(s.length(), 120)));
                            return s;
                        }
                    } else if (val != null && depth < 3) {
                        String found = deepSearchUrl(val, depth + 1);
                        if (found != null) return found;
                    }
                }
                return null;
            }

            // List/Set/Array
            if (obj instanceof java.util.Collection) {
                for (Object item : (java.util.Collection<?>) obj) {
                    if (item != null) {
                        String found = deepSearchUrl(item, depth + 1);
                        if (found != null) return found;
                    }
                }
                return null;
            }

            // Skip primitives and common types
            if (cls.isPrimitive() || cls == Integer.class || cls == Long.class
                    || cls == Boolean.class || cls == Float.class || cls == Double.class
                    || cls.getName().startsWith("android.") || cls.getName().startsWith("java.lang.")) {
                return null;
            }

            // Object fields - recurse, but dump interesting ones first
            for (java.lang.reflect.Field f : cls.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (java.lang.reflect.Modifier.isTransient(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (ft.isPrimitive() || ft == Integer.class || ft == Long.class
                        || ft == Boolean.class || ft == Float.class || ft == Double.class) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val != null) {
                        // Log full class name for MiPlay-related objects
                        String cn = val.getClass().getName();
                        if (cn.contains("MiPlay") || cn.contains("miplay") || cn.contains("SmartPlay")
                                || cn.contains("Client") || cn.contains("DeviceManager")) {
                            Log.i(TAG, "  MIPLAY_CLASS: " + cn + " field=" + f.getName());
                            FileLog.i(TAG, "  MIPLAY_CLASS: " + cn + " field=" + f.getName());
                        }
                        String found = deepSearchUrl(val, depth + 1);
                        if (found != null) return found;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * 从 AudioServiceControl 实例提取当前播放的音频 URL
     * 遍历所有字段，查找包含 http 的字符串或 MediaInfo 对象
     */
    private static String extractAudioUrlFromASC(Object asc) {
        if (asc == null) return null;
        try {
            Class<?> cls = asc.getClass();
            for (Field f : cls.getDeclaredFields()) {
                f.setAccessible(true);
                Object val = f.get(asc);
                if (val == null) continue;

                String fieldName = f.getName();
                Class<?> fieldType = f.getType();

                // 直接是 String 且包含 http
                if (val instanceof String) {
                    String s = (String) val;
                    if (s.startsWith("http://") || s.startsWith("https://")) {
                        FileLog.i(TAG, "Found URL in field " + fieldName + ": " + s);
                        return s;
                    }
                }

                // Map 类型 - 遍历所有值查找 URL
                if (val instanceof java.util.Map) {
                    java.util.Map<?, ?> map = (java.util.Map<?, ?>) val;
                    if (!map.isEmpty()) {
                        FileLog.d(TAG, "  ASC Map " + fieldName + " size=" + map.size());
                        for (java.util.Map.Entry<?, ?> entry : map.entrySet()) {
                            Object v = entry.getValue();
                            if (v instanceof String) {
                                String sv = (String) v;
                                if (sv.startsWith("http://") || sv.startsWith("https://")) {
                                    FileLog.i(TAG, "Found URL in Map " + fieldName + "[" + entry.getKey() + "]: " + sv);
                                    return sv;
                                }
                            } else if (v != null) {
                                // 检查嵌套对象的 String 字段
                                FileLog.d(TAG, "    " + fieldName + "[" + entry.getKey() + "] = "
                                        + v.getClass().getSimpleName());
                                for (Field nf : v.getClass().getDeclaredFields()) {
                                    if (nf.getType() == String.class) {
                                        nf.setAccessible(true);
                                        String nv = (String) nf.get(v);
                                        if (nv != null && (nv.startsWith("http://") || nv.startsWith("https://"))) {
                                            FileLog.i(TAG, "Found URL in " + fieldName + "[" + entry.getKey()
                                                    + "]." + nf.getName() + ": " + nv);
                                            return nv;
                                        }
                                        if (nv != null && !nv.isEmpty() && nv.length() < 300) {
                                            FileLog.d(TAG, "      " + nf.getName() + " = " + nv);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "extractAudioUrlFromASC failed", t);
        }
        return null;
    }

    /**
     * 从 ASC 的 Map f 提取正在播放的应用包名
     */
    private static String extractPackageNameFromASC(Object asc) {
        if (asc == null) return null;
        try {
            for (Field f : asc.getClass().getDeclaredFields()) {
                if (!java.util.Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object val = f.get(asc);
                if (!(val instanceof java.util.Map)) continue;
                java.util.Map<?, ?> map = (java.util.Map<?, ?>) val;
                if (map.isEmpty()) continue;
                // 检查 value 是否包含 packageName
                for (Object v : map.values()) {
                    if (v == null) continue;
                    for (Field nf : v.getClass().getDeclaredFields()) {
                        if (nf.getType() == String.class && nf.getName().contains("PACKAGE")) {
                            nf.setAccessible(true);
                            String pkg = (String) nf.get(v);
                            if (pkg != null && !pkg.isEmpty()) {
                                FileLog.i(TAG, "Found package in " + f.getName() + ": " + pkg);
                                return pkg;
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "extractPackageNameFromASC failed", t);
        }
        return null;
    }

    /**
     * 通过 MediaSessionManager 获取当前播放的媒体 URI
     * 需要 android.permission.MEDIA_CONTENT_CONTROL 或 NotificationListener
     */
    private static String getMediaSessionUri(String packageName) {
        try {
            // 获取 application context
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object app = atClass.getMethod("currentApplication").invoke(null);
            if (app == null) return null;
            android.content.Context ctx = (android.app.Application) app;

            // 使用 MediaSessionManager 获取活跃 session
            android.media.session.MediaSessionManager msm = (android.media.session.MediaSessionManager)
                    ctx.getSystemService(android.content.Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;

            java.util.List<android.media.session.MediaController> controllers = msm.getActiveSessions(null);
            for (android.media.session.MediaController mc : controllers) {
                String pkg = mc.getPackageName();
                FileLog.d(TAG, "Active session: " + pkg);
                if (packageName != null && packageName.equals(pkg)) {
                    android.media.MediaMetadata metadata = mc.getMetadata();
                    if (metadata != null) {
                        // 尝试获取 URI
                        String uri = metadata.getString("android.media.metadata.MEDIA_URI");
                        if (uri != null) {
                            FileLog.i(TAG, "Got MEDIA_URI from session: " + uri);
                            return uri;
                        }
                        // 尝试 ART_URI
                        String artUri = metadata.getString("android.media.metadata.ART_URI");
                        FileLog.d(TAG, "ART_URI: " + artUri);
                        // 尝试 DISPLAY_TITLE
                        String title = metadata.getString("android.media.metadata.DISPLAY_TITLE");
                        FileLog.d(TAG, "DISPLAY_TITLE: " + title);
                    }

                    // 尝试从 PlaybackState 获取
                    android.media.session.PlaybackState state = mc.getPlaybackState();
                    if (state != null) {
                        FileLog.d(TAG, "PlaybackState: " + state.getState());
                        // 检查 extras
                        android.os.Bundle extras = state.getExtras();
                        if (extras != null) {
                            for (String key : extras.keySet()) {
                                Object v = extras.get(key);
                                if (v instanceof String) {
                                    String sv = (String) v;
                                    if (sv.startsWith("http://") || sv.startsWith("https://")) {
                                        FileLog.i(TAG, "Found URL in PlaybackState extras[" + key + "]: " + sv);
                                        return sv;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 如果没找到匹配的 session，检查所有 session
            if (packageName == null && !controllers.isEmpty()) {
                android.media.session.MediaController mc = controllers.get(0);
                android.media.MediaMetadata metadata = mc.getMetadata();
                if (metadata != null) {
                    String uri = metadata.getString("android.media.metadata.MEDIA_URI");
                    if (uri != null) {
                        FileLog.i(TAG, "Got MEDIA_URI from first session: " + uri);
                        return uri;
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "getMediaSessionUri failed: " + t.getMessage());
        }
        return null;
    }

    /**
     */
    private static String extractMediaMetadata(Object circulateParam, ClassLoader classLoader) {
        try {
            Class<?> cpClass = circulateParam.getClass();
            for (Field f : cpClass.getDeclaredFields()) {
                f.setAccessible(true);
                Object val = f.get(circulateParam);
                if (val instanceof String && ((String) val).contains("DIDL-Lite")) {
                    return (String) val;
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "extractMediaMetadata failed", t);
        }
        return "";
    }

    private static String getControlUrl(ESP32DeviceConfig config) {
        // 优先从 SSDP 发现的 IP
        if (sRealIp != null) {
            return "http://" + sRealIp + ":" + sRealPort + "/upnp/control/avtransport";
        }
        // 尝试从 CirculateDeviceManager 缓存读取真实 IP
        try {
            Class<?> cdmClass = Class.forName("com.miui.circulate.api.service.o");
            Object cdm = cdmClass.getDeclaredMethod("h").invoke(null);
            if (cdm != null) {
                for (java.lang.reflect.Field f : cdmClass.getDeclaredFields()) {
                    if (java.util.Map.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object val = f.get(cdm);
                        if (val instanceof java.util.Map) {
                            java.util.Map<?, ?> map = (java.util.Map<?, ?>) val;
                            Object device = map.get(config.uid);
                            if (device != null) {
                                java.lang.reflect.Field ipMapField = device.getClass().getField("ipMap");
                                Object ipMap = ipMapField.get(device);
                                if (ipMap instanceof java.util.Map) {
                                    Object realIp = ((java.util.Map<?, ?>) ipMap).get("default");
                                    if (realIp instanceof String && !realIp.equals("192.168.4.1")) {
                                        FileLog.i(TAG, "Got real IP from cache: " + realIp);
                                        return "http://" + realIp + ":" + config.port + "/upnp/control/avtransport";
                                    }
                                }
                            }
                            break;  // 只检查第一个 Map 字段
                        }
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.d(TAG, "getControlUrl cache lookup: " + t.getMessage());
        }
        return "http://" + config.ip + ":" + config.port + "/upnp/control/avtransport";
    }

    /**
     * 发送 DLNA SOAP 命令到 ESP32
     * SetAVTransportURI → Play
     */
    private static void sendDlnaPlay(ESP32DeviceConfig config, String url, String metadata) {
        new Thread(() -> {
            try {
                String controlUrl = getControlUrl(config);

                if (url != null) {
                    // 1. SetAVTransportURI
                    String setUriSoap = buildSetAVTransportURISoap(url, metadata);
                    String setUriResponse = sendSoap(controlUrl,
                            "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                            setUriSoap);
                    FileLog.i(TAG, "SetAVTransportURI response: " + setUriResponse);
                }

                // 2. Play
                String playSoap = buildPlaySoap();
                String playResponse = sendSoap(controlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1#Play",
                        playSoap);
                FileLog.i(TAG, "Play response: " + playResponse);

            } catch (Throwable t) {
                FileLog.e(TAG, "DLNA play failed", t);
            }
        }).start();
    }

    /**
     * 发送 DLNA Stop 命令
     */
    private static void sendDlnaStop(ESP32DeviceConfig config) {
        new Thread(() -> {
            try {
                String controlUrl = getControlUrl(config);
                String soap = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                        + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                        + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                        + "<s:Body>"
                        + "<u:Stop xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                        + "<InstanceID>0</InstanceID>"
                        + "</u:Stop>"
                        + "</s:Body></s:Envelope>";
                String response = sendSoap(controlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1#Stop", soap);
                FileLog.i(TAG, "Stop response: " + response);
            } catch (Throwable t) {
                FileLog.e(TAG, "DLNA stop failed", t);
            }
        }).start();
    }

    /**
     * 发送 DLNA Pause 命令
     */
    private static void sendDlnaPause(ESP32DeviceConfig config) {
        new Thread(() -> {
            try {
                String controlUrl = getControlUrl(config);
                String soap = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                        + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                        + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                        + "<s:Body>"
                        + "<u:Pause xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                        + "<InstanceID>0</InstanceID>"
                        + "</u:Pause>"
                        + "</s:Body></s:Envelope>";
                String response = sendSoap(controlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1#Pause", soap);
                FileLog.i(TAG, "Pause response: " + response);
            } catch (Throwable t) {
                FileLog.e(TAG, "DLNA pause failed", t);
            }
        }).start();
    }

    /**
     * 在后台启动 DLNA 流（不阻塞 hook 线程）
     * 先尝试从 ASC 获取音频 URL，找不到则启动 REMOTE_SUBMIX
     * 等待 SSDP 发现真实 IP 后再发送 DLNA 命令
     */
    private static void startDlnaStreamInBackground(Object asc, ESP32DeviceConfig config, ClassLoader classLoader) {
        new Thread(() -> {
            try {
                // 快速路径: mDNS 通常在 2-5s 内已发现设备，sRealIp 已有值
                if (sRealIp == null) {
                    // 慢路径: 等待发现，200ms 轮询，最多 5s
                    for (int i = 0; i < 25 && sRealIp == null; i++) {
                        Thread.sleep(200);
                    }
                }
                Log.i(TAG, "BG: Real IP=" + sRealIp + (sRealIp != null ? " (fast)" : " (waited)"));
                FileLog.i(TAG, "BG: Real IP=" + sRealIp);

                // 如果 sRealIp 还没拿到，尝试从 CDI 的 ipMap 读（立即尝试，不等）
                if (sRealIp == null) {
                    try {
                        Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
                        Object cdm = cdmClass.getDeclaredMethod("h").invoke(null);
                        Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");
                        for (java.lang.reflect.Field f : cdmClass.getDeclaredFields()) {
                            if (java.util.Map.class.isAssignableFrom(f.getType())) {
                                f.setAccessible(true);
                                Object val = f.get(cdm);
                                if (val instanceof java.util.Map) {
                                    Object device = ((java.util.Map<?, ?>) val).get(config.uid);
                                    if (device != null) {
                                        java.lang.reflect.Field ipMapField = cdiClass.getField("ipMap");
                                        Object ipMap = ipMapField.get(device);
                                        if (ipMap instanceof java.util.Map) {
                                            Object realIp = ((java.util.Map<?, ?>) ipMap).get("default");
                                            if (realIp instanceof String && !realIp.equals("192.168.4.1")) {
                                                sRealIp = (String) realIp;
                                                FileLog.i(TAG, "BG: Got IP from CDI ipMap: " + sRealIp);
                                            }
                                        }
                                    }
                                    break;
                                }
                            }
                        }
                    } catch (Throwable t) {
                        FileLog.d(TAG, "BG: CDI ipMap lookup: " + t.getMessage());
                    }
                }

                String audioUrl = asc != null ? deepSearchUrl(asc, 0) : null;
                Log.i(TAG, "BG: Deep search URL=" + audioUrl);
                FileLog.i(TAG, "BG: Deep search URL=" + audioUrl);
                String pkg = asc != null ? extractPackageNameFromASC(asc) : null;
                String mediaUrl = getMediaSessionUri(pkg);
                Log.i(TAG, "BG: MediaSession url=" + mediaUrl);
                FileLog.i(TAG, "BG: MediaSession url=" + mediaUrl);
                String url = audioUrl != null ? audioUrl : mediaUrl;
                if (url != null) {
                    Log.i(TAG, "BG: Sending DLNA play: " + url);
                    FileLog.i(TAG, "BG: Sending DLNA play: " + url);
                    sendDlnaPlay(config, url, "");
                    // 也启动健康检测（直接 URL 场景也需要检测设备在线）
                    startHealthMonitor(config);
                } else {
                    Log.i(TAG, "BG: No URL, starting REMOTE_SUBMIX...");
                    FileLog.i(TAG, "BG: No URL, starting REMOTE_SUBMIX...");
                    String streamUrl = AudioStreamService.start();
                    if (streamUrl != null) {
                        // 注册流断开回调：ESP32 断网/重启时自动重置 UI
                        AudioStreamService.setOnAllClientsDisconnected(() -> {
                            if (sStreamDisconnectCb != null) {
                                sStreamDisconnectCb.run();
                                sStreamDisconnectCb = null;
                            }
                        });
                        Log.i(TAG, "BG: Streaming: " + streamUrl);
                        FileLog.i(TAG, "BG: Streaming: " + streamUrl);
                        sendDlnaPlay(config, streamUrl, "");
                        // 启动健康检测: ESP32 断电/断网时自动断开并重置 UI
                        startHealthMonitor(config);
                    } else {
                        Log.e(TAG, "BG: AudioStreamService failed");
                        FileLog.e(TAG, "BG: AudioStreamService failed");
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "BG: DLNA stream failed", t);
                FileLog.e(TAG, "BG: DLNA stream failed", t);
            }
        }, "dlna-stream").start();
    }

    /**
     * 通知 UI 设备已连接
     * 核心策略: 调用 CirculateDeviceManager.t(CDI, CSI) 触发 UI 更新
     * o.t() 是设备状态变化的入口，调用它会通知 MainFragment → DeviceContentManager → UI 卡片
     */
    private static void notifyUIConnected(
            Object asc,
            Object cdi,
            Class<?> cdiClass,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> csiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateServiceInfo");
            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");

            // 1. 设置 connectState = 2 (CONNECTED) 在 CirculateServiceInfo 上
            java.util.Set<?> services = (java.util.Set<?>) cdiClass.getField("circulateServices").get(cdi);
            Object targetService = null;
            for (Object service : services) {
                int protocolType = csiClass.getField("protocolType").getInt(service);
                if (protocolType == 65536) {
                    csiClass.getField("connectState").set(service, 2);
                    targetService = service;
                    Log.i(TAG, "Set connectState=CONNECTED");
                    FileLog.i(TAG, "Set connectState=CONNECTED");
                    break;
                }
            }
            if (targetService == null) {
                Log.w(TAG, "No MiPlay Audio service found on CDI");
                FileLog.w(TAG, "No MiPlay Audio service found on CDI");
                return;
            }

            // 2. 调用 CirculateDeviceManager.t(CDI, CSI) 通知 UI
            Object cdm = cdmClass.getDeclaredMethod("h").invoke(null);
            if (cdm != null) {
                java.lang.reflect.Method tMethod = cdmClass.getDeclaredMethod("t", cdiClass, csiClass);
                tMethod.invoke(cdm, cdi, targetService);
                Log.i(TAG, "Called CDM.t() to notify UI");
                FileLog.i(TAG, "Called CDM.t() to notify UI");
            } else {
                Log.w(TAG, "CDM singleton is null");
                FileLog.w(TAG, "CDM singleton is null");
            }
        } catch (Throwable t) {
            Log.w(TAG, "notifyUIConnected: " + t.getMessage());
            FileLog.w(TAG, "notifyUIConnected: " + t.getMessage());
        }
    }

    /**
     * 通知连接状态变化（circulateService hook 使用）
     */
    private static void simulateConnected(
            XposedInterface.Chain chain,
            ClassLoader classLoader,
            ESP32DeviceConfig config,
            Object targetDevice
    ) {
        try {
            Class<?> csiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateServiceInfo");
            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");

            java.util.Set<?> services = (java.util.Set<?>) cdiClass.getField("circulateServices").get(targetDevice);
            for (Object service : services) {
                int protocolType = csiClass.getField("protocolType").getInt(service);
                if (protocolType == 65536) {
                    csiClass.getField("connectState").set(service, 2);
                    FileLog.i(TAG, "Set connectState=CONNECTED for ESP32");
                    Object proxy = chain.getThisObject();
                    if (proxy != null) {
                        notifyConnectState(proxy, classLoader, 2, targetDevice, service);
                    }
                    break;
                }
            }
        } catch (Throwable t) {
            FileLog.e(TAG, "simulateConnected failed", t);
        }
    }

    /**
     * 通知连接状态变化（circulateService hook 使用）
     */
    private static void notifyConnectState(
            Object proxy,
            ClassLoader classLoader,
            int state,
            Object deviceInfo,
            Object serviceInfo
    ) {
        try {
            // g.f11877a 是回调接口 (com.miui.circulate.api.protocol.impl.b)
            Class<?> proxyClass = proxy.getClass();
            for (Field f : proxyClass.getDeclaredFields()) {
                f.setAccessible(true);
                Object val = f.get(proxy);
                if (val != null) {
                    // 找到回调接口，调用 a(state, deviceInfo, serviceInfo)
                    for (Method m : val.getClass().getMethods()) {
                        if (m.getParameterCount() == 3
                                && m.getParameterTypes()[0] == int.class) {
                            m.invoke(val, state, deviceInfo, serviceInfo);
                            FileLog.i(TAG, "Notified connect state: " + state);
                            return;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "notifyConnectState failed", t);
        }
    }

    /**
     * 递归搜索对象中的回调接口并通知连接状态
     * 查找签名: a(int, CirculateDeviceInfo, CirculateServiceInfo)
     * 搜索深度限制 3 层，避免遍历整个对象图
     */
    private static boolean findCallbackAndNotify(
            Object obj, int state, Object cdi, Object service, String fieldName, int depth
    ) {
        if (obj == null || depth > 3) return false;
        String indent = "  ".repeat(depth + 1);
        String cn = obj.getClass().getName();
        Log.d(TAG, indent + "search[" + depth + "] " + fieldName + " → " + cn.substring(cn.lastIndexOf('.') + 1));
        FileLog.d(TAG, indent + "search[" + depth + "] " + fieldName + " → " + cn);

        // 跳过系统类型
        if (cn.startsWith("android.") || cn.startsWith("java.") || cn.startsWith("javax.")) {
            return false;
        }

        // 检查当前对象是否有 (int, ?, ?) 方法
        try {
            for (Method m : obj.getClass().getMethods()) {
                if (m.getParameterCount() == 3
                        && m.getParameterTypes()[0] == int.class) {
                    Log.i(TAG, ">>> FOUND callback: " + cn + "." + m.getName()
                            + "(int, " + m.getParameterTypes()[1].getSimpleName()
                            + ", " + m.getParameterTypes()[2].getSimpleName() + ")");
                    FileLog.i(TAG, ">>> FOUND callback: " + cn + "." + m.getName());
                    m.invoke(obj, state, cdi, service);
                    Log.i(TAG, ">>> Notified via " + fieldName + "." + m.getName()
                            + "(depth=" + depth + ")");
                    FileLog.i(TAG, ">>> Notified via " + fieldName + "." + m.getName()
                            + "(depth=" + depth + ")");
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, indent + "invoke failed: " + t.getMessage());
            FileLog.w(TAG, indent + "invoke failed: " + t.getMessage());
        }

        // 递归搜索子字段
        try {
            for (java.lang.reflect.Field f : obj.getClass().getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (ft.isPrimitive() || ft == String.class || ft == Integer.class
                        || ft == Long.class || ft == Boolean.class || ft == Float.class
                        || ft == Double.class || ft == Byte.class || ft == Short.class
                        || ft == Character.class) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val != null) {
                        boolean found = findCallbackAndNotify(
                                val, state, cdi, service, f.getName(), depth + 1);
                        if (found) return true;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}

        return false;
    }

    // DLNA SOAP 构建方法
    private static String buildSetAVTransportURISoap(String url, String metadata) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>"
                + "<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                + "<InstanceID>0</InstanceID>"
                + "<CurrentURI>" + escapeXml(url) + "</CurrentURI>"
                + "<CurrentURIMetaData>" + escapeXml(metadata) + "</CurrentURIMetaData>"
                + "</u:SetAVTransportURI>"
                + "</s:Body></s:Envelope>";
    }

    private static String buildPlaySoap() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>"
                + "<u:Play xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                + "<InstanceID>0</InstanceID>"
                + "<Speed>1</Speed>"
                + "</u:Play>"
                + "</s:Body></s:Envelope>";
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    /**
     * 发送 SOAP 请求
     */
    private static String sendSoap(String url, String soapAction, String body) {
        try {
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "text/xml; charset=utf-8");
            conn.setRequestProperty("SOAPAction", "\"" + soapAction + "\"");
            conn.setDoOutput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);

            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            conn.getOutputStream().write(bytes);

            int code = conn.getResponseCode();
            java.io.InputStream is = code < 400 ? conn.getInputStream() : conn.getErrorStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            conn.disconnect();

            return code + ": " + bos.toString("UTF-8");
        } catch (Throwable t) {
            FileLog.e(TAG, "SOAP request failed: " + url, t);
            return "ERROR: " + t.getMessage();
        }
    }
}
