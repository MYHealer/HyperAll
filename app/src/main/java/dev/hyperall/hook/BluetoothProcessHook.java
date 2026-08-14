package dev.hyperall.hook;

import android.util.Log;
import dev.hyperall.FileLog;

import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/**
 * Bluetooth 进程 Hook - 检测 ESP32 设备
 *
 * 当 ESP32-S3 通过 BLE 广播时，系统蓝牙进程可以发现它。
 * 这里 hook BLE 扫描回调，用于后续触发 MiLink 设备注册。
 */
public class BluetoothProcessHook {

    private static final String TAG = "HyperAll.BT";

    /**
     * Hook BluetoothAdapterService 生命周期
     */
    public static void installAdapterServiceHook(
            XposedInterface iface,
            ClassLoader classLoader
    ) {
        try {
            Class<?> adapterService = classLoader.loadClass(
                    "com.android.bluetooth.btservice.AdapterService"
            );

            java.lang.reflect.Method onCreate = adapterService.getDeclaredMethod("onCreate");

            iface.hook(onCreate)
                    .setId("hyperall_bt_create")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        FileLog.i(TAG, "Bluetooth AdapterService onCreate");
                        return chain.proceed();
                    });

            FileLog.i(TAG, "Hook: AdapterService.onCreate registered");
        } catch (Throwable t) {
            FileLog.e(TAG, "Hook: AdapterService.onCreate failed", t);
        }
    }
}