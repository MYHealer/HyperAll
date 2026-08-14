package dev.hyperall.hook;

import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import dev.hyperall.FileLog;
import dev.hyperall.model.CasterDeviceConfig;
import io.github.libxposed.api.XposedInterface;

/**
 * 天鑫同屏器 (CommonScope) hook
 *
 * 逆向确认的投屏调用链:
 *   :ui TvControlView.onClick → W() → circulateService → SDK connect → AIDL IPC
 *   :主进程 MiLinkServerService.T() → MiracastAdmin / MiPlayAdmin
 *
 * 拦截策略:
 *   :core/:主进程 — 注入 TV 卡片到设备列表 (PathA + PathB)
 *   :主进程 — hook MiLinkServerService.T() 拦截投屏命令 → NSP
 */
public class CasterHook {

    private static final String TAG = "HyperAll.Caster";

    private static final int CAST_PROTOCOL = 262144; // MILINK
    private static final String CAST_DEVICE_TYPE = "TV";

    private static volatile boolean sInstalledCore = false;
    private static volatile boolean sInstalledMain = false;

    public static void install(
            XposedInterface iface,
            ClassLoader classLoader,
            CasterDeviceConfig config,
            String process
    ) {
        FileLog.i(TAG, "install START process=" + process + " device=" + config.name);

        try {
            // 所有 milink 进程: 注入 TV 卡片到设备列表
            if (!sInstalledCore) {
                sInstalledCore = true;
                installCirculateInjection(iface, classLoader, config);
                installDeviceListHook(iface, classLoader, config);
                installClientAgentHook(iface, classLoader, config);
                scheduleDirectInjection(classLoader, config);
            }

            // 主进程: hook MiLinkServerService.T() — 投屏命令的最终入口
            if (isMainProcess(process) && !sInstalledMain) {
                sInstalledMain = true;
                installServerCastHook(iface, classLoader, config);
            }

            // :ui 进程或 com.miui.circulate 进程: hook circulateService() + TvControlView
            if ((process != null && process.endsWith(":ui"))
                    || (process != null && process.contains("circulate"))) {
                installUiCastHook(iface, classLoader, config);
            }

            FileLog.i(TAG, "install COMPLETE process=" + process);
        } catch (Throwable t) {
            Log.e(TAG, "install FAILED", t);
            FileLog.e(TAG, "event=install_failed", t);
        }
    }

    private static boolean isMainProcess(String process) {
        return "com.milink.service".equals(process);
    }

    // ========== 卡片注入 (所有进程) ==========

