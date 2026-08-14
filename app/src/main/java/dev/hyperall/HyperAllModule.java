package dev.hyperall;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.hyperall.hook.BluetoothProcessHook;
import dev.hyperall.hook.BrowseHook;
import dev.hyperall.hook.CasterHook;
import dev.hyperall.hook.CirculateHook;
import dev.hyperall.hook.ESP32AudioHook;
import dev.hyperall.hook.SSDPDiscovery;
import dev.hyperall.hook.MdnsDiscovery;
import dev.hyperall.model.CasterDeviceConfig;
import dev.hyperall.model.ESP32DeviceConfig;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * HyperAll - ESP32-S3 MiLink 设备桥接模块
 *
 * 双作用域: com.milink.service + com.android.bluetooth + android(system_server)
 * 参考 HyperEars 架构，分别在蓝牙进程和 MiLink 进程做 hook。
 *
 * - 蓝牙进程: 发现 ESP32 设备
 * - MiLink 进程: 注入设备到妙享中心列表
 *
 * 关键: com.milink.service 有多个进程 (:audio/:core/:ui), 必须判断进程名。
 */
public class HyperAllModule extends XposedModule {

    private static final String TAG = "HyperAll";
    private final AtomicBoolean btInstalled = new AtomicBoolean(false);

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        FileLog.i(TAG, "event=module_loaded process=" + param.getProcessName()
                + " api=" + getApiVersion() + " framework=" + getFrameworkName());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        // 不用 isFirstPackage() 过滤 — :ui 进程中 com.milink.service 可能不是第一个包
        String pkg = param.getPackageName();
        String process = Application.getProcessName();
        FileLog.i(TAG, "event=package_loaded package=" + pkg + " process=" + process
                + " isFirst=" + param.isFirstPackage());

