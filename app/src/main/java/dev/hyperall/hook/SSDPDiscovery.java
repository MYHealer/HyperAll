package dev.hyperall.hook;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.CopyOnWriteArrayList;

import dev.hyperall.FileLog;

/**
 * SSDP/UPnP 设备发现
 * 类似网易云 CyberGarage 的 ControlPoint.search()
 * 主动搜索局域网内的 DLNA MediaRenderer 设备
 */
public class SSDPDiscovery {

    private static final String TAG = "HyperAll.SSDP";
    private static final String SSDP_ADDRESS = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final int DISCOVERY_TIMEOUT = 5000;

    /**
     * SSDP M-SEARCH 请求，搜索 MediaRenderer 和 MediaServer
     */
    private static final String MSEARCH_RENDERER = "M-SEARCH * HTTP/1.1\r\n"
            + "HOST: 239.255.255.250:1900\r\n"
            + "MAN: \"ssdp:discover\"\r\n"
            + "MX: 5\r\n"
            + "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n"
            + "\r\n";

    private static final String MSEARCH_ROOT = "M-SEARCH * HTTP/1.1\r\n"
            + "HOST: 239.255.255.250:1900\r\n"
            + "MAN: \"ssdp:discover\"\r\n"
            + "MX: 5\r\n"
            + "ST: ssdp:all\r\n"
            + "\r\n";

    public interface DeviceFoundCallback {
        void onDeviceFound(String ip, int port, String friendlyName, String uuid, String location);
    }

    /**
     * 异步搜索局域网 DLNA MediaRenderer
     */
    public static void searchAsync(Context context, DeviceFoundCallback callback) {
        new Thread(() -> {
            try {
                search(context, callback);
            } catch (Throwable t) {
                FileLog.e(TAG, "SSDP search failed", t);
            }
        }, "ssdp-discovery").start();
    }