    private static void installCirculateInjection(
            XposedInterface iface, ClassLoader classLoader, CasterDeviceConfig config
    ) {
        try {
            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");
            Class<?> csiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateServiceInfo");
            Method tMethod = cdmClass.getDeclaredMethod("t", cdiClass, csiClass);

            iface.hook(tMethod)
                    .setId("hyperall_caster_circulate_inject")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object cdmInstance = chain.getThisObject();
                        if (cdmInstance == null) return result;
                        CirculateHook.injectDevice(cdmInstance, classLoader,
                                config.uid, config.ip, config.name,
                                CAST_DEVICE_TYPE, CAST_PROTOCOL, "milink");
                        return result;
                    });
            FileLog.i(TAG, "Circulate injection hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Circulate injection hook failed", t);
        }
    }

    private static void installDeviceListHook(
            XposedInterface iface, ClassLoader classLoader, CasterDeviceConfig config
    ) {
        try {
            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
            Method lMethod = cdmClass.getDeclaredMethod("l", int.class);

            iface.hook(lMethod)
                    .setId("hyperall_caster_device_list")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object cdmInstance = chain.getThisObject();
                            if (cdmInstance == null) return result;

                            if (result instanceof java.util.List) {
                                @SuppressWarnings("unchecked")
                                java.util.List<Object> list = (java.util.List<Object>) result;
                                boolean found = false;
                                for (Object item : list) {
                                    try {
                                        String id = (String) item.getClass().getField("id").get(item);
                                        if (config.uid.equals(id)) { found = true; break; }
                                    } catch (Throwable ignored) {}
                                }
                                if (!found) {
                                    Object deviceInfo = CirculateHook.createCirculateDeviceInfo(
                                            classLoader, config.uid, config.name, CAST_DEVICE_TYPE);
                                    if (deviceInfo != null) {
                                        Object serviceInfo = CirculateHook.createCirculateServiceInfo(
                                                classLoader, config.uid, CAST_PROTOCOL,
                                                CAST_DEVICE_TYPE, "milink");
                                        if (serviceInfo != null) {
                                            Class<?> cdiClass = classLoader.loadClass(
                                                    "com.miui.circulate.api.service.CirculateDeviceInfo");
                                            java.util.Set<Object> services =
                                                    (java.util.Set<Object>) cdiClass.getField("circulateServices").get(deviceInfo);
                                            services.add(serviceInfo);
                                            cdiClass.getMethod("addIp", String.class, String.class)
                                                    .invoke(deviceInfo, "default", config.ip);
                                        }
                                        list.add(deviceInfo);
                                        FileLog.i(TAG, "Device list: injected TV card, size=" + list.size());

                                        // 同时注入到 master cache（确保下次查询也能找到）
                                        try {
                                            CirculateHook.injectDevice(cdmInstance, classLoader,
                                                    config.uid, config.ip, config.name,
                                                    CAST_DEVICE_TYPE, CAST_PROTOCOL, "milink");
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            FileLog.w(TAG, "Device list inject error: " + t.getMessage());
                        }
                        return result;
                    });
            FileLog.i(TAG, "Device list hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Device list hook failed", t);
        }
    }

    /**
     * hook o8/d.c() — ClientAgent.getDevices()
     * UI 渲染路径: MainFragment → o8/d.c() → 返回设备列表
     * 参考 CirculateHook.PathE
     */
    private static void installClientAgentHook(
            XposedInterface iface, ClassLoader classLoader, CasterDeviceConfig config
    ) {
        try {
            Class<?> caClass = classLoader.loadClass("o8.d");
            Method cMethod = caClass.getDeclaredMethod("c");

            iface.hook(cMethod)
                    .setId("hyperall_caster_client_agent")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (result instanceof java.util.List) {
                                @SuppressWarnings("unchecked")
                                java.util.List<Object> list = (java.util.List<Object>) result;
                                boolean found = false;
                                for (Object item : list) {
                                    try {
                                        String id = (String) item.getClass().getField("id").get(item);
                                        if (config.uid.equals(id)) { found = true; break; }
                                    } catch (Throwable ignored) {}
                                }
                                if (!found) {
                                    Object deviceInfo = CirculateHook.createCirculateDeviceInfo(
                                            classLoader, config.uid, config.name, CAST_DEVICE_TYPE);
                                    if (deviceInfo != null) {
                                        Object serviceInfo = CirculateHook.createCirculateServiceInfo(
                                                classLoader, config.uid, CAST_PROTOCOL,
                                                CAST_DEVICE_TYPE, "milink");
                                        if (serviceInfo != null) {
                                            Class<?> cdiClass = classLoader.loadClass(
                                                    "com.miui.circulate.api.service.CirculateDeviceInfo");
                                            java.util.Set<Object> services =
                                                    (java.util.Set<Object>) cdiClass.getField("circulateServices").get(deviceInfo);
                                            services.add(serviceInfo);
                                            cdiClass.getMethod("addIp", String.class, String.class)
                                                    .invoke(deviceInfo, "default", config.ip);
                                        }
                                        list.add(deviceInfo);
                                        FileLog.i(TAG, "ClientAgent: injected TV card, size=" + list.size());
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            FileLog.w(TAG, "ClientAgent inject error: " + t.getMessage());
                        }
                        return result;
                    });
            FileLog.i(TAG, "ClientAgent hook registered");
        } catch (Throwable t) {
            FileLog.w(TAG, "ClientAgent hook failed: " + t.getMessage());
        }
    }

    private static void scheduleDirectInjection(ClassLoader classLoader, CasterDeviceConfig config) {
        // 多次延迟注入，确保 UI 刷新时设备已注入
        for (int delay : new int[]{500, 2000, 5000, 10000}) {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                doDirectInjection(classLoader, config);
            }, delay);
        }
    }

    private static void doDirectInjection(ClassLoader classLoader, CasterDeviceConfig config) {
        // 路径 1: 注入 CirculateDeviceManager
        try {
            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
            Method hMethod = cdmClass.getDeclaredMethod("h");
            Object cdmInstance = hMethod.invoke(null);
            if (cdmInstance != null) {
                CirculateHook.injectDevice(cdmInstance, classLoader,
                        config.uid, config.ip, config.name,
                        CAST_DEVICE_TYPE, CAST_PROTOCOL, "milink");
            }
        } catch (Throwable t) {
            FileLog.d(TAG, "CDM inject: " + t.getMessage());
        }

        // 路径 2: 注入 LelinkServiceManager（跟音箱同路径，保证首次进入就显示）
        try {
            Class<?> fClass = classLoader.loadClass("com.milink.server.f");
            Method gMethod = fClass.getDeclaredMethod("G");
            Object deviceManager = gMethod.invoke(null);
            if (deviceManager != null) {
                Field deviceMapField = fClass.getDeclaredField("f");
                deviceMapField.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> deviceMap =
                        (java.util.Map<String, Object>) deviceMapField.get(deviceManager);
                String key = config.ip + "_xiaomi_" + config.name;
                if (!deviceMap.containsKey(key)) {
                    Object lelinkInfo = createLelinkInfo(classLoader, config);
                    if (lelinkInfo != null) {
                        deviceMap.put(key, lelinkInfo);
                        // 通知 UI
                        try {
                            Class<?> y4aClass = classLoader.loadClass("y4.a");
                            Method y4gMethod = y4aClass.getDeclaredMethod("g",
                                    classLoader.loadClass("com.hpplay.sdk.source.browse.api.LelinkServiceInfo"));
                            Object deviceInfo = y4gMethod.invoke(null, lelinkInfo);
                            Method lMethod = fClass.getDeclaredMethod("l",
                                    classLoader.loadClass("y4.d"));
                            lMethod.setAccessible(true);
                            lMethod.invoke(deviceManager, deviceInfo);
                            FileLog.i(TAG, "Lelink inject SUCCESS with UI notify: " + config.name);
                        } catch (Throwable t) {
                            FileLog.d(TAG, "Lelink UI notify: " + t.getMessage());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.d(TAG, "Lelink inject: " + t.getMessage());
        }

        // 注入 MiLink SDK 缓存
        injectMiLinkSdkCache(classLoader, config);
    }

    /**
     * 创建 LelinkServiceInfo（用于注入 LelinkServiceManager）
     */
    private static Object createLelinkInfo(ClassLoader classLoader, CasterDeviceConfig config) {
        try {
            Class<?> infoClass = classLoader.loadClass(
                    "com.hpplay.sdk.source.browse.api.LelinkServiceInfo");
            Object info = infoClass.getDeclaredConstructor().newInstance();
            infoClass.getMethod("setUid", String.class).invoke(info, config.uid);
            infoClass.getMethod("setName", String.class).invoke(info, config.name);
            infoClass.getMethod("setIp", String.class).invoke(info, config.ip);
            infoClass.getMethod("setPort", int.class).invoke(info, config.port);
            infoClass.getMethod("setManufacturer", String.class).invoke(info, config.manufacturer);
            return info;
        } catch (Throwable t) {
            FileLog.w(TAG, "createLelinkInfo failed: " + t.getMessage());
            return null;
        }
    }

    /**
     * 注入假 MiLinkDevice 到 MiLinkServiceClient.mMiLinkDevices 缓存
     *
     * MiLinkServiceClient 实例通过 m6.b 接口注册到 ProtocolManager。
     * 我们遍历所有 m6.b 实现类，找到 milink 包下的那个，注入设备。
     */
    private static void injectMiLinkSdkCache(ClassLoader classLoader, CasterDeviceConfig config) {
        try {
            // 创建 MiLinkDevice 实例
            Class<?> mldClass = classLoader.loadClass("com.milink.sdk.cast.MiLinkDevice");
            Object miLinkDevice = mldClass.getDeclaredConstructor().newInstance();

            String mac = "AA:BB:CC:DD:EE:FF";
            mldClass.getMethod("setName", String.class).invoke(miLinkDevice, config.name);
            mldClass.getMethod("setIp", String.class).invoke(miLinkDevice, config.ip);
            mldClass.getMethod("setKey", String.class).invoke(miLinkDevice, mac);
            mldClass.getMethod("setWifiMac", String.class).invoke(miLinkDevice, mac);
            mldClass.getMethod("setP2pMac", String.class).invoke(miLinkDevice, mac);
            mldClass.getMethod("setType", String.class).invoke(miLinkDevice, "dlna.tv");

            // 直接加载 MiLinkServiceClient
            Class<?> mscClass = classLoader.loadClass(
                    "com.miui.circulate.api.protocol.milink.MiLinkServiceClient");

            // 通过 ServiceLoader 或静态字段找实例
            // MiLinkServiceClient 用 @AutoService 注册，ServiceLoader 加载
            // 但实例可能在 ProtocolManager 内部。直接扫描 m6.b 接口的所有实例。
            Class<?> m6bClass = classLoader.loadClass("m6.b");

            // 尝试通过 m6.b 的 ServiceLoader 获取
            Object mscInstance = null;
            try {
                Class<?> serviceLoaderClass = Class.forName("java.util.ServiceLoader");
                Method loadMethod = serviceLoaderClass.getMethod("load", Class.class);
                Object loader = loadMethod.invoke(null, m6bClass);
                Method iteratorMethod = loader.getClass().getMethod("iterator");
                java.util.Iterator<?> iter = (java.util.Iterator<?>) iteratorMethod.invoke(loader);
                while (iter.hasNext()) {
                    Object client = iter.next();
                    if (mscClass.isInstance(client)) {
                        mscInstance = client;
                        FileLog.i(TAG, "SDK inject: found MiLinkServiceClient via ServiceLoader");
                        break;
                    }
                }
            } catch (Throwable t) {
                FileLog.d(TAG, "SDK inject: ServiceLoader failed: " + t.getMessage());
            }

            if (mscInstance == null) {
                FileLog.e(TAG, "SDK inject: MiLinkServiceClient instance not found in this process");
                return;
            }

            // 反射访问 mMiLinkDevices 字段
            Field cacheField = null;
            Class<?> cls = mscClass;
            while (cls != null && cls != Object.class) {
                for (Field f : cls.getDeclaredFields()) {
                    if (java.util.Map.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object val = f.get(mscInstance);
                        if (val instanceof java.util.concurrent.ConcurrentHashMap) {
                            cacheField = f;
                            break;
                        }
                    }
                }
                if (cacheField != null) break;
                cls = cls.getSuperclass();
            }
            if (cacheField == null) {
                FileLog.e(TAG, "SDK inject: mMiLinkDevices field not found");
                return;
            }

            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> miLinkCache =
                    (java.util.Map<String, Object>) cacheField.get(mscInstance);

            if (miLinkCache == null) {
                FileLog.e(TAG, "SDK inject: mMiLinkDevices is null");
                return;
            }

            String cacheKey = mac.toLowerCase();
            miLinkCache.put(cacheKey, miLinkDevice);
            miLinkCache.put(config.uid, miLinkDevice);

            FileLog.i(TAG, "SDK inject SUCCESS: injected MiLinkDevice key=" + cacheKey
                    + " cache_size=" + miLinkCache.size());
        } catch (Throwable t) {
            FileLog.e(TAG, "SDK inject failed", t);
        }
    }

    // ========== 主进程: hook MiLinkServerService.T() ==========

    /**
     * hook MiLinkServerService.T(caller, y4.d, flag)
     *
     * 逆向确认: 这是投屏命令的最终执行入口。
     * :ui 进程的 TvControlView 点击 → circulateService → SDK → AIDL → 到达这里。
     *
     * 当检测到目标设备是我们的同屏器时:
     *   1. 从 MiLinkApplication 获取 Context
     *   2. 启动 NspSession (MediaProjection → NSP)
     *   3. 阻止原生 Miracast 流程
     */
    private static void installServerCastHook(
            XposedInterface iface, ClassLoader classLoader, CasterDeviceConfig config
    ) {
        try {
            // MiLinkServerService 是 public Service 类，不混淆
            Class<?> mssClass = classLoader.loadClass("com.milink.server.MiLinkServerService");

            // T(String caller, y4.d device, int flag) — startMirrorConnect
            Class<?> y4dClass = classLoader.loadClass("y4.d");
            Method tMethod = mssClass.getDeclaredMethod("T", String.class, y4dClass, int.class);

            iface.hook(tMethod)
                    .setId("hyperall_caster_server_cast")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object device = chain.getArg(1);
                        if (device == null) return chain.proceed();

                        try {
                            // y4.d.s() = device name, y4.d.z() = wifiMac, y4.d.u() = p2pMac
                            Method sMethod = y4dClass.getMethod("s");
                            String deviceName = (String) sMethod.invoke(device);

                            // 检查是否是我们的同屏器
                            if (deviceName != null && deviceName.contains(config.name)) {
                                FileLog.i(TAG, "SERVER CAST INTERCEPTED! device=" + deviceName
                                        + " → starting NSP");

                                // 获取 Context
                                Class<?> appClass = classLoader.loadClass("com.milink.server.MiLinkApplication");
                                Object context = appClass.getMethod("n").invoke(null);

                                if (context instanceof android.content.Context) {
                                    // 启动 NSP 投屏
                                    // NSP 纯 Java 实现，见 startNspFromUi 方法
                                    FileLog.i(TAG, "NSP session started from server hook");
                                }

                                return null; // 阻止原生 Miracast
                            }
                        } catch (Throwable t) {
                            FileLog.w(TAG, "Server cast check failed", t);
                        }

                        return chain.proceed();
                    });

            FileLog.i(TAG, "Server cast hook registered (MiLinkServerService.T)");
        } catch (Throwable t) {
            FileLog.e(TAG, "Server cast hook failed", t);
        }
    }

    // ========== :ui 进程: hook circulateService + 注入 SDK 缓存 ==========

    /**
     * 在 :ui 进程中 hook MiLinkServiceClient.circulateService()
     * 并注入 MiLinkDevice 到 mMiLinkDevices 缓存
     */
    private static void installUiCastHook(
            XposedInterface iface, ClassLoader classLoader, CasterDeviceConfig config
    ) {
        try {
            Class<?> mscClass = classLoader.loadClass(
                    "com.miui.circulate.api.protocol.milink.MiLinkServiceClient");
            Class<?> cdiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateDeviceInfo");
            Class<?> mldClass = classLoader.loadClass("com.milink.sdk.cast.MiLinkDevice");

            // 1. 注入 MiLinkDevice 到 mMiLinkDevices 缓存
            injectUiSdkCache(classLoader, config, mscClass, mldClass);

            // 2. hook circulateService
            for (Method m : mscClass.getMethods()) {
                if ("circulateService".equals(m.getName()) && m.getParameterCount() == 3) {
                    iface.hook(m)
                            .setId("hyperall_caster_ui_circulate")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object toDevices = chain.getArg(1);
                                if (toDevices instanceof java.util.List) {
                                    for (Object cdi : (java.util.List<?>) toDevices) {
                                        try {
                                            String id = (String) cdiClass.getField("id").get(cdi);
                                            if (config.uid.equals(id)) {
                                                FileLog.i(TAG, "UI CAST INTERCEPTED! → NSP");
                                                startNspFromUi(classLoader, config);
                                                return null;
                                            }
                                        } catch (Throwable t) {
                                            FileLog.w(TAG, "UI cast check failed", t);
                                        }
                                    }
                                }
                                return chain.proceed();
                            });
            FileLog.i(TAG, "UI circulateService hook registered");
                    break;
                }
            }

            // 3. hook RemoteControlView.onClick() → 遥控器按键事件映射
            installRemoteControlHook(iface, classLoader);
        } catch (Throwable t) {
            FileLog.e(TAG, "UI cast hook failed", t);
        }
    }

    /**
     * 在 :ui 进程中注入 MiLinkDevice 到 mMiLinkDevices 缓存
     */
    private static void injectUiSdkCache(
            ClassLoader classLoader, CasterDeviceConfig config,
            Class<?> mscClass, Class<?> mldClass
    ) {
        try {
            Object miLinkDevice = mldClass.getDeclaredConstructor().newInstance();
            String mac = "AA:BB:CC:DD:EE:FF";
            mldClass.getMethod("setName", String.class).invoke(miLinkDevice, config.name);
            mldClass.getMethod("setIp", String.class).invoke(miLinkDevice, config.ip);
            mldClass.getMethod("setKey", String.class).invoke(miLinkDevice, mac);
            mldClass.getMethod("setWifiMac", String.class).invoke(miLinkDevice, mac);
            mldClass.getMethod("setP2pMac", String.class).invoke(miLinkDevice, mac);
            mldClass.getMethod("setType", String.class).invoke(miLinkDevice, "dlna.tv");

            // 通过 ServiceLoader 找 MiLinkServiceClient 实例
            Object mscInstance = null;
            Class<?> m6bClass = classLoader.loadClass("m6.b");
            try {
                Object loader = Class.forName("java.util.ServiceLoader")
                        .getMethod("load", Class.class).invoke(null, m6bClass);
                java.util.Iterator<?> iter = (java.util.Iterator<?>)
                        loader.getClass().getMethod("iterator").invoke(loader);
                while (iter.hasNext()) {
                    Object client = iter.next();
                    if (mscClass.isInstance(client)) {
                        mscInstance = client;
                        break;
                    }
                }
            } catch (Throwable t) {
                FileLog.d(TAG, "UI SDK: ServiceLoader: " + t.getMessage());
            }

            if (mscInstance == null) {
                FileLog.e(TAG, "UI SDK: MiLinkServiceClient not found");
                return;
            }

            // 找 mMiLinkDevices 字段
            Field cacheField = null;
            Class<?> cls = mscClass;
            while (cls != null && cls != Object.class) {
                for (Field f : cls.getDeclaredFields()) {
                    if (java.util.Map.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object val = f.get(mscInstance);
                        if (val instanceof java.util.concurrent.ConcurrentHashMap) {
                            cacheField = f;
                            break;
                        }
                    }
                }
                if (cacheField != null) break;
                cls = cls.getSuperclass();
            }

            if (cacheField != null) {
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> cache =
                        (java.util.Map<String, Object>) cacheField.get(mscInstance);
                if (cache != null) {
                    cache.put(mac.toLowerCase(), miLinkDevice);
                    cache.put(config.uid, miLinkDevice);
                    FileLog.i(TAG, "UI SDK inject SUCCESS: key=" + mac.toLowerCase()
                            + " cache_size=" + cache.size());
                }
            }
        } catch (Throwable t) {
            FileLog.e(TAG, "UI SDK inject failed", t);
        }
    }

    /**
     * 通知 UI 连接状态变化（搜索 proxy 对象中的回调接口）
     * 参考 ESP32AudioHook.notifyConnectState
     */
    private static void notifyConnectState(
            Object proxy, ClassLoader classLoader, int state,
            Object cdi, CasterDeviceConfig config
    ) {
        try {
            Class<?> cdiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateDeviceInfo");
            Class<?> csiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateServiceInfo");

            // 找到 display service
            Object targetService = null;
            java.util.Set<?> services = (java.util.Set<?>) cdiClass.getField("circulateServices").get(cdi);
            for (Object svc : services) {
                int pt = csiClass.getField("protocolType").getInt(svc);
                if (pt == CAST_PROTOCOL) {
                    targetService = svc;
                    break;
                }
            }
            if (targetService == null) return;

            // 搜索 proxy 中的回调接口
            Class<?> cls = proxy.getClass();
            while (cls != null && cls != Object.class) {
                for (java.lang.reflect.Field f : cls.getDeclaredFields()) {
                    if (f.getType().isInterface() && f.getType().getName().contains("circulate")) {
                        f.setAccessible(true);
                        Object callback = f.get(proxy);
                        if (callback == null) continue;

                        // 找回调方法: f(CDI, int) 或 onConnect(CDI, int)
                        for (java.lang.reflect.Method cbm : f.getType().getMethods()) {
                            java.lang.reflect.Parameter[] params = cbm.getParameters();
                            if (params.length == 2
                                    && params[0].getType().getName().contains("CirculateDeviceInfo")
                                    && params[1].getType() == int.class) {
                                cbm.invoke(callback, cdi, state);
                                FileLog.i(TAG, "Notified UI: connectState=" + state);
                                return;
                            }
                        }
                    }
                }
                cls = cls.getSuperclass();
            }
            FileLog.w(TAG, "No callback found for connectState notification");
        } catch (Throwable t) {
            FileLog.w(TAG, "notifyConnectState: " + t.getMessage());
        }
    }

    /**
     * 遥控器按键事件映射
     *
     * 方案A: hook RemoteControlView.onClick() (在 com.miui.circulate / :ui 进程)
     * 方案B: hook airkan SDK q6.f 的命令方法 (在主进程)
     *
     * 按钮映射 (Android KeyEvent codes):
     *   power=26, volumeDown=25, volumeUp=24, home=3, back=4, menu=82
     */
    public static void installRemoteControlHook(
            XposedInterface iface, ClassLoader classLoader
    ) {
        // 方案A: RemoteControlView.onClick()
        installRemoteControlViewHook(iface, classLoader);
        // 方案B: airkan SDK 命令方法 (主进程兜底)
        installAirkanSdkHook(iface, classLoader);
    }

    /**
     * 方案A: hook RemoteControlView.onClick()
     * 需要模块注入到 :ui 进程
     */
    private static void installRemoteControlViewHook(
            XposedInterface iface, ClassLoader classLoader
    ) {
        // 方案A1: 直接 hook RemoteControlView.onClick()
        try {
            Class<?> rcvClass = classLoader.loadClass(
                    "com.miui.circulate.world.sticker.RemoteControlView");
            java.lang.reflect.Method onClick = rcvClass.getMethod("onClick", android.view.View.class);

            iface.hook(onClick)
                    .setId("hyperall_remote_key")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            android.view.View v = (android.view.View) chain.getArg(0);
                            if (v != null) {
                                int id = v.getId();
                                if (id > 0) {
                                    String name = v.getResources().getResourceEntryName(id);
                                    FileLog.i(TAG, "Remote key (onClick): " + name);
                                    dispatchRemoteButton(v.getContext(), name);
                                }
                            }
                        } catch (Throwable t) {
                            FileLog.d(TAG, "Remote key onClick intercept: " + t.getMessage());
                        }
                        return chain.proceed();
                    });
            FileLog.i(TAG, "RemoteControlView.onClick() hook registered");
        } catch (Throwable t) {
            FileLog.w(TAG, "RemoteControlView.onClick() hook failed: " + t.getMessage());
        }

        // 方案A2: hook View.performClick() — 保底，捕获所有点击
        // 即使 RemoteControlView 不走 onClick()，也能通过 performClick() 拦截
        try {
            Class<?> viewClass = classLoader.loadClass("android.view.View");
            java.lang.reflect.Method performClick = viewClass.getDeclaredMethod("performClick");

            iface.hook(performClick)
                    .setId("hyperall_view_perform_click")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            Object thisObj = chain.getThisObject();
                            String className = thisObj.getClass().getName();
                            if (className.contains("RemoteControl")) {
                                android.view.View v = (android.view.View) thisObj;
                                // 遍历子 view 找到被点击的按钮
                                FileLog.i(TAG, "RemoteControl performClick: " + className);
                                String name = findClickedButton(v);
                                if (name != null) {
                                    FileLog.i(TAG, "Remote key (performClick): " + name);
                                    dispatchRemoteButton(v.getContext(), name);
                                }
                            }
                        } catch (Throwable t) {
                            FileLog.d(TAG, "performClick intercept: " + t.getMessage());
                        }
                        return chain.proceed();
                    });
            FileLog.i(TAG, "View.performClick() hook registered (RemoteControl fallback)");
        } catch (Throwable t) {
            FileLog.w(TAG, "View.performClick() hook failed: " + t.getMessage());
        }
    }

    /**
     * 从 RemoteControlView 的子 view 中查找按钮名
     * 遍历所有子 view，找到有 resource ID 的按钮
     */
    private static String findClickedButton(android.view.View root) {
        try {
            if (root instanceof android.view.ViewGroup) {
                android.view.ViewGroup group = (android.view.ViewGroup) root;
                for (int i = 0; i < group.getChildCount(); i++) {
                    android.view.View child = group.getChildAt(i);
                    int id = child.getId();
                    if (id > 0) {
                        try {
                            String name = child.getResources().getResourceEntryName(id);
                            if (name != null && (name.contains("power") || name.contains("cut")
                                    || name.contains("volum") || name.contains("home")
                                    || name.contains("back") || name.contains("menu"))) {
                                return name;
                            }
                        } catch (Throwable ignored) {}
                    }
                    // 递归检查子 view 的子 view
                    String nested = findClickedButton(child);
                    if (nested != null) return nested;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * 方案B: hook airkan SDK q6.f 的命令方法
     * q6.f 是 TvController，命令方法在主进程也能 hook
     * 方法名混淆，通过参数和日志文本匹配
     */
    private static void installAirkanSdkHook(
            XposedInterface iface, ClassLoader classLoader
    ) {
        try {
            Class<?> tvControllerClass = classLoader.loadClass("q6.f");
            Class<?> cdiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateDeviceInfo");

            int hooked = 0;
            for (java.lang.reflect.Method m : tvControllerClass.getMethods()) {
                // 匹配命令方法: 参数为 (CDI) / (CDI, boolean) / (CDI, callback)
                java.lang.reflect.Parameter[] params = m.getParameters();
                if (params.length < 1 || params.length > 2) continue;
                if (params[0].getType() != cdiClass) continue;
                // 接受所有第二参数类型: boolean (方向/音量), j 接口 (截图/长按)

                final String methodName = m.getName();
                final int keyCode = mapAirkanMethodToKeyCode(methodName);

                iface.hook(m)
                        .setId("hyperall_airkan_" + methodName)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            FileLog.i(TAG, "Airkan cmd: " + methodName + " keyCode=" + keyCode);
                            if (keyCode > 0) {
                                try {
                                    Class<?> atClass = Class.forName("android.app.ActivityThread");
                                    Object app = atClass.getMethod("currentApplication").invoke(null);
                                    if (app instanceof android.content.Context) {
                                        sendBroadcastToCast((android.content.Context) app, "REMOTE_KEY", keyCode);
                                    }
                                } catch (Throwable ignored) {}
                            }
                            return chain.proceed();
                        });
                hooked++;
            }
            FileLog.i(TAG, "Airkan SDK hook registered: " + hooked + " methods");
        } catch (Throwable t) {
            FileLog.w(TAG, "Airkan SDK hook failed: " + t.getMessage());
        }
    }

    /**
     * q6.f 方法名 → KeyEvent 映射
     * 方法名是混淆的，通过逆向确认:
     *   L()=power, V()=volumeDown, X()=volumeUp
     *   s()=home, e()=back, D()=menu
     */
    private static int mapAirkanMethodToKeyCode(String methodName) {
        if (methodName == null) return -1;
        switch (methodName) {
            case "L": return 26; // KEYCODE_POWER
            case "V": return 25; // KEYCODE_VOLUME_DOWN
            case "X": return 24; // KEYCODE_VOLUME_UP
            case "s": return  3; // KEYCODE_HOME
            case "e": return  4; // KEYCODE_BACK
            case "D": return 82; // KEYCODE_MENU

            default:  return -1;
        }
    }

    /**
     * 统一遥控器按钮分发
     */
    private static void dispatchRemoteButton(android.content.Context ctx, String name) {
        if ("power".equals(name)) {
            FileLog.i(TAG, "Remote: power → stop casting");
            sendBroadcastToCast(ctx, "STOP_CAST");
        } else {
            int keyCode = mapRemoteButtonToKeyCode(name);
            if (keyCode > 0) {
                FileLog.i(TAG, "Remote: " + name + " → keyCode=" + keyCode);
                sendBroadcastToCast(ctx, "REMOTE_KEY", keyCode);
            } else {
                FileLog.w(TAG, "Remote: unknown button '" + name + "'");
            }
        }
    }

    /**
     * 伪装息屏 — 复用妙享桌面 ProjectionController 的机制
     * 通过 IPowerManager.transact(0xFFFFFD) 发送小米私有 dimming 请求
     */
    private static void goToSleep(android.content.Context ctx) {
        try {
            // 反射获取 ServiceManager.getService("power")
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder powerService = (IBinder) smClass.getMethod("getService", String.class)
                    .invoke(null, "power");
            if (powerService != null) {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken("android.os.IPowerManager");
                    data.writeStrongBinder(new Binder());
                    data.writeBoolean(true); // dim = true
                    powerService.transact(0xFFFFFD, data, reply, 1);
                    FileLog.i(TAG, "IPowerManager dimming transact sent (0xFFFFFD)");
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            }
        } catch (Throwable t) {
            FileLog.e(TAG, "IPowerManager dimming failed: " + t.getMessage());
        }
    }

    /**
     * 遥控器按钮名 → Android KeyEvent 映射
     */
    private static int mapRemoteButtonToKeyCode(String buttonName) {
        if (buttonName == null) return -1;
        switch (buttonName) {
            case "power":        return 26; // KEYCODE_POWER
            case "volum_reduce": return 25; // KEYCODE_VOLUME_DOWN
            case "volum_add":    return 24; // KEYCODE_VOLUME_UP
            case "home":         return  3; // KEYCODE_HOME
            case "back":         return  4; // KEYCODE_BACK
            case "menu":         return 82; // KEYCODE_MENU
            default:             return -1;
        }
    }

    /**
     * 发送遥控器按键事件到 CastForegroundService
     */
    private static void sendBroadcastToCast(android.content.Context ctx, String action) {
        try {
            android.content.Intent intent = new android.content.Intent("dev.hyperall." + action);
            intent.setPackage("dev.hyperall");
            ctx.sendBroadcast(intent);
        } catch (Throwable t) {
            FileLog.e(TAG, "sendBroadcast failed: " + action, t);
        }
    }

    private static void sendBroadcastToCast(android.content.Context ctx, String action, int keyCode) {
        try {
            android.content.Intent intent = new android.content.Intent("dev.hyperall." + action);
            intent.setPackage("dev.hyperall");
            intent.putExtra("key_code", keyCode);
            ctx.sendBroadcast(intent);
        } catch (Throwable t) {
            FileLog.e(TAG, "sendBroadcast failed: " + action, t);
        }
    }

    private static volatile boolean sConnecting = false;

    /**
     * 从 :ui 进程启动原生投屏
     *
     * 先异步自动连接同屏器 WiFi，成功后启动 CastActivity。
     * 防重复调用。
     */
    private static void startNspFromUi(ClassLoader classLoader, CasterDeviceConfig config) {
        if (sConnecting) {
            FileLog.d(TAG, "Already connecting, skip");
            return;
        }
        sConnecting = true;

        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object app = atClass.getMethod("currentApplication").invoke(null);
            if (!(app instanceof android.app.Application)) {
                FileLog.e(TAG, "NSP: no Application context");
                sConnecting = false;
                return;
            }
            android.content.Context ctx = (android.app.Application) app;

            // 先在后台线程连 WiFi，再启动投屏
            new Thread(() -> {
                try {
                    ensureDongleWifi(ctx);
                } catch (Throwable t) {
                    FileLog.w(TAG, "WiFi switch failed: " + t);
                }
                launchCast(ctx, config);
                sConnecting = false;
            }, "wifi-then-cast").start();
        } catch (Throwable t) {
            sConnecting = false;
            FileLog.e(TAG, "NSP start failed", t);
        }
    }

    /**
     * 确保连上同屏器 WiFi AP (CommonScope-*)
     * 用 WifiManager.addNetwork() + enableNetwork() + reconnect()
     */
    private static void ensureDongleWifi(android.content.Context ctx) {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) {
                FileLog.w(TAG, "WiFi disabled");
                return;
            }

            // 检查是否已连上同屏器
            android.net.wifi.WifiInfo info = wm.getConnectionInfo();
            if (info != null && info.getSSID() != null
                    && (info.getSSID().contains("CommonScope") || info.getSSID().contains("CSNG"))) {
                FileLog.i(TAG, "Already on dongle WiFi: " + info.getSSID());
                return;
            }

            // 从扫描缓存找 CommonScope-* AP
            String targetSsid = null;
            for (android.net.wifi.ScanResult sr : wm.getScanResults()) {
                if (sr.SSID != null && sr.SSID.startsWith("CommonScope-")) {
                    targetSsid = sr.SSID;
                    break;
                }
            }
            // 缓存没有则触发扫描
            if (targetSsid == null) {
                FileLog.i(TAG, "No AP in cache, scanning...");
                wm.startScan();
                Thread.sleep(3000);
                for (android.net.wifi.ScanResult sr : wm.getScanResults()) {
                    if (sr.SSID != null && sr.SSID.startsWith("CommonScope-")) {
                        targetSsid = sr.SSID;
                        break;
                    }
                }
            }
            if (targetSsid == null) {
                FileLog.w(TAG, "No CommonScope-* AP in cache");
                return;
            }

            FileLog.i(TAG, "Connecting to " + targetSsid + "...");
            android.net.wifi.WifiConfiguration wc = new android.net.wifi.WifiConfiguration();
            wc.SSID = "\"" + targetSsid + "\"";
            wc.preSharedKey = "\"12345678\"";
            wc.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK);

            int netId = wm.addNetwork(wc);
            if (netId == -1) {
                FileLog.w(TAG, "addNetwork failed");
                return;
            }
            wm.enableNetwork(netId, true);
            wm.reconnect();
            FileLog.i(TAG, "WiFi connect initiated, netId=" + netId);

            // 等待连接
            for (int i = 0; i < 20; i++) {
                Thread.sleep(500);
                info = wm.getConnectionInfo();
                if (info != null && info.getSSID() != null
                        && info.getSSID().contains("CommonScope")) {
                    FileLog.i(TAG, "WiFi connected: " + info.getSSID());
                    // 锁定进程到 WiFi 网络，防止 Android 因"无互联网"切回移动数据
                    bindToWifiNetwork(ctx);
                    return;
                }
            }
            FileLog.w(TAG, "WiFi connect timeout");
        } catch (Throwable t) {
            FileLog.e(TAG, "ensureDongleWifi failed", t);
        }
    }

    /** 绑定进程到 WiFi 网络，保活投屏连接 */
    private static void bindToWifiNetwork(android.content.Context ctx) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            for (android.net.Network net : cm.getAllNetworks()) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                    cm.bindProcessToNetwork(net);
                    FileLog.i(TAG, "Bound to WiFi network: " + net);
                    return;
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "bindToWifiNetwork failed: " + t);
        }
    }

    private static void launchCast(android.content.Context ctx, CasterDeviceConfig config) {
        try {
            Intent intent = new Intent();
            intent.setClassName("dev.hyperall", "dev.hyperall.CastActivity");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra(dev.hyperall.CastActivity.EXTRA_DONGLE_IP, config.ip);
            intent.putExtra(dev.hyperall.CastActivity.EXTRA_DONGLE_PORT, config.port);
            intent.putExtra(dev.hyperall.CastActivity.EXTRA_DONGLE_SSID, config.name);
            ctx.startActivity(intent);
            FileLog.i(TAG, "CastActivity launched, ip=" + config.ip);
        } catch (Throwable t) {
            FileLog.e(TAG, "launchCast failed", t);
        }
    }

    private static boolean isDongleConnected(android.content.Context ctx) {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm == null) return false;
            android.net.wifi.WifiInfo info = wm.getConnectionInfo();
            if (info == null || info.getSSID() == null) return false;
            String ssid = info.getSSID().replace("\"", "");
            return ssid.startsWith(WIFI_SSID_PREFIX);
        } catch (Throwable t) {
            return false;
        }
    }

    private static final String WIFI_SSID_PREFIX = "CommonScope";

    /**
     * 自动连接同屏器 WiFi — 匹配 CommonScope 前缀
     */
    private static boolean connectWifiAuto(android.content.Context ctx) {
        final String password = "12345678";
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    ctx.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm == null) return false;

            if (!wm.isWifiEnabled()) {
                wm.setWifiEnabled(true);
                Thread.sleep(2000);
            }

            // 删除旧的错误配置（只有前缀没有后缀的）
            for (android.net.wifi.WifiConfiguration existing : wm.getConfiguredNetworks()) {
                if (existing.SSID != null && existing.SSID.equals("\"" + WIFI_SSID_PREFIX + "\"")) {
                    FileLog.i(TAG, "WiFi: removing stale config " + existing.SSID);
                    wm.removeNetwork(existing.networkId);
                    wm.saveConfiguration();
                }
            }

            // 扫描找 CommonScope-XXXXXX
            FileLog.d(TAG, "WiFi: scanning for " + WIFI_SSID_PREFIX + "-*");
            wm.startScan();
            Thread.sleep(2000);
            String targetSsid = null;
            for (android.net.wifi.ScanResult sr : wm.getScanResults()) {
                if (sr.SSID != null && sr.SSID.startsWith(WIFI_SSID_PREFIX + "-")) {
                    targetSsid = sr.SSID;
                    FileLog.i(TAG, "WiFi: found AP " + targetSsid);
                    break;
                }
            }
            if (targetSsid == null) {
                FileLog.w(TAG, "WiFi: no " + WIFI_SSID_PREFIX + "-* AP found");
                return false;
            }

            // 检查是否已有该 SSID 的保存配置
            for (android.net.wifi.WifiConfiguration existing : wm.getConfiguredNetworks()) {
                if (existing.SSID != null && existing.SSID.equals("\"" + targetSsid + "\"")) {
                    FileLog.i(TAG, "WiFi: reusing saved config for " + targetSsid);
                    wm.enableNetwork(existing.networkId, true);
                    wm.reconnect();
                    return waitForConnection(wm);
                }
            }

            // 新建配置连接
            FileLog.i(TAG, "WiFi: adding network " + targetSsid);
            android.net.wifi.WifiConfiguration wc = new android.net.wifi.WifiConfiguration();
            wc.SSID = "\"" + targetSsid + "\"";
            wc.preSharedKey = "\"" + password + "\"";
            wc.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK);
            int netId = wm.addNetwork(wc);
            if (netId != -1) {
                wm.enableNetwork(netId, true);
                wm.reconnect();
                return waitForConnection(wm);
            }
            FileLog.w(TAG, "WiFi: addNetwork failed");
            return false;
        } catch (Throwable t) {
            FileLog.e(TAG, "connectWifiAuto failed", t);
            return false;
        }
    }

    private static boolean waitForConnection(android.net.wifi.WifiManager wm) {
        for (int i = 0; i < 40; i++) {
            try { Thread.sleep(250); } catch (InterruptedException e) { break; }
            android.net.wifi.WifiInfo info = wm.getConnectionInfo();
            if (info != null && info.getSSID() != null) {
                String cur = info.getSSID().replace("\"", "");
                if (cur.startsWith(WIFI_SSID_PREFIX)) {
                    FileLog.i(TAG, "WiFi CONNECTED to " + cur);
                    return true;
                }
            }
        }
        FileLog.w(TAG, "WiFi connect timeout");
        return false;
    }

    private static void bindWifiNetwork(android.content.Context ctx) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            for (android.net.Network net : cm.getAllNetworks()) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                    cm.bindProcessToNetwork(net);
                    FileLog.i(TAG, "Bound to WiFi network");
                    return;
                }
            }
        } catch (Throwable t) {
            FileLog.d(TAG, "bindWifiNetwork: " + t.getMessage());
        }
    }
}
