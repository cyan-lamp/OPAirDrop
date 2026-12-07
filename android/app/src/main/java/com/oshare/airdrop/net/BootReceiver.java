package com.oshare.airdrop.net;

import com.oshare.airdrop.Log;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 接收系统 {@code ACTION_BOOT_COMPLETED} 广播，在用户开启「开机自动加载驱动」时
 * 调度 {@link BootDriverJob} 后台加载内核驱动。
 */
public final class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "OPAirDrop";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        if (!BootDriver.enabled(context)) {
            return;
        }
        Log.i(TAG, "boot-driver| BOOT_COMPLETED received");
        BootDriver.schedule(context);
    }
}
