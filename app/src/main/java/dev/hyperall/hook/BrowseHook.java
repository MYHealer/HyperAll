package dev.hyperall.hook;

import android.util.Log;
import dev.hyperall.FileLog;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.hyperall.model.ESP32DeviceConfig;
import io.github.libxposed.api.XposedInterface;

/**
 * 多路注入 ESP32-S3 设备到 MiLink 设备列表。
 *
 * MiLink LeLink 设备发现链路:
 *   HPPlay SDK 扫描 → o9.a.b.onBrowse(list)       ← 路径1: 接口回调
 *     → o9.a.d.b(list)                            ← 路径2: 设备列表回调接口
 *       → ProtocolManager$d.b(list)               ← 路径3: 具体实现，存储设备列表
 *         → ProtocolManager.f10534m = list
 *           → UI 卡片更新
 *
 * 三路同时 hook，确保至少一条路径生效。
 */
public class BrowseHook {

    private static final String TAG = "HyperAll.BrowseHook";

    /**
     * 路径1: Hook IBrowseListener.onBrowse 接口
     * HPPlay SDK 在发现设备时调用此接口
     */
    public static void installBrowseListenerHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> browseListenerClass = classLoader.loadClass(
                    "com.hpplay.sdk.source.browse.api.IBrowseListener"
            );

            java.lang.reflect.Method onBrowseMethod = browseListenerClass.getDeclaredMethod(
                    "onBrowse", int.class, List.class
            );

            iface.hook(onBrowseMethod)
                    .setId("hyperall_browse_listener")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object statusObj = chain.getArg(0);
                        int status = statusObj instanceof Integer ? (int) statusObj : 0;
                        if (status != 1) return chain.proceed();

