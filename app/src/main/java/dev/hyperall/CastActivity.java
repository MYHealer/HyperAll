package dev.hyperall;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;



/**
 * 投屏授权 Activity — 先自动连同屏器 WiFi，再请求 MediaProjection
 */
public class CastActivity extends Activity {

    public static final String EXTRA_DONGLE_IP = "dongle_ip";
    public static final String EXTRA_DONGLE_PORT = "dongle_port";
    public static final String EXTRA_DONGLE_SSID = "dongle_ssid";
    private static final int REQUEST_MEDIA_PROJECTION = 1001;
    private static final int REQUEST_OVERLAY_PERMISSION = 1002;
    private static final String TAG = "HyperAll.Cast";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.w(TAG, "onCreate ssid=" + getIntent().getStringExtra(EXTRA_DONGLE_SSID));
        if (!Settings.canDrawOverlays(this)) {
            startActivityForResult(new Intent(
                    "android.settings.action.MANAGE_OVERLAY_PERMISSION",
                    Uri.parse("package:" + getPackageName())), REQUEST_OVERLAY_PERMISSION);
        } else {
            checkWifiAndProceed();
        }
    }

    private void checkWifiAndProceed() {
        if (WifiConnectHelper.isDongleWifiConnected(this)) {
            Log.w(TAG, "Already on dongle WiFi");
            requestProjection();
            return;
        }
        new Thread(() -> {
            // 从缓存中查找 CommonScope-* AP（不重新扫描，零延迟）
            String ssid = findCachedDongleSsid();
            if (ssid != null) {
                Log.w(TAG, "Found cached AP: " + ssid + ", connecting...");
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{
                            "su", "-c", "cmd wifi connect-network " + ssid + " wpa2 12345678"
                    });
                    java.io.InputStream is = p.getInputStream();
                    java.io.InputStream es = p.getErrorStream();
                    byte[] buf = new byte[256];
                    while (is.read(buf) != -1) {}
                    while (es.read(buf) != -1) {}
                    int exit = p.waitFor();
                    Log.w(TAG, "cmd wifi exit=" + exit);
                    for (int i = 0; i < 16; i++) {
                        Thread.sleep(500);
                        if (WifiConnectHelper.isDongleWifiConnected(CastActivity.this)) {
                            Log.w(TAG, "WiFi connected to " + ssid);
                            break;
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "WiFi connect failed: " + t);
                }
            } else {
                Log.w(TAG, "No dongle AP in cache");
            }
            runOnUiThread(this::requestProjection);
        }, "wifi-connect").start();
    }

    /** 从缓存中查找 CommonScope-* AP，不触发新扫描 */
    private String findCachedDongleSsid() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm == null) return null;
            for (android.net.wifi.ScanResult sr : wm.getScanResults()) {
                if (sr.SSID != null && sr.SSID.startsWith("CommonScope-")) {
                    return sr.SSID;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "findCachedDongleSsid failed: " + t);
        }
        return null;
    }

    /** 已废弃 — 改用 findCachedDongleSsid 避免主线程阻塞 */
    private String scanForDongleAp() { return findCachedDongleSsid(); }

    private void requestProjection() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService("media_projection");
        if (mpm != null) {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION);
        } else {
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_OVERLAY_PERMISSION) {
            if (Settings.canDrawOverlays(this)) {
                checkWifiAndProceed();
            } else {
                finish();
            }
            return;
        }
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                String ip = getIntent().getStringExtra(EXTRA_DONGLE_IP);
                if (ip == null) ip = "192.168.4.1";
                int port = getIntent().getIntExtra(EXTRA_DONGLE_PORT, 4053);
                try {
                    CastForegroundService.start(this, resultCode, data, ip, port);
                } catch (Throwable t) {
                    Log.e(TAG, "Start service failed: " + t);
                }
            }
            finish();
        }
    }
}
