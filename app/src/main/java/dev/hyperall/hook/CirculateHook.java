package dev.hyperall.hook;

import android.util.Log;
import dev.hyperall.FileLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

import dev.hyperall.model.ESP32DeviceConfig;
import io.github.libxposed.api.XposedInterface;

/**
 * Circulate 设备注入 - 注入 ESP32 到妙享中心设备列表
 *
 * 设备中心数据流:
 *   协议客户端发现设备 → CirculateDeviceManager.t(device, service) 缓存
 *   → 通知 MainFragment → DeviceContentManager → UI 卡片
 *
 * 注入策略:
 *   路径A: Hook CirculateDeviceManager.t() - 在设备缓存时注入 ESP32
 *   路径B: Hook CirculateDeviceManager.l() - 在 UI 查询设备列表时注入
 */
public class CirculateHook {

    private static final String TAG = "HyperAll.Circulate";

    /**
     * 路径A: Hook o.t(CirculateDeviceInfo, CirculateServiceInfo)
     * 每次有设备被发现并缓存时，趁机注入 ESP32
     */
    public static void installDeviceManagerHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            // o.java = CirculateDeviceManager
            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");
            Class<?> csiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateServiceInfo");

            // t(CirculateDeviceInfo, CirculateServiceInfo) - 设备发现/缓存
            Method tMethod = cdmClass.getDeclaredMethod("t", cdiClass, csiClass);

            iface.hook(tMethod)
                    .setId("hyperall_circulate_device_found")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // 先执行原始方法
                        Object result = chain.proceed();

                        // 获取 CirculateDeviceManager 单例 (this)
                        Object cdmInstance = chain.getThisObject();
                        if (cdmInstance == null) {
                            FileLog.w(TAG, "PathA: cdmInstance is null");
                            return result;
                        }

