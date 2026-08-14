# HyperAll 设备适配指南

## 架构概述

HyperAll 是 LSPosed 模块，通过 hook MiLink（`com.milink.service`）将第三方设备注入 HyperOS 妙享中心。

**核心原则：每种设备类型独立包名，独立 hook，互不干扰。**

## 目录结构

```
dev.hyperall/
├── HyperAllModule.java          # 模块入口，按包名分发到各设备 hook
├── FileLog.java                  # 统一日志（logcat + /sdcard/Download/hyperall.log）
├── hook/
│   ├── CirculateHook.java        # 通用：设备注入到 CirculateDeviceManager
│   ├── BrowseHook.java           # 通用：LeLink 设备发现注入
│   ├── BluetoothProcessHook.java # 通用：蓝牙进程 hook
│   ├── SSDPDiscovery.java        # 通用：SSDP 设备扫描
│   │
│   ├── speaker/                  # ← 音箱适配（ESP32 DLNA）
│   │   ├── SpeakerHook.java      # 音箱专用 hook（AudioServiceControl 等）
│   │   └── SpeakerConfig.java    # 音箱设备配置
│   │
│   └── caster/                   # ← 投屏器适配（新增）
│       ├── CasterHook.java       # 投屏器专用 hook（DisplayServiceControl 等）
│       └── CasterConfig.java     # 投屏器设备配置
│
└── model/
    └── DeviceConfig.java         # 通用设备配置基类
```

## 适配步骤

### 1. 创建设备配置类

在 `dev.hyperall.model` 下创建配置类：

```java
package dev.hyperall.model;

/**
 * 投屏器设备配置
 */
public class CasterDeviceConfig {
    public static final String DEFAULT_UID = "你的设备UUID";
    public static final String DEFAULT_NAME = "My Caster";
    public static final String DEFAULT_IP = "192.168.4.1";
    public static final int DEFAULT_PORT = 8080;

    public String uid;
    public String name;
    public String ip;
    public int port;
    public String manufacturer;
    public String devicesType;  // 关键：决定卡片类型

    public CasterDeviceConfig() {
        this.uid = DEFAULT_UID;
        this.name = DEFAULT_NAME;
        this.ip = DEFAULT_IP;
        this.port = DEFAULT_PORT;
        this.manufacturer = "YourBrand";
        this.devicesType = "Display";  // 投屏器用 Display
    }
}
```

**devicesType 决定卡片类型：**
| devicesType | 卡片样式 | 控制面板 |
|---|---|---|
| `"Sound"` | 音箱卡片 | 音量、播放/暂停、切歌 |
| `"Display"` | 投屏卡片 | 投屏/断开、音量 |
| `"TV"` | 电视卡片 | 投屏、遥控器 |
| `"Speaker"` | 旧版音箱 | 同 Sound |

### 2. 创建设备 Hook 类

在 `dev.hyperall.hook.caster` 下创建：

```java
package dev.hyperall.hook.caster;

import android.util.Log;
import dev.hyperall.FileLog;
import dev.hyperall.model.CasterDeviceConfig;
import io.github.libxposed.api.XposedInterface;

/**
 * 投屏器专用 hook
 */
public class CasterHook {

    private static final String TAG = "HyperAll.Caster";

    /**
     * 安装投屏器相关 hook
     * 在 HyperAllModule.installMiLinkHooks() 中调用
     */
    public static void install(
            XposedInterface iface,
            ClassLoader classLoader,
            CasterDeviceConfig config
    ) {
        Log.i(TAG, "install START device=" + config.name);

        // 1. hook 投屏控制类（根据逆向结果填写）
        // installDisplayServiceControlHook(iface, classLoader, config);

        // 2. hook 设备发现（如果需要自定义发现协议）
        // installDiscoveryHook(iface, classLoader, config);

        // 3. hook 媒体推送（如果需要拦截推送流）
        // installMediaPushHook(iface, classLoader, config);

        Log.i(TAG, "install COMPLETE");
    }
}
```