                        injectIntoList(chain, 1, classLoader, config, "IBrowseListener");
                        return chain.proceed();
                    });

            FileLog.i(TAG, "Hook1: IBrowseListener.onBrowse registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Hook1: IBrowseListener.onBrowse failed", t);
        }
    }

    /**
     * 路径2: Hook o9.a.d.b(List) 接口
     * 这是 LelinkController 向 ProtocolManager 上报设备列表的接口
     */
    public static void installDeviceListCallbackHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> deviceListCallback = classLoader.loadClass("o9.a$d");
            java.lang.reflect.Method onDeviceList = deviceListCallback.getDeclaredMethod("b", List.class);

            iface.hook(onDeviceList)
                    .setId("hyperall_device_list_callback")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        injectIntoList(chain, 0, classLoader, config, "o9.a.d.b");
                        return chain.proceed();
                    });

            FileLog.i(TAG, "Hook2: o9.a.d.b registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Hook2: o9.a.d.b failed", t);
        }
    }

    /**
     * 路径3: Hook ProtocolManager$d.b(List) 具体实现
     * 这是最终存储设备列表的地方，最可靠
     */
    public static void installProtocolManagerHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> pmD = classLoader.loadClass("com.milink.server.ProtocolManager$d");
            java.lang.reflect.Method onDeviceList = pmD.getDeclaredMethod("b", List.class);

            iface.hook(onDeviceList)
                    .setId("hyperall_protocol_manager")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        injectIntoList(chain, 0, classLoader, config, "ProtocolManager$d.b");
                        return chain.proceed();
                    });

            FileLog.i(TAG, "Hook3: ProtocolManager$d.b registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Hook3: ProtocolManager$d.b failed", t);
        }
    }

    /**
     * 路径4: Hook f.l0(List) - 设备列表处理入口（主动注入）
     * 每次 LeLink 设备列表更新时，主动注入 ESP32 设备。
     * 不依赖 HPPlay 是否发现设备。
     */
    public static void installDeviceManagerHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> fClass = classLoader.loadClass("com.milink.server.f");
            java.lang.reflect.Method l0Method = fClass.getDeclaredMethod("l0", List.class);

            iface.hook(l0Method)
                    .setId("hyperall_device_manager")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        injectIntoList(chain, 0, classLoader, config, "f.l0");
                        return chain.proceed();
                    });

            FileLog.i(TAG, "Hook4: f.l0(List) registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Hook4: f.l0(List) failed", t);
        }
    }

    /**
     * 路径5: 主动注入 - Hook ProtocolManager.t() 扫描启动
     * 每次设备扫描启动时，延迟注入 ESP32 设备。
     */
    public static void installProactiveInjectionHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> pmClass = classLoader.loadClass("com.milink.server.ProtocolManager");
            java.lang.reflect.Method tMethod = pmClass.getDeclaredMethod(
                    "t", String.class, int.class, int.class);

            iface.hook(tMethod)
                    .setId("hyperall_proactive_inject")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        chain.proceed();
                        // 延迟注入，等待扫描结果返回后注入 ESP32
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                            try {
                                Class<?> fClass = classLoader.loadClass("com.milink.server.f");
                                java.lang.reflect.Method gMethod = fClass.getDeclaredMethod("G");
                                Object deviceManager = gMethod.invoke(null);
                                if (deviceManager == null) return;

                                Object esp32Info = createLelinkServiceInfo(classLoader, config);
                                if (esp32Info == null) return;

                                java.util.ArrayList<Object> list = new java.util.ArrayList<>();
                                list.add(esp32Info);

                                java.lang.reflect.Method l0 = fClass.getDeclaredMethod("l0", List.class);
                                l0.setAccessible(true);
                                l0.invoke(deviceManager, list);
                                FileLog.i(TAG, "Proactive inject ESP32 via ProtocolManager.t(): " + config.name);
                            } catch (Throwable t) {
                                FileLog.e(TAG, "Proactive inject failed", t);
                            }
                        }, 5000);
                        return null;
                    });

            FileLog.i(TAG, "Hook5: ProtocolManager.t() proactive injection registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Hook5: ProtocolManager.t() proactive injection failed", t);
        }
    }

    /**
     * 从 chain 参数中取 List，注入 ESP32 设备
     */
    private static void injectIntoList(
            XposedInterface.Chain chain,
            int argIndex,
            ClassLoader classLoader,
            ESP32DeviceConfig config,
            String source
    ) {
        try {
            Object listObj = chain.getArg(argIndex);
            if (!(listObj instanceof List)) return;

            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) listObj;

            if (isESP32AlreadyPresent(list, config)) {
                FileLog.d(TAG, "ESP32 already in list from " + source + ", skip");
                return;
            }

            Object esp32Info = createLelinkServiceInfo(classLoader, config);
            if (esp32Info != null) {
                list.add(esp32Info);
                FileLog.i(TAG, "Injected ESP32 via " + source + ": " + config.name);
            }
        } catch (Throwable t) {
            FileLog.e(TAG, "injectIntoList failed from " + source, t);
        }
    }

    /**
     * 创建 LelinkServiceInfo
     */
    public static Object createLelinkServiceInfo(ClassLoader classLoader, ESP32DeviceConfig config) {
        try {
            Class<?> infoClass = classLoader.loadClass(
                    "com.hpplay.sdk.source.browse.api.LelinkServiceInfo"
            );
            Object info = infoClass.getDeclaredConstructor().newInstance();

            infoClass.getMethod("setUid", String.class).invoke(info, config.uid);
            infoClass.getMethod("setName", String.class).invoke(info, config.name);
            infoClass.getMethod("setIp", String.class).invoke(info, config.ip);
            infoClass.getMethod("setPort", int.class).invoke(info, config.port);
            infoClass.getMethod("setManufacturer", String.class).invoke(info, config.manufacturer);

            Object browserInfo = createBrowserInfo(classLoader, config);
            if (browserInfo != null) {
                infoClass.getMethod("updateByBrowseInfo", browserInfo.getClass())
                        .invoke(info, browserInfo);
            }

            return info;
        } catch (Throwable t) {
            FileLog.e(TAG, "createLelinkServiceInfo failed", t);
            return null;
        }
    }

    /**
     * 创建 BrowserInfo (TYPE_DLNA=3, CREATE_TYPE_BROADCAST=1)
     */
    public static Object createBrowserInfo(ClassLoader classLoader, ESP32DeviceConfig config) {
        try {
            Class<?> cls = classLoader.loadClass(
                    "com.hpplay.sdk.source.browse.data.BrowserInfo"
            );

            Object info = cls.getDeclaredConstructor(int.class, int.class)
                    .newInstance(3, 1);

            cls.getMethod("setIp", String.class).invoke(info, config.ip);
            cls.getMethod("setPort", int.class).invoke(info, config.port);
            cls.getMethod("setName", String.class).invoke(info, config.name);
            cls.getMethod("setUid", String.class).invoke(info, config.uid);

            Field extrasField = cls.getDeclaredField("extras");
            extrasField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, String> extras = (Map<String, String>) extrasField.get(info);
            if (extras == null) {
                extras = new HashMap<>();
                extrasField.set(info, extras);
            }
            extras.put("lelinkport", String.valueOf(config.port));
            extras.put("dlna_udn_uuid", config.uid);
            extras.put("feature", "getVolumeInfo");
            extras.put("manufacturer", config.manufacturer);

            return info;
        } catch (Throwable t) {
            FileLog.e(TAG, "createBrowserInfo failed", t);
            return null;
        }
    }

    /**
     * 通过 uid 去重
     */
    private static boolean isESP32AlreadyPresent(List<?> list, ESP32DeviceConfig config) {
        for (Object device : list) {
            try {
                Object uid = device.getClass().getMethod("getUid").invoke(device);
                if (uid instanceof String && config.uid.equals(uid)) return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }
}