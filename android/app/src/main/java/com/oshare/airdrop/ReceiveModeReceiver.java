package com.oshare.airdrop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.oshare.airdrop.net.CoexArbiter;
import com.oshare.airdrop.net.HotspotState;

/**
 * 接收来自控制中心展开面板的模式切换广播（所有人 10 分钟 / 接收关闭）。
 */
public final class ReceiveModeReceiver extends BroadcastReceiver {

    private static final String TAG = "OPAirDrop";
    public static final String ACTION_SET_RECEIVE_MODE = "com.oshare.airdrop.ACTION_SET_RECEIVE_MODE";
    public static final String EXTRA_MODE = "mode";
    public static final String MODE_EVERYONE_10M = "EVERYONE_10M";
    public static final String MODE_OFF = "OFF";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_SET_RECEIVE_MODE.equals(intent.getAction())) {
            return;
        }
        String mode = intent.getStringExtra(EXTRA_MODE);
        Context app = context.getApplicationContext();
        Log.i(TAG, "tile-panel| set mode=" + mode);

        if (MODE_EVERYONE_10M.equals(mode)) {
            if (CoexArbiter.isDialogOrTransitionActive()) {
                Log.i(TAG, "tile-panel| coex arbitration or transition active -> ignoring fast tap");
                AirdropTile.refresh(app);
                return;
            }
            if (HotspotState.activeOrEnabling(app)) {
                Log.i(TAG, "tile-panel| hotspot active -> requesting coex resolve");
                CoexArbiter.requestResolve(app, () -> {
                    if (!HotspotState.active(app)) {
                        ReceiveService.enable(app, ReceiveService.DEFAULT_WINDOW_MINUTES);
                        ReceiveService.poke(app);
                    }
                    AirdropTile.refresh(app);
                });
                AirdropTile.refresh(app);
                return;
            }
            ReceiveService.enable(app, ReceiveService.DEFAULT_WINDOW_MINUTES);
            ReceiveService.poke(app);
            AirdropTile.refresh(app);
        } else if (MODE_OFF.equals(mode)) {
            ReceiveService.setManual(app, false);
            ReceiveService.apply(app);
            AirdropTile.refresh(app);
        }
    }
}