    /**
     * 同步搜索，发送 SSDP M-SEARCH 并收集响应
     * 需要 MulticastLock 才能接收 UDP 多播响应
     */
    public static void search(Context context, DeviceFoundCallback callback) {
        FileLog.i(TAG, "Starting SSDP discovery for MediaRenderer...");
        CopyOnWriteArrayList<String> seenLocations = new CopyOnWriteArrayList<>();
        WifiManager.MulticastLock multicastLock = null;

        try {
            // 获取 MulticastLock，否则 Android 会过滤 UDP 多播包
            WifiManager wifiManager = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifiManager != null) {
                multicastLock = wifiManager.createMulticastLock("hyperall_ssdp");
                multicastLock.setReferenceCounted(true);
                multicastLock.acquire();
                FileLog.i(TAG, "MulticastLock acquired");
            }

            InetAddress ssdpAddr = InetAddress.getByName(SSDP_ADDRESS);

            // 绑定到随机端口，setReuseAddress 允许共享
            MulticastSocket socket = new MulticastSocket();
            socket.setReuseAddress(true);
            socket.setTimeToLive(4);
            socket.setSoTimeout(6000);

            // 加入多播组接收响应
            socket.joinGroup(ssdpAddr);

            // 先发 MediaRenderer 搜索，再发 ssdp:all 搜索
            byte[] searchData1 = MSEARCH_RENDERER.getBytes("UTF-8");
            DatagramPacket searchPacket1 = new DatagramPacket(
                    searchData1, searchData1.length, ssdpAddr, SSDP_PORT);
            socket.send(searchPacket1);

            byte[] searchData2 = MSEARCH_ROOT.getBytes("UTF-8");
            DatagramPacket searchPacket2 = new DatagramPacket(
                    searchData2, searchData2.length, ssdpAddr, SSDP_PORT);
            socket.send(searchPacket2);
            FileLog.i(TAG, "M-SEARCH sent (MediaRenderer + ssdp:all), waiting responses...");

            // 收集响应
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + 6000;

            while (System.currentTimeMillis() < deadline) {
                try {
                    DatagramPacket response = new DatagramPacket(buf, buf.length);
                    socket.receive(response);

                    String data = new String(response.getData(), 0, response.getLength(), "UTF-8");
                    String location = extractHeader(data, "LOCATION");
                    String st = extractHeader(data, "ST");

                    if (location != null && !seenLocations.contains(location)) {
                        seenLocations.add(location);
                        FileLog.i(TAG, "Found: " + location + " ST=" + st);
                        // 只处理 MediaRenderer 类型（或包含 upnp 的根设备）
                        if (st != null && (st.contains("MediaRenderer") || st.contains("rootdevice"))) {
                            fetchDeviceDescription(location, callback);
                        }
                    }
                } catch (java.net.SocketTimeoutException e) {
                    break;
                }
            }

            socket.leaveGroup(ssdpAddr);
            socket.close();
            FileLog.i(TAG, "SSDP discovery complete, found " + seenLocations.size() + " responses");

            // 后备: 如果 SSDP 没找到设备，用 HTTP 扫描局域网
            if (seenLocations.isEmpty()) {
                FileLog.i(TAG, "SSDP found nothing, falling back to HTTP scan...");
                networkScan(context, callback, seenLocations);
            }

        } catch (Throwable t) {
            FileLog.e(TAG, "SSDP search error", t);
        } finally {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
                FileLog.d(TAG, "MulticastLock released");
            }
        }
    }

    /**
     * 获取设备描述 XML，提取 friendlyName、UUID 等
     */
    private static void fetchDeviceDescription(String location, DeviceFoundCallback callback) {
        try {
            URL url = new URL(location);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            conn.disconnect();

            String xml = sb.toString();
            String friendlyName = extractXmlTag(xml, "friendlyName");
            String udn = extractXmlTag(xml, "UDN");
            String uuid = udn != null ? udn.replace("uuid:", "") : null;

            FileLog.i(TAG, "Device: " + friendlyName + " UUID=" + uuid + " location=" + location);

            if (friendlyName != null && uuid != null) {
                int port = url.getPort();
                if (port <= 0) port = 80;
                callback.onDeviceFound(url.getHost(), port, friendlyName, uuid, location);
            }

        } catch (Throwable t) {
            FileLog.w(TAG, "fetchDeviceDescription failed: " + location, t);
        }
    }

    /**
     * HTTP 网络扫描 - 扫描局域网子网查找 DLNA MediaRenderer
     * SSDP 失败时的后备方案
     */
    private static void networkScan(Context context, DeviceFoundCallback callback, CopyOnWriteArrayList<String> seenLocations) {
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;

            int ip = wm.getConnectionInfo().getIpAddress();
            if (ip == 0) return;

            // 获取子网前缀 (如 192.168.110)
            String prefix = String.format("%d.%d.%d",
                    ip & 0xFF, (ip >> 8) & 0xFF, (ip >> 16) & 0xFF);

            FileLog.i(TAG, "Scanning " + prefix + ".1-254 on port 8080...");

            // 并发扫描子网所有 IP
            java.util.concurrent.ExecutorService executor =
                    java.util.concurrent.Executors.newFixedThreadPool(32);
            java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(254);

            for (int i = 1; i <= 254; i++) {
                final String host = prefix + "." + i;
                executor.submit(() -> {
                    try {
                        String url = "http://" + host + ":8080/device.xml";
                        java.net.HttpURLConnection conn =
                                (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                        conn.setConnectTimeout(500);
                        conn.setReadTimeout(500);
                        conn.setRequestMethod("GET");

                        if (conn.getResponseCode() == 200) {
                            java.io.InputStream is = conn.getInputStream();
                            byte[] buf = new byte[2048];
                            int n = is.read(buf);
                            is.close();
                            String xml = new String(buf, 0, Math.max(n, 0), "UTF-8");

                            if (xml.contains("MediaRenderer") || xml.contains("AVTransport")) {
                                String friendlyName = extractXmlTag(xml, "friendlyName");
                                String udn = extractXmlTag(xml, "UDN");
                                String uuid = udn != null ? udn.replace("uuid:", "") : null;

                                if (friendlyName != null && uuid != null && !seenLocations.contains(url)) {
                                    seenLocations.add(url);
                                    FileLog.i(TAG, "HTTP scan found: " + friendlyName
                                            + " at " + host + ":8080 UUID=" + uuid);
                                    callback.onDeviceFound(host, 8080, friendlyName, uuid, url);
                                }
                            }
                        }
                        conn.disconnect();
                    } catch (Throwable ignored) {}
                    latch.countDown();
                });
            }

            latch.await(8, java.util.concurrent.TimeUnit.SECONDS);
            executor.shutdownNow();
            FileLog.i(TAG, "HTTP scan complete, total found: " + seenLocations.size());

        } catch (Throwable t) {
            FileLog.w(TAG, "HTTP network scan failed", t);
        }
    }

    private static String extractHeader(String data, String header) {
        String prefix = header + ":";
        for (String line : data.split("\r\n")) {
            if (line.toUpperCase().startsWith(prefix.toUpperCase())) {
                return line.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    private static String extractXmlTag(String xml, String tag) {
        int start = xml.indexOf("<" + tag + ">");
        int end = xml.indexOf("</" + tag + ">");
        if (start >= 0 && end > start) {
            return xml.substring(start + tag.length() + 2, end).trim();
        }
        return null;
    }
}
