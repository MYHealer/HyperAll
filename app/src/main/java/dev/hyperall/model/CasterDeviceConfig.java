package dev.hyperall.model;

/**
 * 天鑫同屏器 (CommonScope) 设备配置
 * 从 E:\投屏 逆向工程中提取的常量
 *
 * 设备特征:
 *   - BLE 名称: "CommonScope-2C07D4" (与 WiFi AP 同名)
 *   - WiFi AP: "CommonScope-2C07D4" (PSK: 12345678)
 *   - 投屏协议: NSP (Network Screen Protocol) over TCP (PCAPdroid 确认)
 *   - 默认投屏端: 192.168.1.1:4053
 */
public class CasterDeviceConfig {
    public static final String DEFAULT_UID = "a3c7e1f2-9b4d-4e8a-b6c5-d2f0a8e71234";
    public static final String DEFAULT_NAME = "CommonScope";
    public static final String DEFAULT_IP = "192.168.1.1";
    public static final int DEFAULT_PORT = 0; // NSP 端口由协议层动态确定
    public static final String DEFAULT_MANUFACTURER = "TianXin";

    public String uid;
    public String name;
    public String ip;
    public int port;
    public String manufacturer;

    public CasterDeviceConfig() {
        this(DEFAULT_UID, DEFAULT_NAME, DEFAULT_IP, DEFAULT_PORT, DEFAULT_MANUFACTURER);
    }

    public CasterDeviceConfig(String uid, String name, String ip, int port, String manufacturer) {
        this.uid = uid;
        this.name = name;
        this.ip = ip;
        this.port = port;
        this.manufacturer = manufacturer;
    }
}
