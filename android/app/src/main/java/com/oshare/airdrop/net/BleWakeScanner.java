package com.oshare.airdrop.net;

import com.oshare.airdrop.Log;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.Collections;
import java.util.List;

/**
 * BLE 硬件敲门扫描器（方案 C：亮屏接收待机按需唤醒 AWDL）。
 *
 * <p>利用 WCN7850/7851 蓝牙控制器硬件过滤（{@code ScanFilter} 匹配 Apple {@code 0x004c} + AirDrop
 * TLV {@code 0x05}），在用户亮屏开启接收但周围无人发送时让 5 GHz AWDL 射频与两把内核唤醒锁保持
 * 休眠；一旦附近 iPhone/Mac 打开分享面板发出 AirDrop BLE 敲门帧，硬件过滤器即时回调并唤醒 AWDL。
 *
 * <p>蓝牙关闭或未授予 {@code BLUETOOTH_SCAN} 权限时自动返回未激活状态，由 {@link AwdlPower}
 * 无缝退回传统亮屏常醒模式，不造成漏收。
 */
public final class BleWakeScanner {

    private static final String TAG = "OPAirDrop";
    private static final String PREFERENCES = "opairdrop";
    private static final String KEY_ENABLED = "power.ble_wake";

    private static final int APPLE_COMPANY_ID = 0x004c;
    /** 精确匹配 Apple Continuity AirDrop 20 字节 TLV（type=0x05, len=0x12），过滤非标噪声。 */
    private static final byte[] AIRDROP_FILTER_DATA = new byte[]{0x05, 0x12};
    private static final byte[] AIRDROP_FILTER_MASK = new byte[]{(byte) 0xff, (byte) 0xff};
    private static final long KNOCK_THROTTLE_MS = 3_000L;
    /** 近距离唤醒门限（dBm）：过滤隔墙/远距离陌生 Apple 设备的 AirDrop 广播，避免公共场所频繁误唤醒 AWDL。 */
    static final int MIN_WAKE_RSSI = -78;
    /** 亮屏或刚开接收前 15 秒使用低延迟扫描（毫秒级命中），之后自动降档为平衡扫描省电。 */
    private static final long BOOST_DURATION_MS = 15_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static volatile boolean scanning;
    private static volatile int activeScanMode = -1;
    private static volatile long boostUntil;
    private static Runnable pendingStepDown;
    private static BluetoothLeScanner activeScanner;
    private static ScanCallback activeCallback;
    private static volatile long lastKnockAt;

    private BleWakeScanner() {}

