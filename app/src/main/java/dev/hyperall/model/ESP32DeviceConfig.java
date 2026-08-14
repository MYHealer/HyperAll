package dev.hyperall.model;

/**
 * ESP32-S3 DLNA 设备配置
 * 从 ESP32 固件 dlna.c 中提取的常量
 */
public class ESP32DeviceConfig {
    public static final String DEFAULT_UID = "8db0797a-f01a-4949-8f59-51188b18180b";
    public static final String DEFAULT_NAME = "ESP32 Audio";
    public static final String DEFAULT_IP = "192.168.4.1";
    public static final int DEFAULT_PORT = 8080;
    public static final String DEFAULT_MANUFACTURER = "Espressif";

    public String uid;
    public String name;
    public String ip;
    public int port;
    public String manufacturer;

    public ESP32DeviceConfig() {
        this(DEFAULT_UID, DEFAULT_NAME, DEFAULT_IP, DEFAULT_PORT, DEFAULT_MANUFACTURER);
    }

    public ESP32DeviceConfig(String uid, String name, String ip, int port, String manufacturer) {
        this.uid = uid;
        this.name = name;
        this.ip = ip;
        this.port = port;
        this.manufacturer = manufacturer;
    }
}