                        FileLog.i(TAG, "PathA: device found, injecting ESP32...");
                        injectIntoDeviceManager(cdmInstance, classLoader, config, "PathA");
                        return result;
                    });

            FileLog.i(TAG, "PathA: CirculateDeviceManager.t() hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "PathA: CirculateDeviceManager.t() hook failed", t);
        }
    }

    /**
     * 路径B: Hook o.l(int protocolType)
     * UI 查询设备列表时注入 ESP32
     * 关键: o.l() 返回新的 ArrayList，必须在返回值上注入，不能只改缓存
     */
    public static void installDeviceListHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");

            // l(int) - 获取指定协议的设备列表
            Method lMethod = cdmClass.getDeclaredMethod("l", int.class);

            iface.hook(lMethod)
                    .setId("hyperall_circulate_device_list")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // 先执行原始方法获取设备列表
                        Object result = chain.proceed();

                        // 获取 CirculateDeviceManager 单例 (this)
                        Object cdmInstance = chain.getThisObject();
                        if (cdmInstance == null) return result;

                        // 关键: 直接修改返回值，把 ESP32 加到列表里
                        if (result instanceof java.util.List) {
                            @SuppressWarnings("unchecked")
                            java.util.List<Object> list = (java.util.List<Object>) result;

                            // 检查是否已有 ESP32
                            boolean found = false;
                            for (Object item : list) {
                                try {
                                    String id = (String) item.getClass().getField("id").get(item);
                                    if (config.uid.equals(id)) {
                                        found = true;
                                        break;
                                    }
                                } catch (Throwable ignored) {}
                            }

                            if (!found) {
                                Object deviceInfo = createCirculateDeviceInfo(classLoader, config);
                                if (deviceInfo != null) {
                                    // 创建 service 并添加到 device
                                    Object serviceInfo = createCirculateServiceInfo(classLoader, config, 65536);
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
                                    // 详细日志：检查设备属性
                                    try {
                                        Class<?> cdiClass2 = classLoader.loadClass(
                                                "com.miui.circulate.api.service.CirculateDeviceInfo");
                                        String devType = (String) cdiClass2.getField("devicesType").get(deviceInfo);
                                        String devCat = (String) cdiClass2.getField("deviceCategory").get(deviceInfo);
                                        boolean hidden = cdiClass2.getField("isHideInCirculateWorld").getBoolean(deviceInfo);
                                        java.util.Set<?> svcs = (java.util.Set<?>) cdiClass2.getField("circulateServices").get(deviceInfo);
                                        FileLog.i(TAG, "PathB: ESP32 props: type=" + devType
                                                + " cat=" + devCat + " hidden=" + hidden
                                                + " services=" + (svcs != null ? svcs.size() : 0));
                                    } catch (Throwable t2) {
                                        FileLog.w(TAG, "PathB: prop dump failed", t2);
                                    }
                                    FileLog.i(TAG, "PathB: injected ESP32 into return list, size=" + list.size());

                                    // 同时注入缓存（供后续查询使用）
                                    injectIntoDeviceManager(cdmInstance, classLoader, config, "PathB");
                                }
                            }
                        }

                        return result;
                    });

            FileLog.i(TAG, "PathB: CirculateDeviceManager.l() hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "PathB: CirculateDeviceManager.l() hook failed", t);
        }
    }

    /**
     * 路径C: Hook o.m(List<Integer>) - 多协议设备列表查询
     * UI 通过 serviceManager.k().c() 最终调用 o.m(protocolList)
     * 直接修改返回值，把 ESP32 加到列表里
     */
    public static void installMultiProtocolListHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");

            // m(List) - 获取多协议设备列表
            Method mMethod = cdmClass.getDeclaredMethod("m", java.util.List.class);

            iface.hook(mMethod)
                    .setId("hyperall_circulate_multi_list")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();

                        Object cdmInstance = chain.getThisObject();
                        if (cdmInstance == null) return result;

                        if (result instanceof java.util.List) {
                            @SuppressWarnings("unchecked")
                            java.util.List<Object> list = (java.util.List<Object>) result;

                            boolean found = false;
                            for (Object item : list) {
                                try {
                                    String id = (String) item.getClass().getField("id").get(item);
                                    if (config.uid.equals(id)) {
                                        found = true;
                                        break;
                                    }
                                } catch (Throwable ignored) {}
                            }

                            if (!found) {
                                Object deviceInfo = createCirculateDeviceInfo(classLoader, config);
                                if (deviceInfo != null) {
                                    Object serviceInfo = createCirculateServiceInfo(classLoader, config, 65536);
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
                                    FileLog.i(TAG, "PathC: injected ESP32 into m() return list, size=" + list.size());

                                    injectIntoDeviceManager(cdmInstance, classLoader, config, "PathC");
                                }
                            }
                        }

                        return result;
                    });

            FileLog.i(TAG, "PathC: CirculateDeviceManager.m() hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "PathC: CirculateDeviceManager.m() hook failed", t);
        }
    }

    /**
     * 路径D: Hook g.k(List) - CirculateClientProxy.getDevices
     * 这是 UI 实际调用的入口: o8/d.c() → g.k(r.a()) → o.h().m(list)
     * 直接修改返回值
     */
    public static void installClientProxyHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> proxyClass = classLoader.loadClass("com.miui.circulate.api.service.g");
            java.lang.reflect.Method kMethod = proxyClass.getDeclaredMethod("k", java.util.List.class);

            iface.hook(kMethod)
                    .setId("hyperall_client_proxy_k")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();

                        if (result instanceof java.util.List) {
                            @SuppressWarnings("unchecked")
                            java.util.List<Object> list = (java.util.List<Object>) result;

                            boolean found = false;
                            for (Object item : list) {
                                try {
                                    String id = (String) item.getClass().getField("id").get(item);
                                    if (config.uid.equals(id)) {
                                        found = true;
                                        break;
                                    }
                                } catch (Throwable ignored) {}
                            }

                            if (!found) {
                                Object deviceInfo = createCirculateDeviceInfo(classLoader, config);
                                if (deviceInfo != null) {
                                    Object serviceInfo = createCirculateServiceInfo(classLoader, config, 65536);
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
                                    FileLog.i(TAG, "PathD: injected ESP32 into g.k() return list, size=" + list.size());
                                }
                            } else {
                                FileLog.d(TAG, "PathD: ESP32 already in g.k() return list");
                            }
                        }

                        return result;
                    });

            FileLog.i(TAG, "PathD: CirculateClientProxy.k() hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "PathD: CirculateClientProxy.k() hook failed", t);
        }
    }

    /**
     * 路径E: Hook o8/d.c() - ClientAgent.getDevices()
     * 这是 MainFragment.c1() 直接调用的方法
     * gVar.k().c() → o8/d.c() → f30870a.k(r.a())
     */
    public static void installClientAgentHook(
            XposedInterface iface,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            Class<?> caClass = classLoader.loadClass("o8.d");
            java.lang.reflect.Method cMethod = caClass.getDeclaredMethod("c");

            iface.hook(cMethod)
                    .setId("hyperall_client_agent_c")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();

                        if (result instanceof java.util.List) {
                            @SuppressWarnings("unchecked")
                            java.util.List<Object> list = (java.util.List<Object>) result;

                            boolean found = false;
                            for (Object item : list) {
                                try {
                                    String id = (String) item.getClass().getField("id").get(item);
                                    if (config.uid.equals(id)) {
                                        found = true;
                                        break;
                                    }
                                } catch (Throwable ignored) {}
                            }

                            if (!found) {
                                Object deviceInfo = createCirculateDeviceInfo(classLoader, config);
                                if (deviceInfo != null) {
                                    Object serviceInfo = createCirculateServiceInfo(classLoader, config, 65536);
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
                                    FileLog.i(TAG, "PathE: injected ESP32 into o8/d.c() return list, size=" + list.size());
                                }
                            } else {
                                FileLog.d(TAG, "PathE: ESP32 already in o8/d.c() return list");
                            }
                        }

                        return result;
                    });

            FileLog.i(TAG, "PathE: o8/d.c() hook registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "PathE: o8/d.c() hook failed", t);
        }
    }

    /**
     * 注入 ESP32 到 CirculateDeviceManager 的设备缓存
     *
     * 通过 Map 的 value 类型区分三个缓存:
     *   o.a = master cache        → Map<String, CirculateDeviceInfo>
     *   o.b = protocol-grouped    → Map<Integer, Map<String, CirculateDeviceInfo>>
     *   o.c = service-id cache    → Map<String, ...>
     */
    private static void injectIntoDeviceManager(
            Object cdmInstance,
            ClassLoader classLoader,
            ESP32DeviceConfig config,
            String source
    ) {
        try {
            Class<?> cdmClass = cdmInstance.getClass();
            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");

            // 按 generic type 和 value 类型区分三个 Map 字段
            // o.a = Map<String, CirculateDeviceInfo>  (master)
            // o.b = Map<Integer, Map<String, CirculateDeviceInfo>>  (protocol-grouped)
            // o.c = Map<String, ...>  (service-id)
            Field masterCacheField = null;
            Field protocolCacheField = null;

            for (Field f : cdmClass.getDeclaredFields()) {
                if (!java.util.Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);

                // 优先通过 generic type 判断
                java.lang.reflect.Type gt = f.getGenericType();
                String typeStr = gt.toString();
                if (typeStr.contains("Integer") && typeStr.contains("Map")) {
                    protocolCacheField = f;
                    FileLog.d(TAG, source + ": protocol cache field=" + f.getName() + " type=" + typeStr);
                    continue;
                }

                // 检查 value 类型
                Object val = f.get(cdmInstance);
                if (val == null) {
                    if (masterCacheField == null && !typeStr.contains("Integer")) {
                        masterCacheField = f;
                    }
                    continue;
                }

                java.util.Map<?, ?> map = (java.util.Map<?, ?>) val;
                if (map.isEmpty()) {
                    if (!typeStr.contains("Integer") && masterCacheField == null) {
                        masterCacheField = f;
                    }
                    continue;
                }

                Object firstVal = map.values().iterator().next();
                if (firstVal instanceof java.util.Map) {
                    protocolCacheField = f;
                    FileLog.d(TAG, source + ": protocol cache field=" + f.getName() + " (by value type)");
                } else if (firstVal.getClass().getName().contains("CirculateDeviceInfo")
                        || firstVal.getClass().getSimpleName().contains("CirculateDeviceInfo")) {
                    masterCacheField = f;
                    FileLog.d(TAG, source + ": master cache field=" + f.getName() + " size=" + map.size());
                }
            }

            if (masterCacheField == null) {
                FileLog.e(TAG, source + ": master cache field not found");
                return;
            }

            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> masterCache =
                    (java.util.Map<String, Object>) masterCacheField.get(cdmInstance);

            if (masterCache == null) {
                FileLog.w(TAG, source + ": master cache is null");
                return;
            }

            FileLog.d(TAG, source + ": master cache size=" + masterCache.size()
                    + " maps: master=" + masterCacheField.getName()
                    + " proto=" + (protocolCacheField != null ? protocolCacheField.getName() : "null"));

            // 检查 ESP32 是否已注入
            String esp32Id = config.uid;
            if (masterCache.containsKey(esp32Id)) {
                FileLog.d(TAG, source + ": ESP32 already in master cache");
                if (protocolCacheField != null) {
                    ensureInProtocolCache(cdmInstance, protocolCacheField, classLoader, config, source);
                }
                return;
            }

            // 创建 CirculateDeviceInfo
            Object deviceInfo = createCirculateDeviceInfo(classLoader, config);
            if (deviceInfo == null) {
                FileLog.e(TAG, source + ": failed to create CirculateDeviceInfo");
                return;
            }

            // 创建 CirculateServiceInfo (MIPLAY_AUDIO = 65536)
            Object serviceInfo = createCirculateServiceInfo(classLoader, config, 65536);
            if (serviceInfo == null) {
                FileLog.e(TAG, source + ": failed to create CirculateServiceInfo");
                return;
            }

            // 添加 service 到 device 的 circulateServices 集合
            Field servicesField = cdiClass.getField("circulateServices");
            Set<Object> services = (Set<Object>) servicesField.get(deviceInfo);
            services.add(serviceInfo);

            // 设置 deviceProperties (ExtraBundle)
            Object extraBundle = createExtraBundle(classLoader);
            if (extraBundle != null) {
                Field propsField = cdiClass.getField("deviceProperties");
                propsField.set(deviceInfo, extraBundle);
            }

            // 设置 ipMap
            Method addIpMethod = cdiClass.getMethod("addIp", String.class, String.class);
            addIpMethod.invoke(deviceInfo, "default", config.ip);

            // 直接注入到 master cache (o.a)
            masterCache.put(esp32Id, deviceInfo);

            // 直接注入到 protocol-grouped cache (o.b)
            if (protocolCacheField != null) {
                int protocolGroup = (65536 >> 16) << 16; // = 65536
                @SuppressWarnings("unchecked")
                java.util.Map<Integer, java.util.Map<String, Object>> protocolCache =
                        (java.util.Map<Integer, java.util.Map<String, Object>>) protocolCacheField.get(cdmInstance);

                if (protocolCache != null) {
                    java.util.Map<String, Object> groupMap = protocolCache.get(protocolGroup);
                    if (groupMap == null) {
                        groupMap = new java.util.concurrent.ConcurrentHashMap<>();
                        protocolCache.put(protocolGroup, groupMap);
                    }
                    groupMap.put(esp32Id, deviceInfo);
                    FileLog.i(TAG, source + ": injected into protocol cache group=" + protocolGroup
                            + " group_size=" + groupMap.size());
                }
            }

            // 通知 listeners (o.f11900e 是 CopyOnWriteArrayList<p>)
            notifyListeners(cdmInstance, cdmClass, cdiClass, deviceInfo, source);

            FileLog.i(TAG, source + ": SUCCESS injected ESP32: " + config.name
                    + " type=Sound protocol=MIPLAY_AUDIO"
                    + " master_size=" + masterCache.size());
        } catch (Throwable t) {
            FileLog.e(TAG, source + ": injectIntoDeviceManager failed", t);
        }
    }

    /**
     * 通知 Circulate listeners 触发 UI 更新
     */
    private static void notifyListeners(
            Object cdmInstance, Class<?> cdmClass, Class<?> cdiClass,
            Object deviceInfo, String source
    ) {
        try {
            for (Field f : cdmClass.getDeclaredFields()) {
                if (!java.util.List.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                java.util.List<?> listeners = (java.util.List<?>) f.get(cdmInstance);
                if (listeners == null || listeners.isEmpty()) continue;

                Class<?> listenerClass = listeners.get(0).getClass();
                for (Method m : listenerClass.getDeclaredMethods()) {
                    if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == cdiClass) {
                        for (Object listener : listeners) {
                            try { m.invoke(listener, deviceInfo); } catch (Throwable ignored) {}
                        }
                        FileLog.i(TAG, source + ": notified " + listeners.size() + " listeners");
                        return;
                    }
                }
                return;
            }
        } catch (Throwable t) {
            FileLog.w(TAG, source + ": listener notification failed (non-critical)", t);
        }
    }

    /**
     * 确保 ESP32 在 protocol-grouped cache 中
     */
    private static void ensureInProtocolCache(
            Object cdmInstance,
            Field protocolCacheField,
            ClassLoader classLoader,
            ESP32DeviceConfig config,
            String source
    ) {
        try {
            int protocolGroup = (65536 >> 16) << 16;
            @SuppressWarnings("unchecked")
            java.util.Map<Integer, java.util.Map<String, Object>> protocolCache =
                    (java.util.Map<Integer, java.util.Map<String, Object>>) protocolCacheField.get(cdmInstance);

            if (protocolCache == null) return;

            java.util.Map<String, Object> groupMap = protocolCache.get(protocolGroup);
            if (groupMap != null && groupMap.containsKey(config.uid)) {
                FileLog.d(TAG, source + ": ESP32 already in protocol cache");
                return;
            }

            // 从 master cache 获取 deviceInfo（按 value 类型查找）
            for (Field f : cdmInstance.getClass().getDeclaredFields()) {
                if (!java.util.Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object val = f.get(cdmInstance);
                if (val == null) continue;
                java.util.Map<?, ?> map = (java.util.Map<?, ?>) val;
                if (map.isEmpty()) continue;
                Object firstVal = map.values().iterator().next();
                if (firstVal.getClass().getName().contains("CirculateDeviceInfo")) {
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> mc = (java.util.Map<String, Object>) val;
                    if (mc.containsKey(config.uid)) {
                        if (groupMap == null) {
                            groupMap = new java.util.concurrent.ConcurrentHashMap<>();
                            protocolCache.put(protocolGroup, groupMap);
                        }
                        groupMap.put(config.uid, mc.get(config.uid));
                        FileLog.i(TAG, source + ": added ESP32 to protocol cache group=" + protocolGroup);
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, source + ": ensureInProtocolCache failed", t);
        }
    }

    /**
     * 创建 CirculateDeviceInfo for ESP32
     */
    public static Object createCirculateDeviceInfo(ClassLoader classLoader, ESP32DeviceConfig config) {
        try {
            Class<?> cdiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateDeviceInfo");
            Object device = cdiClass.getDeclaredConstructor().newInstance();

            // 设置基本字段
            // 注意: JADX 反编译中 f11873id 实际运行时字段名是 "id"
            setField(cdiClass, device, "id", config.uid);

            setField(cdiClass, device, "devicesName", config.name);

            setField(cdiClass, device, "devicesType", "Sound");

            // event 不能为 null/NULL，否则 UI 跳过该设备 (m1.k() 检查 event != null && != NULL)
            try {
                Class<?> eventClass = classLoader.loadClass("com.miui.circulate.api.service.v");
                Object castEvent = Enum.valueOf((Class<Enum>) eventClass, "CAST");
                Field eventField = cdiClass.getField("event");
                eventField.set(device, castEvent);
            } catch (Throwable ev) {
                FileLog.w(TAG, "Failed to set event field", ev);
            }

            setField(cdiClass, device, "deviceCategory", "nearby");

            setField(cdiClass, device, "isHideInCirculateWorld", false);

            // canAlonePlay=1 防止被 m1.n() 过滤（Sound 类型 + canAlonePlay=0 会被移除）
            setField(cdiClass, device, "canAlonePlay", 1);

            // MiPlay 协议需要的字段
            setField(cdiClass, device, "miplay_id", config.uid);
            setField(cdiClass, device, "lyra_id", config.uid);
            setField(cdiClass, device, "is_lyra", "1");
            setField(cdiClass, device, "mac", "AA:BB:CC:DD:EE:FF");
            setField(cdiClass, device, "bluetooth_mac", "AA:BB:CC:DD:EE:FF");

            // 关键: deviceProperties 不能为 null，UI 会调用 deviceProperties.getString()
            Object extraBundle = createExtraBundle(classLoader);
            if (extraBundle != null) {
                Field propsField = cdiClass.getField("deviceProperties");
                propsField.set(device, extraBundle);
            }

            // 列出 CirculateDeviceInfo 的所有字段（首次调试）
            FileLog.i(TAG, "=== CirculateDeviceInfo fields ===");
            for (Field f : cdiClass.getDeclaredFields()) {
                f.setAccessible(true);
                Object val = f.get(device);
                FileLog.i(TAG, "  " + f.getName() + " : " + f.getType().getSimpleName()
                        + " = " + (val != null ? val.toString().substring(0, Math.min(val.toString().length(), 80)) : "null"));
            }

            FileLog.i(TAG, "Created CirculateDeviceInfo: " + config.name + " type=Sound");
            return device;
        } catch (Throwable t) {
            FileLog.e(TAG, "createCirculateDeviceInfo failed", t);
            return null;
        }
    }

    /**
     * 安全设置字段值（尝试 public 字段和 declared 字段）
     */
    private static void setField(Class<?> cls, Object obj, String name, Object value) {
        try {
            // 先尝试 getField (public)
            java.lang.reflect.Field f = cls.getField(name);
            f.set(obj, value);
        } catch (NoSuchFieldException e) {
            try {
                // 再尝试 getDeclaredField
                java.lang.reflect.Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                f.set(obj, value);
            } catch (Throwable t) {
                FileLog.w(TAG, "setField failed: " + name, t);
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "setField failed: " + name, t);
        }
    }

    /**
     * 创建 CirculateServiceInfo
     * @param protocolType 协议类型 (65536=MIPLAY_AUDIO, 196608=MIUI_PLUS, etc.)
     */
    private static Object createCirculateServiceInfo(
            ClassLoader classLoader,
            ESP32DeviceConfig config,
            int protocolType
    ) {
        try {
            Class<?> csiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateServiceInfo");

            // 使用 CirculateServiceInfo.build(protocolType) 工厂方法
            Method buildMethod = csiClass.getMethod("build", int.class);
            Object serviceInfo = buildMethod.invoke(null, protocolType);

            // 设置字段
            Field deviceIdField = csiClass.getField("deviceId");
            deviceIdField.set(serviceInfo, config.uid);

            Field serviceIdField = csiClass.getField("serviceId");
            serviceIdField.set(serviceInfo, config.uid + "_miplay_audio");

            Field deviceTypeField = csiClass.getField("deviceType");
            deviceTypeField.set(serviceInfo, "Sound");

            // connectState = 2 (CONNECTED) → 触发音频播放卡片
            Field connectStateField = csiClass.getField("connectState");
            connectStateField.set(serviceInfo, 2);

            // 探索 serviceProperties 字段
            try {
                Field spField = csiClass.getField("serviceProperties");
                Object sp = spField.get(serviceInfo);
                FileLog.i(TAG, "serviceProperties: " + sp + " class=" + (sp != null ? sp.getClass().getName() : "null"));
                if (sp != null) {
                    // 尝试 getAll() 获取 Bundle
                    try {
                        Method getAll = sp.getClass().getMethod("getAll");
                        Object bundle = getAll.invoke(sp);
                        FileLog.i(TAG, "serviceProperties.getAll(): " + bundle);
                    } catch (Throwable t2) {
                        FileLog.d(TAG, "serviceProperties.getAll() not found: " + t2.getMessage());
                    }
                    // 列出 serviceProperties 的所有方法
                    for (Method m : sp.getClass().getMethods()) {
                        if (m.getDeclaringClass() == Object.class) continue;
                        FileLog.d(TAG, "  spMethod: " + m.getName() + " params=" + m.getParameterCount());
                    }
                }
            } catch (NoSuchFieldException e) {
                FileLog.d(TAG, "No serviceProperties field on CirculateServiceInfo");
            }

            // 列出 CirculateServiceInfo 的所有字段（首次调试）
            FileLog.i(TAG, "=== CirculateServiceInfo fields ===");
            for (Field f : csiClass.getDeclaredFields()) {
                f.setAccessible(true);
                Object val = f.get(serviceInfo);
                FileLog.i(TAG, "  " + f.getName() + " : " + f.getType().getSimpleName()
                        + " = " + (val != null ? val.toString().substring(0, Math.min(val.toString().length(), 80)) : "null"));
            }

            FileLog.i(TAG, "Created CirculateServiceInfo: protocol=" + protocolType);
            return serviceInfo;
        } catch (Throwable t) {
            FileLog.e(TAG, "createCirculateServiceInfo failed", t);
            return null;
        }
    }

    /**
     * 创建 ExtraBundle (设备属性)
     */
    private static Object createExtraBundle(ClassLoader classLoader) {
        try {
            Class<?> ebClass = classLoader.loadClass("com.miui.circulate.api.bean.ExtraBundle");
            // ExtraBundle.b() 是 Builder
            Class<?> builderClass = classLoader.loadClass("com.miui.circulate.api.bean.ExtraBundle$b");
            Object builder = builderClass.getDeclaredConstructor().newInstance();

            // b.c(key, value) 设置 boolean 属性
            Method setBoolMethod = builderClass.getMethod("c", String.class, boolean.class);
            // b.a() 构建 ExtraBundle
            Method buildMethod = builderClass.getMethod("a");

            // 设置 available = true
            setBoolMethod.invoke(builder, "available", true);

            return buildMethod.invoke(builder);
        } catch (Throwable t) {
            FileLog.w(TAG, "createExtraBundle failed (non-critical)", t);
            return null;
        }
    }

    // ========== 泛化方法: 支持任意设备类型 (Sound/Display/TV) ==========

    /**
     * 创建 CirculateDeviceInfo (泛化版本)
     * @param uid       设备 UUID
     * @param name      显示名称
     * @param deviceType "Sound" / "Display" / "TV"
     */
    public static Object createCirculateDeviceInfo(
            ClassLoader classLoader, String uid, String name, String deviceType
    ) {
        try {
            Class<?> cdiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateDeviceInfo");
            Object device = cdiClass.getDeclaredConstructor().newInstance();

            setField(cdiClass, device, "id", uid);
            setField(cdiClass, device, "devicesName", name);
            setField(cdiClass, device, "devicesType", deviceType);

            try {
                Class<?> eventClass = classLoader.loadClass("com.miui.circulate.api.service.v");
                Object castEvent = Enum.valueOf((Class<Enum>) eventClass, "CAST");
                cdiClass.getField("event").set(device, castEvent);
            } catch (Throwable ev) {
                FileLog.w(TAG, "Failed to set event field", ev);
            }

            setField(cdiClass, device, "deviceCategory", "nearby");
            setField(cdiClass, device, "isHideInCirculateWorld", false);
            setField(cdiClass, device, "canAlonePlay", 1);

            // MiPlay 协议字段
            setField(cdiClass, device, "miplay_id", uid);
            setField(cdiClass, device, "lyra_id", uid);
            setField(cdiClass, device, "is_lyra", "1");
            setField(cdiClass, device, "mac", "AA:BB:CC:DD:EE:FF");
            setField(cdiClass, device, "bluetooth_mac", "AA:BB:CC:DD:EE:FF");

            Object extraBundle = createExtraBundle(classLoader);
            if (extraBundle != null) {
                cdiClass.getField("deviceProperties").set(device, extraBundle);
            }

            FileLog.i(TAG, "Created CirculateDeviceInfo: " + name + " type=" + deviceType);
            return device;
        } catch (Throwable t) {
            FileLog.e(TAG, "createCirculateDeviceInfo(generic) failed", t);
            return null;
        }
    }

    /**
     * 创建 CirculateServiceInfo (泛化版本)
     * @param uid          设备 UUID
     * @param protocolType 65536=MIPLAY_AUDIO / 131072=MIPLAY_DISPLAY
     * @param deviceType   "Sound" / "Display"
     * @param serviceSuffix serviceId 后缀 (如 "miplay_audio" / "miplay_display")
     */
    public static Object createCirculateServiceInfo(
            ClassLoader classLoader, String uid, int protocolType,
            String deviceType, String serviceSuffix
    ) {
        try {
            Class<?> csiClass = classLoader.loadClass(
                    "com.miui.circulate.api.service.CirculateServiceInfo");
            Method buildMethod = csiClass.getMethod("build", int.class);
            Object serviceInfo = buildMethod.invoke(null, protocolType);

            csiClass.getField("deviceId").set(serviceInfo, uid);
            csiClass.getField("serviceId").set(serviceInfo, uid + "_" + serviceSuffix);
            csiClass.getField("deviceType").set(serviceInfo, deviceType);
            csiClass.getField("connectState").set(serviceInfo, 0); // DISCONNECTED

            FileLog.i(TAG, "Created CirculateServiceInfo: protocol=" + protocolType
                    + " type=" + deviceType);
            return serviceInfo;
        } catch (Throwable t) {
            FileLog.e(TAG, "createCirculateServiceInfo(generic) failed", t);
            return null;
        }
    }

    /**
     * 注入设备到 CirculateDeviceManager (泛化版本)
     * 供 CasterHook 等非 ESP32 设备使用
     */
    public static void injectDevice(
            Object cdmInstance, ClassLoader classLoader,
            String uid, String ip, String name,
            String deviceType, int protocolType, String serviceSuffix
    ) {
        try {
            Class<?> cdmClass = cdmInstance.getClass();
            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");

            Field masterCacheField = null;
            Field protocolCacheField = null;
            java.util.List<Field> allMapFields = new java.util.ArrayList<>();

            for (Field f : cdmClass.getDeclaredFields()) {
                if (!java.util.Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                allMapFields.add(f);

                java.lang.reflect.Type gt = f.getGenericType();
                String typeStr = gt.toString();
                if (typeStr.contains("Integer") && typeStr.contains("Map")) {
                    protocolCacheField = f;
                    continue;
                }

                Object val = f.get(cdmInstance);
                if (val != null) {
                    java.util.Map<?, ?> map = (java.util.Map<?, ?>) val;
                    if (!map.isEmpty()) {
                        Object firstVal = map.values().iterator().next();
                        if (firstVal instanceof java.util.Map) {
                            protocolCacheField = f;
                            continue;
                        } else if (firstVal.getClass().getName().contains("CirculateDeviceInfo")) {
                            masterCacheField = f;
                            continue;
                        }
                    }
                }

                String fname = f.getName();
                if ("b".equals(fname) && protocolCacheField == null) protocolCacheField = f;
                else if ("a".equals(fname) && masterCacheField == null) masterCacheField = f;
            }
            if (masterCacheField == null && allMapFields.size() >= 1) masterCacheField = allMapFields.get(0);
            if (protocolCacheField == null && allMapFields.size() >= 2) protocolCacheField = allMapFields.get(1);

            if (masterCacheField == null) {
                FileLog.e(TAG, "injectDevice: master cache field not found");
                return;
            }

            java.util.Map<String, Object> masterCache =
                    (java.util.Map<String, Object>) masterCacheField.get(cdmInstance);
            if (masterCache == null) return;

            if (masterCache.containsKey(uid)) {
                FileLog.d(TAG, "injectDevice: already in master cache uid=" + uid);
                return;
            }

            Object deviceInfo = createCirculateDeviceInfo(classLoader, uid, name, deviceType);
            if (deviceInfo == null) return;

            Object serviceInfo = createCirculateServiceInfo(classLoader, uid, protocolType, deviceType, serviceSuffix);
            if (serviceInfo != null) {
                java.util.Set<Object> services =
                        (java.util.Set<Object>) cdiClass.getField("circulateServices").get(deviceInfo);
                services.add(serviceInfo);
            }

            Object extraBundle = createExtraBundle(classLoader);
            if (extraBundle != null) {
                cdiClass.getField("deviceProperties").set(deviceInfo, extraBundle);
            }

            cdiClass.getMethod("addIp", String.class, String.class).invoke(deviceInfo, "default", ip);
            masterCache.put(uid, deviceInfo);

            if (protocolCacheField != null) {
                int protocolGroup = (protocolType >> 16) << 16;
                @SuppressWarnings("unchecked")
                java.util.Map<Integer, java.util.Map<String, Object>> protocolCache =
                        (java.util.Map<Integer, java.util.Map<String, Object>>) protocolCacheField.get(cdmInstance);
                if (protocolCache != null) {
                    java.util.Map<String, Object> groupMap = protocolCache.get(protocolGroup);
                    if (groupMap == null) {
                        groupMap = new java.util.concurrent.ConcurrentHashMap<>();
                        protocolCache.put(protocolGroup, groupMap);
                    }
                    groupMap.put(uid, deviceInfo);
                    FileLog.i(TAG, "injectDevice: added to protocol cache group=" + protocolGroup);
                }
            }

            notifyListeners(cdmInstance, cdmClass, cdiClass, deviceInfo, "injectDevice");
            FileLog.i(TAG, "injectDevice SUCCESS: " + name + " type=" + deviceType
                    + " protocol=" + protocolType + " master_size=" + masterCache.size());
        } catch (Throwable t) {
            FileLog.e(TAG, "injectDevice failed", t);
        }
    }

    /**
     * 列出对象所有字段（调试用）
     */
    private static void listFields(Object target) {
        Class<?> cls = target.getClass();
        while (cls != null && !cls.equals(Object.class)) {
            for (Field field : cls.getDeclaredFields()) {
                FileLog.d(TAG, "  field: " + cls.getSimpleName() + "." + field.getName()
                        + " type=" + field.getType().getName());
            }
            cls = cls.getSuperclass();
        }
    }
}
