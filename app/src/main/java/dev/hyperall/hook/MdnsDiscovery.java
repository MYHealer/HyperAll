package dev.hyperall.hook;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import dev.hyperall.FileLog;

/**
 * mDNS 服务发现 — 替代 SSDP 的快速设备发现方案
 * 通过 NsdManager 发现 _dlna._tcp 服务，1-3 秒即可找到设备
 */
public class MdnsDiscovery {

    private static final String TAG = "HyperAll.mDNS";
    private static final String SERVICE_TYPE = "_dlna._tcp";

    public interface DeviceFoundCallback {
        void onDeviceFound(String ip, int port, String friendlyName, String uuid);
    }

    private static NsdManager sNsdManager;
    private static NsdManager.DiscoveryListener sDiscoveryListener;
    private static volatile boolean sDiscovering = false;

    public static void startDiscovery(Context context, DeviceFoundCallback callback) {
        if (sDiscovering) {
            Log.d(TAG, "Already discovering, skip");
            return;
        }

        try {
            sNsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (sNsdManager == null) {
                Log.e(TAG, "NsdManager not available");
                return;
            }

            sDiscoveryListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onDiscoveryStarted(String serviceType) {
                    sDiscovering = true;
                    Log.i(TAG, "mDNS discovery started: " + serviceType);
                }

                @Override
                public void onServiceFound(NsdServiceInfo serviceInfo) {
                    Log.i(TAG, "Service found: " + serviceInfo.getServiceName()
                            + " type=" + serviceInfo.getServiceType());
                    resolveService(serviceInfo, callback);
                }

                @Override
                public void onServiceLost(NsdServiceInfo serviceInfo) {
                    Log.w(TAG, "Service lost: " + serviceInfo.getServiceName());
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                    sDiscovering = false;
                    Log.i(TAG, "mDNS discovery stopped");
                }

                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    sDiscovering = false;
                    Log.e(TAG, "mDNS start failed: errorCode=" + errorCode);
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                    Log.e(TAG, "mDNS stop failed: errorCode=" + errorCode);
                }
            };

            sNsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD,
                    sDiscoveryListener);
            Log.i(TAG, "discoverServices request sent for " + SERVICE_TYPE);

        } catch (Throwable t) {
            Log.e(TAG, "mDNS discovery failed", t);
            FileLog.e(TAG, "mDNS discovery failed", t);
            sDiscovering = false;
        }
    }

    private static void resolveService(NsdServiceInfo serviceInfo, DeviceFoundCallback callback) {
        sNsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                Log.e(TAG, "Resolve failed: " + serviceInfo.getServiceName()
                        + " errorCode=" + errorCode);
            }

            @Override
            public void onServiceResolved(NsdServiceInfo resolvedInfo) {
                String name = resolvedInfo.getServiceName();
                int port = resolvedInfo.getPort();
                String ip = null;
                if (resolvedInfo.getHost() != null) {
                    ip = resolvedInfo.getHost().getHostAddress();
                }

                Log.i(TAG, "Resolved: " + name + " -> " + ip + ":" + port);

                if (ip != null && port > 0) {
                    callback.onDeviceFound(ip, port, name, null);
                }
            }
        });
    }

    public static void stopDiscovery() {
        if (sNsdManager != null && sDiscoveryListener != null && sDiscovering) {
            try {
                sNsdManager.stopServiceDiscovery(sDiscoveryListener);
            } catch (Throwable t) {
                Log.w(TAG, "stopDiscovery error", t);
            }
        }
        sDiscovering = false;
    }

    public static boolean isDiscovering() {
        return sDiscovering;
    }
}
