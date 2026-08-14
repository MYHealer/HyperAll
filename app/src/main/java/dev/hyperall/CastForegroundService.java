package dev.hyperall;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import dev.hyperall.hook.nsp.NspSession;

/**
 * 投屏前台服务
 *
 * 流程: 绑定 WiFi → 获取 MediaProjection → 启动 NspSession
 * 通知栏"息屏"按钮: 黑色覆盖 + 禁触摸，按电源键退出
 */
public class CastForegroundService extends Service {

    private static final String TAG = "HyperAll.CastFg";
    private static final String CHANNEL_ID = "hyperall_cast";
    private static final int NOTIF_ID = 1002;

    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_DONGLE_IP = "dongle_ip";
    public static final String EXTRA_DONGLE_PORT = "dongle_port";

    private PowerManager.WakeLock mWakeLock;
    private ConnectivityManager.NetworkCallback mNetworkCallback;
    private WindowManager mWm;
    private View mBlackOverlay;
    private volatile boolean mOverlayShowing = false;
    private BroadcastReceiver mScreenReceiver;
    private BroadcastReceiver mVolumeReceiver;

    public static void start(Context ctx, int resultCode, Intent resultData, String ip, int port) {
        Intent intent = new Intent(ctx, CastForegroundService.class);
        intent.putExtra(EXTRA_RESULT_CODE, resultCode);
        intent.putExtra(EXTRA_RESULT_DATA, resultData);
        intent.putExtra(EXTRA_DONGLE_IP, ip);
        intent.putExtra(EXTRA_DONGLE_PORT, port);
        ctx.startForegroundService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIF_ID, buildNotification(false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        PowerManager pm = getSystemService(PowerManager.class);
        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hyperall:cast");
        mWakeLock.acquire();
        Log.d(TAG, "WakeLock acquired");

        // 监听电源键 → 移除黑屏覆盖
        mScreenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(action) && mOverlayShowing) {
                    hideBlackOverlay();
                    Log.d(TAG, "Power button pressed, overlay removed");
                } else if ("dev.hyperall.REMOTE_KEY".equals(action)) {
                    int keyCode = intent.getIntExtra("key_code", -1);
                    Log.d(TAG, "Remote key: keyCode=" + keyCode);
                    NspSession.sendRemoteKey(keyCode);
                } else if ("dev.hyperall.STOP_CAST".equals(action)) {
                    Log.d(TAG, "Remote: stop casting");
                    stopSelf();
                } else if ("dev.hyperall.TOGGLE_SLEEP".equals(action)) {
                    Log.d(TAG, "Remote: toggle sleep");
                    toggleOverlay();
                }
            }
        };
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction("dev.hyperall.REMOTE_KEY");
        filter.addAction("dev.hyperall.STOP_CAST");
        filter.addAction("dev.hyperall.TOGGLE_SLEEP");
        registerReceiver(mScreenReceiver, filter, Context.RECEIVER_EXPORTED);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 处理通知栏按钮
        if (intent != null && "TOGGLE_SLEEP".equals(intent.getAction())) {
            toggleOverlay();
            return START_STICKY;
        }
        if (intent != null && "SWITCH_MODE".equals(intent.getAction())) {
            dev.hyperall.hook.nsp.NspSession.sendRemoteKey(24); // 模拟 volum_add
            return START_STICKY;
        }

        if (intent == null || !intent.hasExtra(EXTRA_RESULT_CODE)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        String ip = intent.getStringExtra(EXTRA_DONGLE_IP);
        int port = intent.getIntExtra(EXTRA_DONGLE_PORT, 4053);

        new Thread(() -> {
            try {
                Log.d(TAG, "Pipeline start: ip=" + ip + ":" + port);

                // 先连同屏器 WiFi（如果需要）
                ensureDongleWifi(ip);

                // 等 WiFi 完全连接再绑定网络
                Thread.sleep(2000);
                bindToCurrentWifi();

                Log.d(TAG, "Getting MediaProjection...");
                MediaProjectionManager mpm = (MediaProjectionManager)
                        getSystemService(MEDIA_PROJECTION_SERVICE);
                MediaProjection projection = mpm.getMediaProjection(resultCode, resultData);
                Log.d(TAG, "projection=" + (projection != null));

                if (projection == null) {
                    Log.e(TAG, "MediaProjection is null!");
                    stopSelf();
                    return;
                }

                Log.d(TAG, "Starting NspSession...");
                NspSession.start(projection, ip, port);
                Log.d(TAG, "NspSession started OK");

            } catch (Throwable t) {
                Log.e(TAG, "Pipeline failed: " + t, t);
                stopSelf();
            }
        }, "cast-pipeline").start();

        return START_STICKY;
    }

    // ========== 伪装息屏（system_server 广播控制） ==========

    private View mTouchBlocker;

    private void showBlackOverlay() {
        if (mOverlayShowing) return;
        try {
            // 发广播给 system_server 关闭屏幕
            sendBroadcast(new Intent("dev.hyperall.TOGGLE_SLEEP"));

            mOverlayShowing = true;
            updateNotification(true);

            // 监听音量键广播 → 退出息屏（带防抖）
            mVolumeReceiver = new BroadcastReceiver() {
                private long mLastTrigger = 0;
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (!mOverlayShowing) return;
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - mLastTrigger < 3000) return;
                    mLastTrigger = now;
                    Log.w(TAG, "Volume key pressed, exiting sleep mode");
                    hideBlackOverlay();
                }
            };
            IntentFilter volFilter = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
            registerReceiver(mVolumeReceiver, volFilter, Context.RECEIVER_EXPORTED);

            Log.w(TAG, "Screen OFF broadcast sent, touch blocker in 5s");

            // 5 秒后添加触摸拦截层
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                if (!mOverlayShowing) return;
                try {
                    mWm = getSystemService(WindowManager.class);
                    View blocker = new View(CastForegroundService.this);
                    WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                            PixelFormat.TRANSLUCENT
                    );
                    params.gravity = Gravity.FILL;
                    mWm.addView(blocker, params);
                    mTouchBlocker = blocker;
                    Log.w(TAG, "Touch blocker added");
                } catch (Throwable t) {
                    Log.e(TAG, "Touch blocker failed: " + t);
                }
            }, 5000);
        } catch (Throwable t) {
            Log.e(TAG, "showBlackOverlay failed: " + t);
        }
    }

    private void hideBlackOverlay() {
        if (!mOverlayShowing) return;
        // 移除音量监听
        if (mVolumeReceiver != null) {
            try { unregisterReceiver(mVolumeReceiver); } catch (Exception ignored) {}
            mVolumeReceiver = null;
        }
        // 移除触摸拦截层
        if (mTouchBlocker != null) {
            try { mWm.removeView(mTouchBlocker); } catch (Throwable ignored) {}
            mTouchBlocker = null;
        }
        // 恢复屏幕（发广播给 system_server）
        sendBroadcast(new Intent("dev.hyperall.TOGGLE_SLEEP"));
        mOverlayShowing = false;
        updateNotification(false);
    }

    private void toggleOverlay() {
        // 只激活息屏，不切换关闭；退出只能通过音量键或锁屏键
        if (!mOverlayShowing) {
            showBlackOverlay();
        }
    }


    // ========== 通知 ==========

    private Notification buildNotification(boolean screenOff) {
        Intent toggleIntent = new Intent(this, CastForegroundService.class);
        toggleIntent.setAction("TOGGLE_SLEEP");
        PendingIntent pi = PendingIntent.getService(this, 0, toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = screenOff ? "投屏中（已息屏）" : "投屏中";
        String text = screenOff ? "按音量键或锁屏键退出" : "点击\"息屏\"关闭背光";

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true);
        if (!screenOff) {
            builder.addAction(new Notification.Action.Builder(null, "息屏", pi).build());
        }
        return builder.build();
    }

    private void updateNotification(boolean screenOff) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIF_ID, buildNotification(screenOff));
    }

    // ========== WiFi ==========

    private static final String WIFI_SSID_PREFIX = "CommonScope";
    private static final String WIFI_PASSWORD = "12345678";

    /**
     * 确保手机能到达同屏器 IP。
     * 如果 ping 不通，尝试扫描并连接 CommonScope-XXXXXX AP。
     */
    private void ensureDongleWifi(String dongleIp) {
        try {
            // 先检查能否 ping 通
            if (canReach(dongleIp)) {
                Log.d(TAG, "Dongle reachable at " + dongleIp + ", no WiFi switch needed");
                return;
            }

            Log.d(TAG, "Dongle not reachable, scanning for " + WIFI_SSID_PREFIX + "-* AP...");
            WifiManager wm = getSystemService(WifiManager.class);
            if (wm == null || !wm.isWifiEnabled()) {
                Log.w(TAG, "WiFi disabled, cannot connect to dongle");
                return;
            }

            // 扫描 CommonScope AP
            wm.startScan();
            Thread.sleep(3000);
            String targetSsid = null;
            for (android.net.wifi.ScanResult sr : wm.getScanResults()) {
                if (sr.SSID != null && sr.SSID.startsWith(WIFI_SSID_PREFIX + "-")) {
                    targetSsid = sr.SSID;
                    Log.d(TAG, "Found AP: " + targetSsid);
                    break;
                }
            }
            if (targetSsid == null) {
                Log.w(TAG, "No " + WIFI_SSID_PREFIX + "-* AP found");
                return;
            }

            // 检查是否已保存该网络
            for (android.net.wifi.WifiConfiguration existing : wm.getConfiguredNetworks()) {
                if (existing.SSID != null && existing.SSID.equals("\"" + targetSsid + "\"")) {
                    wm.enableNetwork(existing.networkId, true);
                    wm.reconnect();
                    if (waitForWifi(wm, targetSsid)) return;
                }
            }

            // 新建配置连接
            android.net.wifi.WifiConfiguration wc = new android.net.wifi.WifiConfiguration();
            wc.SSID = "\"" + targetSsid + "\"";
            wc.preSharedKey = "\"" + WIFI_PASSWORD + "\"";
            wc.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK);
            int netId = wm.addNetwork(wc);
            if (netId != -1) {
                wm.enableNetwork(netId, true);
                wm.reconnect();
                waitForWifi(wm, targetSsid);
            }
        } catch (Throwable t) {
            Log.e(TAG, "ensureDongleWifi failed: " + t);
        }
    }

    private boolean canReach(String ip) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"ping", "-c", "1", "-W", "2", ip});
            return p.waitFor() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean waitForWifi(WifiManager wm, String targetSsid) {
        for (int i = 0; i < 30; i++) {
            try { Thread.sleep(500); } catch (InterruptedException e) { break; }
            android.net.wifi.WifiInfo info = wm.getConnectionInfo();
            if (info != null && info.getSSID() != null) {
                String cur = info.getSSID().replace("\"", "");
                if (cur.equals(targetSsid)) {
                    Log.d(TAG, "WiFi connected to " + cur);
                    return true;
                }
            }
        }
        Log.w(TAG, "WiFi connect timeout for " + targetSsid);
        return false;
    }

    private void bindToCurrentWifi() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm == null) return;

            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            mNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    cm.bindProcessToNetwork(network);
                    Log.d(TAG, "WiFi bound: " + network);
                }
                @Override
                public void onLost(Network network) {
                    Log.w(TAG, "WiFi lost");
                }
            };
            cm.requestNetwork(request, mNetworkCallback);

            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    cm.bindProcessToNetwork(network);
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "WiFi bind error: " + t);
        }
    }

    // ========== 生命周期 ==========

    @Override
    public void onDestroy() {
        super.onDestroy();
        hideBlackOverlay();
        NspSession.stop();
        if (mScreenReceiver != null) {
            try { unregisterReceiver(mScreenReceiver); } catch (Exception ignored) {}
        }
        if (mNetworkCallback != null) {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            try { cm.unregisterNetworkCallback(mNetworkCallback); } catch (Exception ignored) {}
        }
        if (mWakeLock != null && mWakeLock.isHeld()) {
            mWakeLock.release();
            Log.d(TAG, "WakeLock released");
        }
        Log.d(TAG, "onDestroy");
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }
}