### 3. 在 HyperAllModule 中注册

```java
// HyperAllModule.java → installMiLinkHooks()

// 音箱适配
ESP32DeviceConfig speakerConfig = new ESP32DeviceConfig();
SpeakerHook.install(this, classLoader, speakerConfig);

// 投屏器适配（新增）
CasterDeviceConfig casterConfig = new CasterDeviceConfig();
CasterHook.install(this, classLoader, casterConfig);
```

### 4. 设备注入（通用 CirculateHook）

所有设备都通过 `CirculateHook` 注入到 CirculateDeviceManager：

```java
// 创建 CirculateDeviceInfo
Object deviceInfo = CirculateHook.createCirculateDeviceInfo(classLoader, config);

// 设置设备类型（决定卡片样式）
setField(cdiClass, deviceInfo, "devicesType", config.devicesType);

// 设置事件类型（必须是 CAST）
Object castEvent = Enum.valueOf((Class<Enum>) eventClass, "CAST");
cdiClass.getField("event").set(deviceInfo, castEvent);

// 设置可独立播放
setField(cdiClass, deviceInfo, "canAlonePlay", 1);

// 注入到缓存
masterCache.put(config.uid, deviceInfo);
```

### 5. 设备发现（SSDPDiscovery）

通用 SSDP 发现已内置。如需自定义协议：

```java
public static void installCustomDiscovery(
        XposedInterface iface,
        ClassLoader classLoader,
        CasterDeviceConfig config
) {
    // 方案A: hook 应用层发现协议
    // 方案B: 自实现 mDNS/SSDP 扫描
    // 方案C: 直接注入静态设备列表
}
```

## 关键常量

### CirculateServiceInfo protocolType
| protocolType | 协议 | 用途 |
|---|---|---|
| `65536` (0x10000) | MiPlay Audio | 音箱音频推送 |
| `131072` (0x20000) | MiPlay Display | 投屏推送 |
| `262144` (0x40000) | DLNA | 标准 DLNA |

### CirculateDeviceInfo 关键字段
```java
devicesType    // "Sound" / "Display" / "TV" — 决定卡片类型
event          // Enum CAST — 必须设置
canAlonePlay   // 1 = 可独立播放
id             // 设备 UUID
name           // 显示名称
ipMap          // IP 地址 Map（key="default"）
circulateServices  // Set<CirculateServiceInfo> — 服务列表
```

### R8 混淆后的 AudioServiceControl 方法
```java
// com.miui.circulate.api.protocol.audio.e
q(CirculateDeviceInfo)  → play（投屏到设备）
M(CirculateDeviceInfo)  → stop（停止投屏）
N(String)               → checkConnect（检查连接状态）
```

## 注意事项

1. **每个进程独立安装 hook** — MiLink 有 8+ 进程（:audio/:core/:ui/:provider 等），不要用 AtomicBoolean 阻止多进程安装
2. **FileLog + Log.i 双写** — FileLog 写文件，Log.i 写 logcat，确保日志不丢
3. **PROTECTIVE 异常模式** — 所有 hook 用 `setExceptionMode(PROTECTIVE)` 防止崩溃
4. **设备 UUID 必须唯一** — 不同设备类型用不同 UUID，避免缓存冲突
5. **circulateServices 必须包含 serviceInfo** — 否则 UI 不显示控制面板

## 新设备适配 Checklist

- [ ] 创建 `XxxDeviceConfig` 类（model 包）
- [ ] 创建 `XxxHook` 类（hook.xxx 包）
- [ ] 确定 `devicesType`（Sound/Display/TV）
- [ ] 确定 `protocolType`（65536/131072/262144）
- [ ] 实现设备发现（SSDP/mDNS/静态注入）
- [ ] 实现控制命令（DLNA SOAP/自定义协议）
- [ ] 在 `HyperAllModule` 注册 hook
- [ ] 测试：卡片显示 → 点击 → 控制面板 → 推送成功