        switch (pkg) {
            case "com.android.bluetooth":
                installBluetoothHooks(param.getDefaultClassLoader(), process);
                break;
            case "com.milink.service":
                installMiLinkHooks(param.getDefaultClassLoader(), process);
                break;
            case "com.xiaomi.mirror":
                installCirculateHooks(this, param.getDefaultClassLoader(), process);
                break;
            case "android":
                // system_server — hook 屏幕状态防止投屏时锁屏断开
                installSystemServerHooks(this, param.getDefaultClassLoader());
                break;
            default:
                FileLog.d(TAG, "event=package_ignored package=" + pkg);
        }
    }

    /**
     * com.miui.circulate 进程 — hook 遥控器按钮事件
     */
    private void installCirculateHooks(XposedInterface iface, ClassLoader classLoader, String process) {
        FileLog.i(TAG, "event=circulate_hooks_install process=" + process);
        CasterHook.installRemoteControlHook(iface, classLoader);
    }

    private void installBluetoothHooks(ClassLoader classLoader, String process) {
        if (!btInstalled.compareAndSet(false, true)) {
            FileLog.d(TAG, "event=bt_install_skipped reason=already_installed");
            return;
        }
        FileLog.i(TAG, "event=bluetooth_hooks_install process=" + process);
        BluetoothProcessHook.installAdapterServiceHook(this, classLoader);
    }

    private void installMiLinkHooks(ClassLoader classLoader, String process) {
        // MiLink 有多个进程，每个进程都需要安装 hook
        // AudioServiceControl 在 :audio, CirculateDeviceManager 在 :core/main
        Log.i(TAG, "HOOK_ENTRY process=" + process + " classLoader=" + classLoader.getClass().getName());
        if (!isTargetMiLinkProcess(process)) {
            Log.i(TAG, "HOOK_SKIP non-target process=" + process);
            FileLog.d(TAG, "event=milink_skip process=" + process);
            return;
        }
        try {
            ESP32DeviceConfig config = new ESP32DeviceConfig();
            Log.i(TAG, "HOOK_INSTALL_START process=" + process
                    + " device=" + config.name + " uid=" + config.uid);
            FileLog.i(TAG, "event=install_start process=" + process
                    + " device=" + config.name + " ip=" + config.ip + " uid=" + config.uid);

            // Circulate 路径A: 设备发现时注入（触发 listener 通知）
            CirculateHook.installDeviceManagerHook(this, classLoader, config);

            // Circulate 路径B: CirculateDeviceManager.l() UI 查询设备列表时注入返回值
            CirculateHook.installDeviceListHook(this, classLoader, config);

            // Circulate 路径E: o8/d.c() ClientAgent 直接入口（备用）
            CirculateHook.installClientAgentHook(this, classLoader, config);

            // ESP32 音频推送: 拦截 MiPlay circulateService，改为标准 DLNA
            ESP32AudioHook.installCirculateServiceHook(this, classLoader, config);

            // ESP32 音乐来源切换: 拦截 AudioServiceControl 的 q/M/N 方法
            ESP32AudioHook.installAudioServiceControlHook(this, classLoader, config);

            // 音频延迟优化: 降低 MiPlay 音频缓冲延迟
            ESP32AudioHook.installAudioDelayHook(this, classLoader);

            // routecast 防抢占: 阻止 MiLink 在 ESP32 音箱模式时切换音频路由
            ESP32AudioHook.installRoutecastHook(this, classLoader);

            // MiPlayClient hook: 抓取音频 URL
            ESP32AudioHook.installMiPlayClientHook(this, classLoader, config);

            // Native mDNS hook: 追踪 MiPlay 原生 mDNS 发现流程
            ESP32AudioHook.installNativeMdnsHook(this, classLoader);

            // MiPlay 类发现: 搜索 com.miui.miplay.audio 包下的设备管理类
            ESP32AudioHook.installMiPlayClassDiscovery(this, classLoader);

            // MiPlay DeviceManager hook: 注入设备到 MiPlay 设备列表
            ESP32AudioHook.installMiPlayDeviceManagerHook(this, classLoader, config);

            // ViewModel 层 hook: 追踪 UI 到 AudioServiceControl 的调用链
            ESP32AudioHook.installViewModelHook(this, classLoader, config);

            // 直接反射注入（延迟 10 秒，等待设备管理器初始化）
            scheduleDirectInjection(classLoader, config);

            // 直接反射注入 CirculateDeviceManager（延迟 15 秒）
            scheduleCirculateDirectInjection(classLoader, config);

            // mDNS 快速发现（延迟 2 秒，1-3 秒内找到设备）
            scheduleMdnsDiscovery(classLoader, config);

            // SSDP 自动发现局域网 DLNA MediaRenderer（延迟 8 秒，兜底）
            scheduleSSDPDiscovery(classLoader, config);

            // ========== 同屏器适配 (天鑫 CommonScope) ==========
            CasterDeviceConfig casterConfig = new CasterDeviceConfig();
            FileLog.i(TAG, "event=caster_install device=" + casterConfig.name
                    + " uid=" + casterConfig.uid);
            CasterHook.install(this, classLoader, casterConfig, process);

            // 遥控器按键事件映射（方案B: hook airkan SDK，在主进程生效）
            CasterHook.installRemoteControlHook(this, classLoader);

            // 同屏器直接反射注入（延迟 8 秒，与音箱的 15 秒错开）
            scheduleCasterDirectInjection(classLoader, casterConfig);

            Log.i(TAG, "HOOK_INSTALL_COMPLETE process=" + process);
            FileLog.i(TAG, "event=install_complete process=" + process);
        } catch (Throwable t) {
            Log.e(TAG, "HOOK_INSTALL_FAILED process=" + process, t);
            FileLog.e(TAG, "event=install_failed process=" + process, t);
        }
    }

    /**
     * 直接反射注入 ESP32 设备到设备管理器。
     * 延迟执行，等待 MiLink 设备管理器完全初始化。
     */
    private void scheduleDirectInjection(ClassLoader classLoader, ESP32DeviceConfig config) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                // 获取 f.G() 单例
                Class<?> fClass = classLoader.loadClass("com.milink.server.f");
                Method gMethod = fClass.getDeclaredMethod("G");
                Object deviceManager = gMethod.invoke(null);
                if (deviceManager == null) {
                    FileLog.w(TAG, "Direct inject: device manager is null");
                    return;
                }

                // 创建 LelinkServiceInfo
                Object esp32Info = BrowseHook.createLelinkServiceInfo(classLoader, config);
                if (esp32Info == null) {
                    FileLog.e(TAG, "Direct inject: failed to create LelinkServiceInfo");
                    return;
                }

                // 直接调用 l0(List) - l0() 会:
                // 1. 遍历 list，用 D() 生成 key
                // 2. 如果 key 不在 f10675f 中，添加到 map
                // 3. 调用 l(dVar) 通知 UI（新设备）
                // 注意: l0 会被 Hook4 拦截，Hook4 的去重检查可能阻止注入
                // 所以我们直接操作 map 并手动通知 UI

                // 注入到设备 Map (混淆后字段名为 "f"，对应源码 f10675f)
                Field deviceMapField = fClass.getDeclaredField("f");
                deviceMapField.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> deviceMap =
                        (java.util.Map<String, Object>) deviceMapField.get(deviceManager);

                // 生成 key (与 l0() 中 D() 方法一致)
                String key = config.ip + "_xiaomi_" + config.name;

                // 检查是否已存在
                if (deviceMap.containsKey(key)) {
                    FileLog.d(TAG, "Direct inject: ESP32 already in map, skip");
                    return;
                }

                // 添加到 map
                deviceMap.put(key, esp32Info);

                // 手动调用 l() 通知 UI（新设备）
                // l() 是 private 方法，需要反射调用
                // l() 内部会根据设备类型分发到 K/L/H/J
                // 对于 LeLink 设备，会调用 J(dVar)
                try {
                    // 创建 y4.d 设备对象
                    Class<?> y4aClass = classLoader.loadClass("y4.a");
                    Method y4gMethod = y4aClass.getDeclaredMethod("g",
                            classLoader.loadClass("com.hpplay.sdk.source.browse.api.LelinkServiceInfo"));
                    Object deviceInfo = y4gMethod.invoke(null, esp32Info);

                    // 调用 f.l(y4.d) 通知 UI
                    Method lMethod = fClass.getDeclaredMethod("l",
                            classLoader.loadClass("y4.d"));
                    lMethod.setAccessible(true);
                    lMethod.invoke(deviceManager, deviceInfo);
                    FileLog.i(TAG, "Direct inject SUCCESS with UI notify: " + config.name);
                } catch (Throwable t2) {
                    FileLog.w(TAG, "Direct inject: l() call failed, but device is in map", t2);
                    FileLog.i(TAG, "Direct inject SUCCESS (no UI notify): " + config.name
                            + " map_size=" + deviceMap.size());
                }
            } catch (Throwable t) {
                FileLog.e(TAG, "Direct inject failed", t);
            }
        }, 10000);
    }

    /**
     * 直接反射注入 ESP32 到 CirculateDeviceManager 的缓存中。
     * 不调用 o.t()（需要 CirculateContext），直接操作 o.a（master）和 o.b（protocol-grouped）缓存。
     * 延迟执行，等待 Circulate 系统初始化。
     */
    private void scheduleCirculateDirectInjection(ClassLoader classLoader, ESP32DeviceConfig config) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                // 获取 CirculateDeviceManager 单例 o.h()
                Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
                Method hMethod = cdmClass.getDeclaredMethod("h");
                Object cdmInstance = hMethod.invoke(null);
                if (cdmInstance == null) {
                    FileLog.w(TAG, "Circulate direct inject: CirculateDeviceManager is null");
                    return;
                }

                // 按 generic type、value 类型、field name 区分 Map 字段
                // R8 擦除泛型后所有 Map 字段类型都是 interface java.util.Map
                // 备用方案: field a=master, b=protocol, c=service (混淆惯例)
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
                    Object val = f.get(cdmInstance);
                    int size = (val instanceof java.util.Map) ? ((java.util.Map<?, ?>) val).size() : -1;
                    FileLog.d(TAG, "Map field: " + f.getName() + " type=" + typeStr + " size=" + size);

                    // 优先: generic type 包含 Integer+Map → protocol cache
                    if (typeStr.contains("Integer") && typeStr.contains("Map")) {
                        protocolCacheField = f;
                        continue;
                    }

                    // 其次: value 类型判断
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

                    // fallback: 按 field name 区分 (R8 混淆惯例: a=master, b=protocol, c=service)
                    String name = f.getName();
                    if ("b".equals(name) && protocolCacheField == null) {
                        protocolCacheField = f;
                    } else if ("a".equals(name) && masterCacheField == null) {
                        masterCacheField = f;
                    }
                }

                // 最终 fallback: 如果还没找到，用位置
                if (masterCacheField == null && allMapFields.size() >= 1) {
                    masterCacheField = allMapFields.get(0);
                }
                if (protocolCacheField == null && allMapFields.size() >= 2) {
                    protocolCacheField = allMapFields.get(1);
                }

                FileLog.i(TAG, "Circulate direct inject: master=" + (masterCacheField != null ? masterCacheField.getName() : "null")
                        + " protocol=" + (protocolCacheField != null ? protocolCacheField.getName() : "null"));

                if (masterCacheField == null) {
                    FileLog.e(TAG, "Circulate direct inject: master cache field not found");
                    return;
                }

                java.util.Map<String, Object> masterCache =
                        (java.util.Map<String, Object>) masterCacheField.get(cdmInstance);
                if (masterCache == null) {
                    FileLog.w(TAG, "Circulate direct inject: master cache is null");
                    return;
                }

                // 检查是否已注入
                if (masterCache.containsKey(config.uid)) {
                    FileLog.d(TAG, "Circulate direct inject: ESP32 already in master cache");
                    if (protocolCacheField != null) ensureInProtocolCache(cdmInstance, protocolCacheField, classLoader, config);
                    return;
                }

                // 创建 CirculateDeviceInfo
                Object deviceInfo = CirculateHook.createCirculateDeviceInfo(classLoader, config);
                if (deviceInfo == null) {
                    FileLog.e(TAG, "Circulate direct inject: failed to create CirculateDeviceInfo");
                    return;
                }

                // 创建 CirculateServiceInfo (MIPLAY_AUDIO = 65536)
                Class<?> csiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateServiceInfo");
                Method buildMethod = csiClass.getMethod("build", int.class);
                Object serviceInfo = buildMethod.invoke(null, 65536);
                if (serviceInfo != null) {
                    csiClass.getField("deviceId").set(serviceInfo, config.uid);
                    csiClass.getField("serviceId").set(serviceInfo, config.uid + "_miplay_audio");
                    csiClass.getField("deviceType").set(serviceInfo, "Sound");
                    csiClass.getField("connectState").set(serviceInfo, 0); // DISCONNECTED — 用户点连接后才变 CONNECTED

                    // 探索 CirculateServiceInfo 所有字段
                    FileLog.i(TAG, "=== CirculateServiceInfo fields ===");
                    for (Field f : csiClass.getDeclaredFields()) {
                        f.setAccessible(true);
                        Object val = f.get(serviceInfo);
                        String valStr = val != null ? val.toString() : "null";
                        if (valStr.length() > 80) valStr = valStr.substring(0, 80) + "...";
                        FileLog.i(TAG, "  " + f.getName() + " : " + f.getType().getSimpleName() + " = " + valStr);
                    }

                    // 探索 serviceProperties
                    try {
                        Field spField = csiClass.getField("serviceProperties");
                        Object sp = spField.get(serviceInfo);
                        if (sp != null) {
                            FileLog.i(TAG, "serviceProperties class=" + sp.getClass().getName());
                            // 列出 ExtraBundle 的所有方法
                            for (Method m : sp.getClass().getMethods()) {
                                if (m.getDeclaringClass() == Object.class) continue;
                                FileLog.d(TAG, "  spMethod: " + m.getName() + " params=" + m.getParameterCount());
                            }
                            // 尝试通过 ExtraBundle 内部 Bundle 设置属性
                            try {
                                Method getAll = sp.getClass().getMethod("getAll");
                                Object bundle = getAll.invoke(sp);
                                if (bundle instanceof android.os.Bundle) {
                                    android.os.Bundle b = (android.os.Bundle) bundle;
                                    b.putBoolean("supportVolumeControl", true);
                                    b.putBoolean("supportPlaybackControl", true);
                                    b.putString("songName", "ESP32 Audio");
                                    b.putString("artistName", "Espressif");
                                    b.putBoolean("playing", false);
                                    FileLog.i(TAG, "Populated serviceProperties with media metadata");
                                }
                            } catch (Throwable t2) {
                                FileLog.w(TAG, "Failed to populate serviceProperties", t2);
                            }
                        }
                    } catch (NoSuchFieldException e) {
                        FileLog.d(TAG, "No serviceProperties field");
                    }

                    // 探索 mServiceControl 的类型
                    try {
                        Field mscField = csiClass.getDeclaredField("mServiceControl");
                        mscField.setAccessible(true);
                        Class<?> mscType = mscField.getType();
                        FileLog.i(TAG, "mServiceControl type: " + mscType.getName() + " isInterface=" + mscType.isInterface());
                        // 列出接口继承链
                        for (Class<?> iface : mscType.getInterfaces()) {
                            FileLog.i(TAG, "  extends: " + iface.getName());
                            for (Method m : iface.getDeclaredMethods()) {
                                FileLog.i(TAG, "    ifaceMethod: " + m.getName() + " params=" + m.getParameterCount()
                                        + " ret=" + m.getReturnType().getSimpleName());
                            }
                        }
                        // 列出自身方法
                        for (Method m : mscType.getDeclaredMethods()) {
                            FileLog.i(TAG, "  mscMethod: " + m.getName() + " params=" + m.getParameterCount()
                                    + " ret=" + m.getReturnType().getSimpleName());
                        }
                        // 列出所有方法（包括继承的）
                        for (Method m : mscType.getMethods()) {
                            if (m.getDeclaringClass() == Object.class) continue;
                            FileLog.i(TAG, "  allMethod: " + m.getDeclaringClass().getSimpleName() + "." + m.getName()
                                    + " params=" + m.getParameterCount());
                        }
                        // m6.e 是空接口，不需要代理
                        FileLog.i(TAG, "mServiceControl is empty interface, skipping proxy");
                    } catch (Throwable e) {
                        FileLog.w(TAG, "mServiceControl exploration failed", e);
                    }
                }

                // 设置 CirculateDeviceInfo 的额外字段
                setField(cdiClass, deviceInfo, "supportOpenMiPlayDetail", true);
                setField(cdiClass, deviceInfo, "isComposeDeviceOnline", true);
                setField(cdiClass, deviceInfo, "canAlonePlay", 1);

                // event 不能为 null/NULL，否则 UI 跳过该设备
                try {
                    Class<?> eventClass = classLoader.loadClass("com.miui.circulate.api.service.v");
                    Object castEvent = Enum.valueOf((Class<Enum>) eventClass, "CAST");
                    cdiClass.getField("event").set(deviceInfo, castEvent);
                } catch (Throwable ev) {
                    FileLog.w(TAG, "Failed to set event field", ev);
                }

                // 探索 CirculateDeviceInfo 所有字段
                FileLog.i(TAG, "=== CirculateDeviceInfo fields ===");
                for (Field f : cdiClass.getDeclaredFields()) {
                    f.setAccessible(true);
                    Object val = f.get(deviceInfo);
                    String valStr = val != null ? val.toString() : "null";
                    if (valStr.length() > 80) valStr = valStr.substring(0, 80) + "...";
                    FileLog.i(TAG, "  " + f.getName() + " : " + f.getType().getSimpleName() + " = " + valStr);
                }

                // 添加 service 到 device 的 circulateServices
                java.util.Set<Object> services =
                        (java.util.Set<Object>) cdiClass.getField("circulateServices").get(deviceInfo);
                boolean added = services.add(serviceInfo);
                FileLog.i(TAG, "Service added to device: result=" + added
                        + " services_size=" + services.size()
                        + " serviceInfo=" + (serviceInfo != null ? serviceInfo.getClass().getSimpleName() : "null"));

                // 设置 ipMap
                cdiClass.getMethod("addIp", String.class, String.class)
                        .invoke(deviceInfo, "default", config.ip);

                // 注入到 master cache
                masterCache.put(config.uid, deviceInfo);
                FileLog.i(TAG, "Circulate direct inject: added to master cache, size=" + masterCache.size());

                // 注入到 protocol-grouped cache
                if (protocolCacheField != null) {
                    int protocolGroup = (65536 >> 16) << 16;
                    java.util.Map<Integer, java.util.Map<String, Object>> protocolCache =
                            (java.util.Map<Integer, java.util.Map<String, Object>>) protocolCacheField.get(cdmInstance);

                    if (protocolCache != null) {
                        java.util.Map<String, Object> groupMap = protocolCache.get(protocolGroup);
                        if (groupMap == null) {
                            groupMap = new java.util.concurrent.ConcurrentHashMap<>();
                            protocolCache.put(protocolGroup, groupMap);
                        }
                        groupMap.put(config.uid, deviceInfo);
                        FileLog.i(TAG, "Circulate direct inject: added to protocol cache group="
                                + protocolGroup + " group_size=" + groupMap.size());
                    }
                }

                // 通知 listeners（触发 UI 更新）
                notifyCirculateListeners(cdmInstance, cdmClass, cdiClass, deviceInfo);

                FileLog.i(TAG, "Circulate direct inject SUCCESS: " + config.name
                        + " type=Sound protocol=MIPLAY_AUDIO master_size=" + masterCache.size());
            } catch (Throwable t) {
                FileLog.e(TAG, "Circulate direct inject failed", t);
            }
        }, 5000);
    }

    /**
     * 直接反射注入同屏器到 CirculateDeviceManager。
     * 复用音箱的注入逻辑 + notifyCirculateListeners，确保 UI 能看到卡片。
     * devicesType="TV", protocolType=262144 (MILINK)
     */
    private void scheduleCasterDirectInjection(ClassLoader classLoader, CasterDeviceConfig config) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
                Method hMethod = cdmClass.getDeclaredMethod("h");
                Object cdmInstance = hMethod.invoke(null);
                if (cdmInstance == null) {
                    FileLog.w(TAG, "Caster direct inject: CirculateDeviceManager is null");
                    return;
                }

                Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");

                // 找到 master cache 和 protocol cache
                Field masterCacheField = null;
                Field protocolCacheField = null;
                java.util.List<Field> allMapFields = new java.util.ArrayList<>();
                for (Field f : cdmClass.getDeclaredFields()) {
                    if (!java.util.Map.class.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    allMapFields.add(f);
                    java.lang.reflect.Type gt = f.getGenericType();
                    String typeStr = gt.toString();
                    Object val = f.get(cdmInstance);
                    int size = (val instanceof java.util.Map) ? ((java.util.Map<?, ?>) val).size() : -1;
                    if (typeStr.contains("Integer") && typeStr.contains("Map")) {
                        protocolCacheField = f;
                        continue;
                    }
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
                    String name = f.getName();
                    if ("b".equals(name) && protocolCacheField == null) protocolCacheField = f;
                    else if ("a".equals(name) && masterCacheField == null) masterCacheField = f;
                }
                if (masterCacheField == null && allMapFields.size() >= 1) masterCacheField = allMapFields.get(0);
                if (protocolCacheField == null && allMapFields.size() >= 2) protocolCacheField = allMapFields.get(1);

                if (masterCacheField == null) {
                    FileLog.e(TAG, "Caster direct inject: master cache not found");
                    return;
                }

                java.util.Map<String, Object> masterCache =
                        (java.util.Map<String, Object>) masterCacheField.get(cdmInstance);
                if (masterCache == null) return;

                if (masterCache.containsKey(config.uid)) {
                    FileLog.d(TAG, "Caster direct inject: already in cache");
                    return;
                }

                // 创建 CirculateDeviceInfo (type=TV)
                Object deviceInfo = CirculateHook.createCirculateDeviceInfo(
                        classLoader, config.uid, config.name, "TV");
                if (deviceInfo == null) {
                    FileLog.e(TAG, "Caster direct inject: failed to create CDI");
                    return;
                }

                // 创建 CirculateServiceInfo (protocol=262144 MILINK)
                Class<?> csiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateServiceInfo");
                Object svc = csiClass.getMethod("build", int.class).invoke(null, 262144);
                if (svc != null) {
                    csiClass.getField("deviceId").set(svc, config.uid);
                    csiClass.getField("serviceId").set(svc, config.uid + "_milink");
                    csiClass.getField("deviceType").set(svc, "TV");
                    csiClass.getField("connectState").set(svc, 0);
                }
                ((java.util.Set<Object>) cdiClass.getField("circulateServices").get(deviceInfo)).add(svc);

                // 设置额外字段
                setField(cdiClass, deviceInfo, "supportOpenMiPlayDetail", true);
                setField(cdiClass, deviceInfo, "isComposeDeviceOnline", true);
                setField(cdiClass, deviceInfo, "canAlonePlay", 1);

                try {
                    Class<?> eventClass = classLoader.loadClass("com.miui.circulate.api.service.v");
                    Object castEvent = Enum.valueOf((Class<Enum>) eventClass, "CAST");
                    cdiClass.getField("event").set(deviceInfo, castEvent);
                } catch (Throwable ev) {
                    FileLog.w(TAG, "Caster: set event failed", ev);
                }

                cdiClass.getMethod("addIp", String.class, String.class)
                        .invoke(deviceInfo, "default", config.ip);

                // 注入到 master cache
                masterCache.put(config.uid, deviceInfo);

                // 注入到 protocol cache
                if (protocolCacheField != null) {
                    int pg = (262144 >> 16) << 16;
                    java.util.Map<Integer, java.util.Map<String, Object>> protoCache =
                            (java.util.Map<Integer, java.util.Map<String, Object>>) protocolCacheField.get(cdmInstance);
                    if (protoCache != null) {
                        java.util.Map<String, Object> gm = protoCache.get(pg);
                        if (gm == null) { gm = new java.util.concurrent.ConcurrentHashMap<>(); protoCache.put(pg, gm); }
                        gm.put(config.uid, deviceInfo);
                    }
                }

                // 关键: 通知 listeners（音箱用这个触发 UI 更新）
                notifyCirculateListeners(cdmInstance, cdmClass, cdiClass, deviceInfo);

                FileLog.i(TAG, "Caster direct inject SUCCESS: " + config.name
                        + " type=TV protocol=MILINK master_size=" + masterCache.size());
            } catch (Throwable t) {
                FileLog.e(TAG, "Caster direct inject failed", t);
            }
        }, 8000);
    }

    /**
     * mDNS 快速发现 _dlna._tcp 服务（1-3 秒找到设备）
     * 比 SSDP（~2 分钟）快 40-100 倍，换网后秒级重新发现
     */
    private void scheduleMdnsDiscovery(ClassLoader classLoader, ESP32DeviceConfig config) {
        Log.i(TAG, "scheduleMdnsDiscovery called, delay=2s");
        Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> {
            Log.i(TAG, "Starting mDNS discovery...");
            try {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Object currentApp = atClass.getMethod("currentApplication").invoke(null);
                if (currentApp instanceof android.app.Application) {
                    android.content.Context ctx = ((android.app.Application) currentApp);
                    MdnsDiscovery.startDiscovery(ctx, (ip, port, name, uuid) -> {
                        Log.i(TAG, "mDNS found: " + name + " at " + ip + ":" + port);
                        ESP32AudioHook.updateRealIp(ip, port);
                        // uuid 可能为 null（mDNS 不直接提供），用默认 UUID
                        String finalUuid = (uuid != null) ? uuid : config.uid;
                        injectDiscoveredDevice(classLoader, ip, port, name, finalUuid);
                    });
                }
            } catch (Throwable t) {
                Log.e(TAG, "mDNS discovery init failed", t);
            }
        }, 2000);
    }

    /**
     * 延迟 8 秒首次执行，之后每 60 秒重复扫描
     */
    private void scheduleSSDPDiscovery(ClassLoader classLoader, ESP32DeviceConfig config) {
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable ssdpRunnable = new Runnable() {
            @Override
            public void run() {
                FileLog.i(TAG, "Starting SSDP discovery...");
                try {
                    Class<?> atClass = Class.forName("android.app.ActivityThread");
                    Object currentApp = atClass.getMethod("currentApplication").invoke(null);
                    if (currentApp instanceof android.app.Application) {
                        android.content.Context ctx = (android.app.Application) currentApp;
                        SSDPDiscovery.searchAsync(ctx, (ip, port, name, uuid, location) -> {
                            FileLog.i(TAG, "SSDP found: " + name + " at " + ip + ":" + port);
                            ESP32AudioHook.updateRealIp(ip, port);
                            injectDiscoveredDevice(classLoader, ip, port, name, uuid);
                        });
                    } else {
                        FileLog.w(TAG, "Cannot get application context for SSDP");
                    }
                } catch (Throwable t) {
                    FileLog.e(TAG, "SSDP discovery init failed", t);
                }
                // 每 60 秒重复扫描
                handler.postDelayed(this, 60000);
            }
        };
        handler.postDelayed(ssdpRunnable, 8000);
    }

    /**
     * 注入 SSDP 发现的 DLNA 设备到 CirculateDeviceManager
     */
    private void injectDiscoveredDevice(
            ClassLoader classLoader, String ip, int port, String friendlyName, String uuid
    ) {
        try {
            ESP32DeviceConfig dc = new ESP32DeviceConfig();
            dc.ip = ip; dc.port = port; dc.name = friendlyName; dc.uid = uuid;

            Class<?> cdmClass = classLoader.loadClass("com.miui.circulate.api.service.o");
            java.lang.reflect.Method hMethod = cdmClass.getDeclaredMethod("h");
            Object cdmInstance = hMethod.invoke(null);
            if (cdmInstance == null) return;

            Class<?> cdiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateDeviceInfo");

            // 按 generic type、value 类型、field name 区分 Map 字段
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

                String name = f.getName();
                if ("b".equals(name) && protocolCacheField == null) protocolCacheField = f;
                else if ("a".equals(name) && masterCacheField == null) masterCacheField = f;
            }
            if (masterCacheField == null && allMapFields.size() >= 1) masterCacheField = allMapFields.get(0);
            if (protocolCacheField == null && allMapFields.size() >= 2) protocolCacheField = allMapFields.get(1);

            if (masterCacheField == null) return;
            java.util.Map<String, Object> masterCache =
                    (java.util.Map<String, Object>) masterCacheField.get(cdmInstance);
            if (masterCache == null) return;

            // 如果设备已存在，更新 IP（SSDP 发现了真实地址）
            if (masterCache.containsKey(uuid)) {
                Object existing = masterCache.get(uuid);
                cdiClass.getMethod("addIp", String.class, String.class).invoke(existing, "default", ip);
                FileLog.i(TAG, "SSDP updated IP for " + friendlyName + " → " + ip + ":" + port);
                return;
            }

            Object deviceInfo = CirculateHook.createCirculateDeviceInfo(classLoader, dc);
            if (deviceInfo == null) return;

            Class<?> csiClass = classLoader.loadClass("com.miui.circulate.api.service.CirculateServiceInfo");
            Object svc = csiClass.getMethod("build", int.class).invoke(null, 65536);
            if (svc != null) {
                csiClass.getField("deviceId").set(svc, uuid);
                csiClass.getField("serviceId").set(svc, uuid + "_miplay_audio");
                csiClass.getField("deviceType").set(svc, "Sound");
                csiClass.getField("connectState").set(svc, 0); // DISCONNECTED
            }
            ((java.util.Set<Object>) cdiClass.getField("circulateServices").get(deviceInfo)).add(svc);
            cdiClass.getMethod("addIp", String.class, String.class).invoke(deviceInfo, "default", ip);

            masterCache.put(uuid, deviceInfo);

            if (protocolCacheField != null) {
                int pg = (65536 >> 16) << 16;
                java.util.Map<Integer, java.util.Map<String, Object>> protoCache =
                        (java.util.Map<Integer, java.util.Map<String, Object>>) protocolCacheField.get(cdmInstance);
                if (protoCache != null) {
                    java.util.Map<String, Object> gm = protoCache.get(pg);
                    if (gm == null) { gm = new java.util.concurrent.ConcurrentHashMap<>(); protoCache.put(pg, gm); }
                    gm.put(uuid, deviceInfo);
                }
            }
            notifyCirculateListeners(cdmInstance, cdmClass, cdiClass, deviceInfo);
            FileLog.i(TAG, "SSDP inject SUCCESS: " + friendlyName + " ip=" + ip + ":" + port);
        } catch (Throwable t) {
            FileLog.e(TAG, "injectDiscoveredDevice failed", t);
        }
    }

    /**
     * 确保 ESP32 在 protocol-grouped cache (o.b) 中
     */
    private void ensureInProtocolCache(
            Object cdmInstance,
            Field protocolCacheField,
            ClassLoader classLoader,
            ESP32DeviceConfig config
    ) {
        try {
            int protocolGroup = (65536 >> 16) << 16;
            java.util.Map<Integer, java.util.Map<String, Object>> protocolCache =
                    (java.util.Map<Integer, java.util.Map<String, Object>>) protocolCacheField.get(cdmInstance);
            if (protocolCache == null) return;

            java.util.Map<String, Object> groupMap = protocolCache.get(protocolGroup);
            if (groupMap != null && groupMap.containsKey(config.uid)) {
                FileLog.d(TAG, "Circulate direct inject: ESP32 already in protocol cache");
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
                    java.util.Map<String, Object> mc = (java.util.Map<String, Object>) val;
                    if (mc.containsKey(config.uid)) {
                        if (groupMap == null) {
                            groupMap = new java.util.concurrent.ConcurrentHashMap<>();
                            protocolCache.put(protocolGroup, groupMap);
                        }
                        groupMap.put(config.uid, mc.get(config.uid));
                        FileLog.i(TAG, "Circulate direct inject: added ESP32 to protocol cache group=" + protocolGroup);
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "ensureInProtocolCache failed", t);
        }
    }

    /**
     * 通知 Circulate listeners 以触发 UI 更新
     */
    private void notifyCirculateListeners(
            Object cdmInstance,
            Class<?> cdmClass,
            Class<?> cdiClass,
            Object deviceInfo
    ) {
        try {
            boolean foundList = false;
            for (Field f : cdmClass.getDeclaredFields()) {
                if (java.util.List.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    java.util.List<?> listeners = (java.util.List<?>) f.get(cdmInstance);
                    foundList = true;
                    FileLog.i(TAG, "Listener field: " + f.getName() + " size=" + (listeners != null ? listeners.size() : "null"));
                    if (listeners != null && !listeners.isEmpty()) {
                        Class<?> listenerClass = listeners.get(0).getClass();
                        FileLog.i(TAG, "Listener class: " + listenerClass.getName());
                        for (Method m : listenerClass.getDeclaredMethods()) {
                            FileLog.d(TAG, "  listenerMethod: " + m.getName() + " params=" + m.getParameterCount());
                            if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == cdiClass) {
                                for (Object listener : listeners) {
                                    try {
                                        m.invoke(listener, deviceInfo);
                                    } catch (Throwable ex) {
                                        FileLog.w(TAG, "Listener invoke failed: " + m.getName(), ex);
                                    }
                                }
                                FileLog.i(TAG, "Circulate direct inject: notified " + listeners.size() + " listeners via " + m.getName());
                                return;
                            }
                        }
                    }
                }
            }
            if (!foundList) {
                FileLog.w(TAG, "No List fields found in CirculateDeviceManager");
            }
        } catch (Throwable t) {
            FileLog.w(TAG, "Circulate direct inject: listener notification failed (non-critical)", t);
        }
    }

    /**
     * CommonScope 进程 hook — 用它的 native libnsp.so 做投屏
     */
    private void installCommonScopeHooks(
            XposedInterface iface, ClassLoader classLoader, String process) {
        FileLog.i(TAG, "event=common_scope_loaded process=" + process);
        try {
            dev.hyperall.hook.CommonScopeHook.install(iface, classLoader);
            FileLog.i(TAG, "event=common_scope_hooks_installed");
        } catch (Throwable t) {
            FileLog.e(TAG, "event=common_scope_hooks_failed", t);
        }
    }

    /**
     * system_server hook — 投屏时阻止锁屏停止 MediaProjection
     *
     * 原理: hook PowerManager.isInteractive() 和 Display.getState()
     * 当 NspSession 标记文件存在时，返回"屏幕亮着"，防止系统停止投影。
     * 标记文件由 NspSession 在 startInternal/stopInternal 中写入/删除。
     */
    private void installSystemServerHooks(XposedInterface iface, ClassLoader classLoader) {
        FileLog.i(TAG, "event=system_server_hooks_install");
        try {
            // Hook PowerManager.isInteractive — 投屏时假装屏幕亮着
            Class<?> pmClass = classLoader.loadClass("android.os.PowerManager");
            java.lang.reflect.Method isInteractive = pmClass.getDeclaredMethod("isInteractive");

            iface.hook(isInteractive)
                    .setId("hyperall_ss_screen_on")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (dev.hyperall.hook.nsp.NspSession.isCastingActive()) {
                            return true;
                        }
                        return chain.proceed();
                    });
            FileLog.i(TAG, "SystemServer: PowerManager.isInteractive() hook registered");

            // Hook Display.getState — 投屏时假装屏幕亮着
            Class<?> displayClass = classLoader.loadClass("android.view.Display");
            java.lang.reflect.Method getState = displayClass.getDeclaredMethod("getState");

            iface.hook(getState)
                    .setId("hyperall_ss_display_state")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (dev.hyperall.hook.nsp.NspSession.isCastingActive()) {
                            return 2; // Display.STATE_ON
                        }
                        return chain.proceed();
                    });
            FileLog.i(TAG, "SystemServer: Display.getState() hook registered");

            // Hook PhoneWindowManager.init() — 获取 Context + 注册息屏广播
            // （原版 fakeScreen 的做法）
            Class<?> pwmClass = classLoader.loadClass("com.android.server.policy.PhoneWindowManager");
            java.lang.reflect.Method initMethod = null;
            for (java.lang.reflect.Method m : pwmClass.getDeclaredMethods()) {
                if ("init".equals(m.getName())) {
                    initMethod = m;
                    break;
                }
            }
            if (initMethod != null) {
                java.lang.reflect.Method finalInitMethod = initMethod;
                iface.hook(finalInitMethod)
                        .setId("hyperall_ss_pwm_init")
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            // 从 PhoneWindowManager 实例提取 Context
                            try {
                                Object thisObj = chain.getThisObject();
                                android.content.Context ctx = extractContext(thisObj, pwmClass);
                                if (ctx != null) {
                                    registerSleepReceiver(ctx, classLoader);
                                    FileLog.i(TAG, "SystemServer: TOGGLE_SLEEP receiver registered");
                                } else {
                                    FileLog.w(TAG, "SystemServer: failed to extract Context");
                                }
                            } catch (Throwable t) {
                                FileLog.e(TAG, "SystemServer: receiver registration failed", t);
                            }
                            return result;
                        });
            FileLog.i(TAG, "SystemServer: PhoneWindowManager.init() hook registered");
            } else {
                FileLog.w(TAG, "SystemServer: PhoneWindowManager.init() not found");
            }

        } catch (Throwable t) {
            FileLog.e(TAG, "SystemServer hooks failed", t);
        }
    }

    /** 从 PhoneWindowManager 实例反射获取 Context */
    private android.content.Context extractContext(Object thisObj, Class<?> pwmClass) {
        Class<?> cls = pwmClass;
        while (cls != null && cls != Object.class) {
            try {
                java.lang.reflect.Field f = cls.getDeclaredField("mContext");
                f.setAccessible(true);
                Object val = f.get(thisObj);
                if (val instanceof android.content.Context) return (android.content.Context) val;
            } catch (Throwable ignored) {}
            cls = cls.getSuperclass();
        }
        return null;
    }

    /** 注册 TOGGLE_SLEEP 广播 + SurfaceControl.setDisplayPowerMode */
    private void registerSleepReceiver(android.content.Context ctx, ClassLoader classLoader) {
        try {
            android.os.IBinder displayToken = getDisplayToken(classLoader);
            if (displayToken == null) {
                FileLog.w(TAG, "SystemServer: display token is null");
                return;
            }
            boolean[] screenOff = {false};

            android.content.IntentFilter filter = new android.content.IntentFilter("dev.hyperall.TOGGLE_SLEEP");
            android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context ctx, android.content.Intent intent) {
                    try {
                        int mode = screenOff[0] ? 2 : 0;
                        Class.forName("android.view.SurfaceControl")
                                .getMethod("setDisplayPowerMode", android.os.IBinder.class, int.class)
                                .invoke(null, displayToken, mode);
                        screenOff[0] = !screenOff[0];
                        FileLog.i(TAG, "SystemServer: display power mode=" + mode);
                    } catch (Throwable t) {
                        FileLog.e(TAG, "SystemServer: setDisplayPowerMode failed", t);
                    }
                }
            };
            ctx.registerReceiver(receiver, filter, android.content.Context.RECEIVER_EXPORTED);
            FileLog.i(TAG, "SystemServer: receiver registered, token=" + displayToken);
        } catch (Throwable t) {
            FileLog.e(TAG, "registerSleepReceiver failed", t);
        }
    }

    private android.os.IBinder getDisplayToken(ClassLoader classLoader) {
        try {
            // Android 14+: DisplayControl
            Class<?> dcClass = Class.forName("android.hardware.display.DisplayControl");
            long[] ids = (long[]) dcClass.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                return (android.os.IBinder) dcClass
                        .getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
            }
        } catch (Throwable ignored) {}
        try {
            // Fallback: SurfaceControl.getBuiltInDisplay(0)
            return (android.os.IBinder) Class.forName("android.view.SurfaceControl")
                    .getMethod("getBuiltInDisplay", int.class).invoke(null, 0);
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * MiLink 的设备发现/列表逻辑分布在多个进程。
     * LeLink 设备扫描在 ProtocolManager 中，通常运行在 :core 或主进程。
     */
    private boolean isTargetMiLinkProcess(String process) {
        if (process == null) return false;
        // 接受所有 milink 相关进程
        return process.startsWith("com.milink.service")
                || process.startsWith("com.milink.crossdeviceservice")
                || process.startsWith("com.milink.runtime");
    }

    public interface MiLinkProcess {
        String MAIN = "com.milink.service";
        String CORE = "com.milink.service:core";
        String UI = "com.milink.service:ui";
        String AUDIO = "com.milink.service:audio";
    }

    private static void setField(Class<?> cls, Object obj, String name, Object value) {
        try {
            java.lang.reflect.Field f = cls.getField(name);
            f.set(obj, value);
        } catch (NoSuchFieldException e) {
            try {
                java.lang.reflect.Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                f.set(obj, value);
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }
}