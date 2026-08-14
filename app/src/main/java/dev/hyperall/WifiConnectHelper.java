package dev.hyperall;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * 同屏器 WiFi AP 自动连接
 *
 * 同屏器 WiFi AP: CommonScope-XXXXXX / 密码 12345678
 * SSID 从 BLE 发现获取（WiFi 名称 = 蓝牙名称）
 */
public class WifiConnectHelper {

    private static final String TAG = "HyperAll.Wifi";
    private static final String DONGLE_PASSWORD = "12345678";
    private static final long CONNECT_TIMEOUT_MS = 15000;

    public interface Callback {
        void onConnected(Network network);
        void onFailed(String reason);
    }

    /**
     * 检查当前是否已连接同屏器 WiFi（任何 CommonScope/CSNG 前缀）
     */
    public static boolean isDongleWifiConnected(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return false;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null || info.getSSID() == null) return false;
            return info.getSSID().contains("CommonScope") || info.getSSID().contains("CSNG");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 连接同屏器 WiFi
     * @param ssid 同屏器 WiFi 名称（从 BLE 发现获取）
     */
    public static void connect(Context ctx, String ssid, Callback callback) {
        Log.d(TAG, "connect() called, ssid=" + ssid);

        // 先检查是否已连接
        if (isDongleWifiConnected(ctx)) {
            Log.d(TAG, "Already on dongle WiFi");
            callback.onConnected(null);
            return;
        }

        new Thread(() -> {
            try {
                connectInternal(ctx, ssid, callback);
            } catch (Throwable t) {
                Log.e(TAG, "Connect failed: " + t, t);
                new Handler(Looper.getMainLooper()).post(() -> callback.onFailed(t.getMessage()));
            }
        }, "wifi-connect").start();
    }

    private static void connectInternal(Context ctx, String ssid, Callback callback) throws Throwable {
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            Log.e(TAG, "No WifiManager");
            new Handler(Looper.getMainLooper()).post(() -> callback.onFailed("无 WifiManager"));
            return;
        }

        // 确保 WiFi 开启
        if (!wm.isWifiEnabled()) {
            Log.d(TAG, "Enabling WiFi...");
            wm.setWifiEnabled(true);
            Thread.sleep(2000);
        }

        Log.d(TAG, "Connecting to " + ssid + "...");

        // 方案 A: 反射调用 WifiManager.connectivityManager (隐藏 API)
        if (connectHiddenApi(ctx, wm, ssid, callback)) return;

        // 方案 B: 旧版 API
        Log.d(TAG, "Hidden API failed, trying legacy...");
        if (connectLegacy(ctx, wm, ssid, callback)) return;

