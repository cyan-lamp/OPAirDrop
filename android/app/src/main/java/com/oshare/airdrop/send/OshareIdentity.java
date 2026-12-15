package com.oshare.airdrop.send;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.net.Su;
import java.util.Locale;

/**
 * 本机设备型号、一加互传设备名与账号名读取。
 *
 * <p>从 {@link com.oshare.airdrop.SendActivity} 拆出，避免把跨应用 root 读取与系统属性解析
 * 混在界面 Activity 里。
 */
public final class OshareIdentity {
    private static final String TAG = "OshareIdentity";

    private OshareIdentity() {}

    public static String modelName() {
        String maker = android.os.Build.MANUFACTURER == null ? "" : android.os.Build.MANUFACTURER;
        String model = android.os.Build.MODEL == null ? "Android" : android.os.Build.MODEL;
        if (model.toLowerCase(Locale.US).startsWith(maker.toLowerCase(Locale.US))) {
            return model;
        }
        return (maker + " " + model).trim();
    }

    /** 对齐一加互传 {@code com.oplus.oshare.utils.y.h(Context)}：蓝牙名称 → 系统设备名 → Build.MODEL。 */
    public static String deviceName(Context context) {
        try {
            android.bluetooth.BluetoothAdapter adapter =
                    android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (adapter != null
                    && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                            == PackageManager.PERMISSION_GRANTED) {
                String btName = adapter.getName();
                if (btName != null && !btName.trim().isEmpty()) {
                    return btName.trim();
                }
            }
        } catch (Throwable ignored) {
            // 权限受限或系统蓝牙服务暂不可用时回退系统设置项。
        }
        try {
            String global = android.provider.Settings.Global.getString(
                    context.getContentResolver(), "device_name");
            if (global != null && !global.trim().isEmpty()) {
                return global.trim();
            }
            String secure = android.provider.Settings.Secure.getString(
                    context.getContentResolver(), "bluetooth_name");
            if (secure != null && !secure.trim().isEmpty()) {
                return secure.trim();
            }
        } catch (Throwable ignored) {
            // 忽略设置项读取异常。
        }
        return android.os.Build.MODEL != null && !android.os.Build.MODEL.trim().isEmpty()
                ? android.os.Build.MODEL.trim()
                : modelName();
    }

    /**
     * 通过 root 读取 {@code /data/user/0/com.coloros.oshare/shared_prefs/share_config.xml} 中的
     * {@code key_account} JSON，逻辑与 {@code AccountManger.D()} 保持一致。
     */
    public static String readAccountName() {
        String xml = runSuCat("/data/user/0/com.coloros.oshare/shared_prefs/share_config.xml");
        if (xml == null || xml.isEmpty()) {
            xml = runSuCat("/data/data/com.coloros.oshare/shared_prefs/share_config.xml");
        }
        if (xml == null || xml.isEmpty()) {
            return null;
        }
        try {
            org.xmlpull.v1.XmlPullParser parser = android.util.Xml.newPullParser();
            parser.setInput(new java.io.StringReader(xml));
            String rawJson = null;
            for (int event = parser.getEventType();
                 event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT;
                 event = parser.next()) {
                if (event == org.xmlpull.v1.XmlPullParser.START_TAG
                        && "string".equals(parser.getName())
                        && "key_account".equals(parser.getAttributeValue(null, "name"))) {
                    rawJson = parser.nextText();
                    break;
                }
            }
            if (rawJson == null || rawJson.trim().isEmpty()) {
                return "";
            }
            org.json.JSONObject json = new org.json.JSONObject(rawJson);
            boolean modified = json.optBoolean("nameModified",
                    "true".equalsIgnoreCase(json.optString("nameModified")));
            String userName = json.optString("userName", "").trim();
            String accountName = json.optString("accountName", "").trim();
            String chosen = modified ? userName : accountName;
            if (chosen.isEmpty()) {
                chosen = modified ? accountName : userName;
            }
            return chosen;
        } catch (Throwable err) {
            Log.w(TAG, "oshare account parse failed: " + err.getClass().getSimpleName());
            return null;
        }
    }

    /** 以全局挂载命名空间（-mm）执行 su 读取跨应用配置文件，退回普通 su -c。 */
    private static String runSuCat(String path) {
        String su = Su.suBinary();
        String[][] attempts = {
                {su, "-mm", "-c", "cat " + path},
                {su, "-c", "cat " + path},
        };
        for (String[] cmd : attempts) {
            Su.Result result = Su.exec(3_000, false, cmd);
            if (!result.started) {
                Log.w(TAG, "oshare account su error: " + result.error);
                return null;
            }
            if (result.timedOut) {
                continue;
            }
            if (result.exit == 0 && !result.output.isEmpty()) {
                return result.output;
            }
            Log.w(TAG, "oshare account su exit=" + result.exit
                    + " len=" + result.output.length() + " cmd=" + cmd[1]);
        }
        return null;
    }
}