    /** 是否启用了 BLE 按需唤醒省电（默认开启；缺权限/关蓝牙时自动退回常醒）。 */
    public static boolean enabled(Context context) {
        if (context == null) {
            return false;
        }
        return context.getApplicationContext()
                .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean on) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, on)
                .apply();
        if (!on) {
            stop();
        }
        AwdlPower.evaluate(app);
    }

    /** 当前是否已授权 {@code BLUETOOTH_SCAN}。 */
    public static boolean hasPermission(Context context) {
        return context != null
                && context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 当前硬件过滤扫描是否正在运行。只有返回 {@code true} 时 {@link AwdlPower} 才会放手让 AWDL 休眠。 */
    public static boolean active() {
        return scanning;
    }

    /**
     * 触发 15 秒低延迟扫描加速窗口（如刚亮屏解锁、刚点开接收开关或蓝牙刚重开），
     * 到期后自动切回 {@code SCAN_MODE_BALANCED} 省电档。
     */
    public static void boost(Context context) {
        if (context == null || !enabled(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        boostUntil = SystemClock.elapsedRealtime() + BOOST_DURATION_MS;
        synchronized (LOCK) {
            Runnable old = pendingStepDown;
            if (old != null) {
                MAIN.removeCallbacks(old);
            }
            Runnable[] holder = new Runnable[1];
            Runnable stepDown = () -> {
                synchronized (LOCK) {
                    if (pendingStepDown == holder[0]) {
                        pendingStepDown = null;
                    }
                }
                if (scanning && activeScanMode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
                    sync(app, true);
                }
            };
            holder[0] = stepDown;
            pendingStepDown = stepDown;
            MAIN.postDelayed(stepDown, BOOST_DURATION_MS + 150L);
        }
        if (scanning && activeScanMode != ScanSettings.SCAN_MODE_LOW_LATENCY) {
            sync(app, true);
        }
    }

    /** 蓝牙开关状态变化时同步清理或重启硬件过滤扫描，避免关蓝牙再开蓝牙后卡死在亮屏常醒模式。 */
    public static void onBluetoothStateChanged(Context context, int btState) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (btState == BluetoothAdapter.STATE_OFF || btState == BluetoothAdapter.STATE_TURNING_OFF) {
            synchronized (LOCK) {
                scanning = false;
                activeScanMode = -1;
                activeScanner = null;
                activeCallback = null;
            }
            Log.i(TAG, "power| Bluetooth OFF -> BLE wake scan cleared");
            AwdlPower.evaluate(app);
        } else if (btState == BluetoothAdapter.STATE_ON) {
            Log.i(TAG, "power| Bluetooth ON -> re-evaluating BLE wake scan");
            boost(app);
            AwdlPower.evaluate(app);
        }
    }

    /** 按需启动或停止硬件过滤扫描；返回扫描是否处于活跃状态。 */
    public static boolean sync(Context context, boolean want) {
        if (!want || context == null || !enabled(context)) {
            stop();
            return false;
        }
        Context app = context.getApplicationContext();
        if (!hasPermission(app)) {
            stop();
            return false;
        }
        int desiredMode = SystemClock.elapsedRealtime() < boostUntil
                ? ScanSettings.SCAN_MODE_LOW_LATENCY
                : ScanSettings.SCAN_MODE_BALANCED;
        synchronized (LOCK) {
            if (scanning && activeScanMode == desiredMode) {
                return true;
            }
            if (scanning) {
                stopLocked();
            }
            BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
            if (adapter == null) {
                return false;
            }
            BluetoothLeScanner scanner;
            try {
                if (!adapter.isEnabled()) {
                    return false;
                }
                scanner = adapter.getBluetoothLeScanner();
            } catch (SecurityException blocked) {
                return false;
            }
            if (scanner == null) {
                return false;
            }
            ScanFilter filter = new ScanFilter.Builder()
                    .setManufacturerData(APPLE_COMPANY_ID, AIRDROP_FILTER_DATA, AIRDROP_FILTER_MASK)
                    .build();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(desiredMode)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                    .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
                    .build();
            ScanCallback cb = new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    handleKnock(app, result == null ? 0 : result.getRssi());
                }

                @Override
                public void onBatchScanResults(List<ScanResult> results) {
                    if (results != null && !results.isEmpty()) {
                        handleKnock(app, results.get(0).getRssi());
                    }
                }

                @Override
                public void onScanFailed(int errorCode) {
                    Log.w(TAG, "power| BLE wake scan failed code=" + errorCode);
                    synchronized (LOCK) {
                        if (activeCallback == this) {
                            scanning = false;
                            activeScanMode = -1;
                            activeScanner = null;
                            activeCallback = null;
                        }
                    }
                    AwdlPower.evaluate(app);
                }
            };
            try {
                scanner.startScan(Collections.singletonList(filter), settings, cb);
                activeScanner = scanner;
                activeCallback = cb;
                activeScanMode = desiredMode;
                scanning = true;
                Log.i(TAG, "power| BLE hardware wake scan started (Apple 0x004c/0x0512 mode="
                        + (desiredMode == ScanSettings.SCAN_MODE_LOW_LATENCY ? "LOW_LATENCY" : "BALANCED") + ")");
                return true;
            } catch (RuntimeException failed) {
                Log.w(TAG, "power| BLE wake scan start error: " + failed);
                scanning = false;
                activeScanMode = -1;
                activeScanner = null;
                activeCallback = null;
                return false;
            }
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        if (!scanning && activeScanner == null) {
            return;
        }
        BluetoothLeScanner scanner = activeScanner;
        ScanCallback cb = activeCallback;
        scanning = false;
        activeScanMode = -1;
        activeScanner = null;
        activeCallback = null;
        if (scanner != null && cb != null) {
            try {
                scanner.stopScan(cb);
                Log.i(TAG, "power| BLE hardware wake scan stopped");
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void handleKnock(Context app, int rssi) {
        if (rssi != 0 && rssi < MIN_WAKE_RSSI) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastKnockAt < KNOCK_THROTTLE_MS) {
            return;
        }
        lastKnockAt = now;
        AwdlPower.onBleKnock(app, rssi);
    }
}