        // 方案 C: WifiNetworkSpecifier（兜底，会弹确认框）
        Log.d(TAG, "Legacy failed, trying specifier...");
        connectWithSpecifier(ctx, ssid, callback);
    }

    /**
     * 通过反射调用 WifiManager.connectivityManager() 获取隐藏的 connect 方法
     * Android 10+ 系统 app 可用
     */
    private static boolean connectHiddenApi(Context ctx, WifiManager wm, String ssid, Callback callback) {
        try {
            // 尝试调用 WifiManager.connectivityManager() 获取 ConnectivityManager
            Method getCmMethod = WifiManager.class.getDeclaredMethod("connectivityManager");
            getCmMethod.setAccessible(true);
            Object cmImpl = getCmMethod.invoke(wm);
            if (cmImpl == null) {
                Log.w(TAG, "connectivityManager() returned null");
                return false;
            }
            Log.d(TAG, "Got connectivityManager: " + cmImpl.getClass().getName());

            // 尝试调用 connect(WifiConfiguration) 方法
            WifiConfiguration config = new WifiConfiguration();
            config.SSID = "\"" + ssid + "\"";
            config.preSharedKey = "\"" + DONGLE_PASSWORD + "\"";
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);

            // 查找 connect 方法
            for (Method m : cmImpl.getClass().getDeclaredMethods()) {
                if (m.getName().equals("connect") && m.getParameterCount() == 1) {
                    Log.d(TAG, "Found connect method: " + m);
                    m.setAccessible(true);
                    m.invoke(cmImpl, config);
                    Log.d(TAG, "connect() called via reflection");

                    // 等待连接
                    for (int i = 0; i < 30; i++) {
                        Thread.sleep(500);
                        if (isDongleWifiConnected(ctx)) {
                            Log.d(TAG, "WiFi connected via hidden API!");
                            bindNetwork(ctx);
                            new Handler(Looper.getMainLooper()).post(() -> callback.onConnected(null));
                            return true;
                        }
                    }
                    Log.w(TAG, "Hidden API connect timeout");
                    return false;
                }
            }
            Log.w(TAG, "No connect(WifiConfiguration) method found");
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "Hidden API error: " + t);
            return false;
        }
    }

    /**
     * 旧版 API — 系统进程可直接连接
     */
    private static boolean connectLegacy(Context ctx, WifiManager wm, String ssid, Callback callback) {
        try {
            WifiConfiguration config = new WifiConfiguration();
            config.SSID = "\"" + ssid + "\"";
            config.preSharedKey = "\"" + DONGLE_PASSWORD + "\"";
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);

            int netId = wm.addNetwork(config);
            Log.d(TAG, "addNetwork returned: " + netId);
            if (netId == -1) {
                Log.w(TAG, "addNetwork failed");
                return false;
            }

            wm.disconnect();
            wm.enableNetwork(netId, true);
            wm.reconnect();
            Log.d(TAG, "Legacy connect initiated, netId=" + netId);

            // 等待连接
            for (int i = 0; i < 30; i++) {
                Thread.sleep(500);
                if (isDongleWifiConnected(ctx)) {
                    Log.d(TAG, "WiFi connected (legacy)!");
                    bindNetwork(ctx);
                    new Handler(Looper.getMainLooper()).post(() -> callback.onConnected(null));
                    return true;
                }
            }
            Log.w(TAG, "Legacy timeout");
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "Legacy error: " + t);
            return false;
        }
    }

    /**
     * 新版 API — 兜底，会弹确认框
     */
    private static void connectWithSpecifier(Context ctx, String ssid, Callback callback) {
        Handler mainHandler = new Handler(Looper.getMainLooper());

        try {
            WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder()
                    .setSsid(ssid)
                    .setWpa2Passphrase(DONGLE_PASSWORD)
                    .build();

            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .setNetworkSpecifier(specifier)
                    .build();

            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                mainHandler.post(() -> callback.onFailed("无 ConnectivityManager"));
                return;
            }

            final boolean[] done = {false};
            final Object lock = new Object();

            ConnectivityManager.NetworkCallback netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    synchronized (lock) {
                        if (done[0]) return;
                        done[0] = true;
                    }
                    Log.d(TAG, "WiFi connected (specifier)");
                    cm.bindProcessToNetwork(network);
                    mainHandler.post(() -> callback.onConnected(network));
                }

                @Override
                public void onUnavailable() {
                    synchronized (lock) {
                        if (done[0]) return;
                        done[0] = true;
                    }
                    mainHandler.post(() -> callback.onFailed("连接被拒绝"));
                }
            };

            mainHandler.post(() -> {
                try {
                    cm.requestNetwork(request, netCallback);
                } catch (Throwable t) {
                    synchronized (lock) {
                        if (done[0]) return;
                        done[0] = true;
                    }
                    callback.onFailed("requestNetwork: " + t.getMessage());
                }
            });

            Thread.sleep(CONNECT_TIMEOUT_MS);
            synchronized (lock) {
                if (!done[0]) {
                    done[0] = true;
                    try { cm.unregisterNetworkCallback(netCallback); } catch (Exception ignored) {}
                    mainHandler.post(() -> callback.onFailed("连接超时"));
                }
            }
        } catch (Throwable t) {
            mainHandler.post(() -> callback.onFailed(t.getMessage()));
        }
    }

    private static void bindNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            for (Network net : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    cm.bindProcessToNetwork(net);
                    Log.d(TAG, "Bound to network");
                    return;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "bindNetwork failed: " + e);
        }
    }
}
