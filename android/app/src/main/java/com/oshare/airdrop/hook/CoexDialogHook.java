package com.oshare.airdrop.hook;

import com.oshare.airdrop.L10n;
import com.oshare.airdrop.ui.PanelGlass;

import android.app.Application;
import android.app.Dialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.BlendMode;
import android.graphics.BlendModeColorFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

/**
 * 运行在 {@code com.android.systemui} 进程内的系统级居中模糊玻璃冲突仲裁弹窗钩子。
 *
 * <p>窗口层级使用 {@code TYPE_SYSTEM_ERROR (2010)}，位于控制中心与通知中心之上；
 * 材质复用应用浮窗同款 {@link PanelGlass}（ColorOS 原生 {@code OplusBlurParam} 实时高斯模糊）
 * 与 {@link Scheme} 配色，底部左右双圆角按钮（「取消」/「开启」）。
 */
public final class CoexDialogHook {

    private static final String TAG = "OPAirDrop";
    public static final String SELF_PKG = "com.oshare.airdrop";
    public static final String ACTION_SHOW = "com.oshare.airdrop.action.SHOW_COEX_DIALOG";
    public static final String ACTION_ACK = "com.oshare.airdrop.action.COEX_DIALOG_ACK";
    public static final String ACTION_RESULT = "com.oshare.airdrop.action.COEX_DIALOG_RESULT";
    public static final String ACTION_START_HOTSPOT = "com.oshare.airdrop.action.START_HOTSPOT_FROM_SYSTEMUI";
    public static final String ACTION_SYNC_AIRDROP_STATE = "com.oshare.airdrop.action.SYNC_AIRDROP_STATE";
    public static final String ACTION_HOTSPOT_BAND_SYNC = "com.oshare.airdrop.action.HOTSPOT_BAND_SYNC";

    public static final String EXTRA_REQ_ID = "req_id";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_POSITIVE = "positive_text";
    public static final String EXTRA_NEGATIVE = "negative_text";
    public static final String EXTRA_CONFLICT = "conflict_type";
    public static final String EXTRA_ACCEPTED = "accepted";
    public static final String EXTRA_CALLER_TOKEN = "caller_token";
    public static final String EXTRA_AIRDROP_ACTIVE = "airdrop_active";
    public static final String EXTRA_AIRDROP_BUSY = "airdrop_busy";
    public static final String EXTRA_INTERRUPT_CONFIRMED = "interrupt_confirmed";
    public static final String EXTRA_AIRDROP_FREQ = "airdrop_freq";
    public static final String EXTRA_SOFTAP_BAND = "softap_band";
    public static final String EXTRA_AP_STATE = "ap_state";

    public static final String CONFLICT_AIRDROP_PRE = "airdrop_pre";

    private static final String ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED";
    private static final String EXTRA_WIFI_AP_STATE = "wifi_state";
    private static final int SOFTAP_BAND_2GHZ = 1;
    private static final int SOFTAP_BAND_5GHZ = 2;
    private static final int SOFTAP_BAND_6GHZ = 4;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final int TYPE_SYSTEM_ERROR = 2010;
    private static final int TYPE_SYSTEM_DIALOG = 2008;
    /** 对齐实机 ColorOS 17 文件管理浮窗（SurfaceFlinger cornerRadii=180px @ 640dpi = 45dp，超椭圆权重 3.0） */
    private static final int SHEET_RADIUS_DP = 45;
    /** 对齐应用内 GlassDialog 浮窗实时高斯模糊半径（36dp），保留清晰玻璃纹理 */
    private static final int SHEET_BLUR_DP = 36;
    /** 对齐 ColorOS 17 系统弹窗按钮高度与全胶囊圆角（coui_alert_dialog_button_height = 44dp） */
    private static final int BUTTON_HEIGHT_DP = 44;
    private static final float SMOOTH_CORNER_WEIGHT = 3.0f;
    private static final float CAPSULE_CORNER_WEIGHT = 1.0f;

    private static volatile boolean receiverRegistered;
    private static volatile Context sSysCtx;
    private static volatile Dialog activeDialog;
    private static volatile boolean sAirdropActive;
    private static volatile boolean sAirdropBusy;
    private static volatile int sAirdropFreq = 5745;
    private static volatile long sBypassHotspotInterceptUntil;
    private static volatile long sLastPreDialogAt;
    private static volatile java.lang.ref.WeakReference<Object> sHotspotCtrlRef;

    private CoexDialogHook() {}

    public static void install(XposedModule module, ClassLoader loader) {
        installHotspotInterceptHooks(module, loader);
        try {
            Context app = currentApplication();
            if (app != null) {
                registerReceiver(app);
                module.log(Log.INFO, TAG, "系统级冲突弹窗钩子已挂载（immediate）");
                return;
            }
            Method onCreate = Application.class.getDeclaredMethod("onCreate");
            module.hook(onCreate).intercept(chain -> {
                Object ret = chain.proceed();
                Object target = chain.getThisObject();
                if (target instanceof Context) {
                    registerReceiver((Context) target);
                }
                return ret;
            });
            module.log(Log.INFO, TAG, "系统级冲突弹窗钩子已挂到 Application.onCreate");
        } catch (Throwable t) {
            module.log(Log.ERROR, TAG, "系统级冲突弹窗钩子安装失败：" + t, t);
        }
    }

    /**
     * 在 SystemUI 进程内前置拦截个人热点开启请求（零延迟，热点尚未启动即弹出仲裁窗）。
     * 优先钩住 {@code HotspotControllerImpl.setHotspotEnabled(boolean)}，并辅以
     * {@code TetheringManager.startTethering(...)} 兜底，防止控制中心连点/快点时热点抢先启动。
     */
    private static void installHotspotInterceptHooks(XposedModule module, ClassLoader loader) {
        try {
            Class<?> ctrlCls = Class.forName(
                    "com.android.systemui.statusbar.policy.HotspotControllerImpl", false, loader);
            Method setEnabled = ctrlCls.getDeclaredMethod("setHotspotEnabled", boolean.class);
            module.hook(setEnabled).intercept(chain -> {
                Object ctrl = chain.getThisObject();
                if (ctrl != null) {
                    sHotspotCtrlRef = new java.lang.ref.WeakReference<>(ctrl);
                }
                Object arg0 = chain.getArg(0);
                if (Boolean.TRUE.equals(arg0) && !isBypassingHotspotIntercept()) {
                    Context ctx = resolveSysCtx();
                    if (ctx != null && maybeInterceptHotspotEnable(ctx, "HotspotControllerImpl")) {
                        scheduleHotspotTileReset(ctrl);
                        return null;
                    }
                }
                return chain.proceed();
            });
            module.log(Log.INFO, TAG, "coex-dialog| 已挂载 HotspotControllerImpl.setHotspotEnabled 前置拦截");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "coex-dialog| HotspotControllerImpl 前置拦截未挂载：" + t);
        }

        try {
            Class<?> tmCls = Class.forName("android.net.TetheringManager", false, loader);
            int hooked = 0;
            for (Method m : tmCls.getDeclaredMethods()) {
                if (!"startTethering".equals(m.getName())) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 2) {
                    continue;
                }
                module.hook(m).intercept(chain -> {
                    if (!isBypassingHotspotIntercept() && isWifiTetherStartCall(chain.getArg(0))) {
                        Context ctx = resolveSysCtx();
                        if (ctx != null && maybeInterceptHotspotEnable(ctx, "TetheringManager")) {
                            notifyStartTetheringFailed(chain.getArgs());
                            scheduleHotspotTileReset(null);
                            return null;
                        }
                    }
                    return chain.proceed();
                });
                hooked++;
            }
            if (hooked > 0) {
                module.log(Log.INFO, TAG, "coex-dialog| 已挂载 TetheringManager.startTethering 前置拦截 (" + hooked + ")");
            }
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "coex-dialog| TetheringManager 前置拦截未挂载：" + t);
        }
    }

    private static boolean isWifiTetherStartCall(Object firstArg) {
        if (firstArg instanceof Integer) {
            return (Integer) firstArg == 0; // TETHERING_WIFI = 0
        }
        if (firstArg != null) {
            try {
                Method m = firstArg.getClass().getMethod("getTetheringType");
                Object type = m.invoke(firstArg);
                return type instanceof Integer && (Integer) type == 0;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * 前置拦截热点启动后，主动通知 SystemUI {@code HotspotControllerImpl} 重刷回调，
     * 避免控制中心个人热点磁贴停留在点击瞬间的「开启中/已开启」高亮态。
     */
    private static void scheduleHotspotTileReset(Object ctrl) {
        MAIN.post(() -> notifyHotspotTileStateOff(ctrl));
        MAIN.postDelayed(() -> notifyHotspotTileStateOff(ctrl), 120L);
        MAIN.postDelayed(() -> notifyHotspotTileStateOff(ctrl), 350L);
    }

    private static void notifyHotspotTileStateOff(Object ctrl) {
        Object target = ctrl;
        if (target == null) {
            java.lang.ref.WeakReference<Object> ref = sHotspotCtrlRef;
            target = ref != null ? ref.get() : null;
        }
        if (target == null) {
            return;
        }
        try {
            // 清除 HotspotControllerImpl.mWaitingForTerminalState（若存在），确保磁贴不再滞留过渡态
            for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("mWaitingForTerminalState");
                    f.setAccessible(true);
                    if (f.getType() == boolean.class) {
                        f.setBoolean(target, false);
                    }
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Method fire = c.getDeclaredMethod("fireHotspotChangedCallback");
                    fire.setAccessible(true);
                    fire.invoke(target);
                    Log.i(TAG, "coex-dialog| 已重刷热点磁贴状态 -> OFF (fireHotspotChangedCallback)");
                    return;
                } catch (NoSuchMethodException ignored) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "coex-dialog| fireHotspotChangedCallback 失败：" + t);
        }
        try {
            for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("mCallbacks");
                    f.setAccessible(true);
                    Object list = f.get(target);
                    if (list instanceof Iterable) {
                        int count = 0;
                        for (Object cb : (Iterable<?>) list) {
                            if (cb == null) {
                                continue;
                            }
                            try {
                                Method onChg = cb.getClass().getMethod(
                                        "onHotspotChanged", boolean.class, int.class);
                                onChg.invoke(cb, false, 0);
                                count++;
                            } catch (Throwable ignored) {
                            }
                        }
                        Log.i(TAG, "coex-dialog| 已重刷热点磁贴状态 -> OFF (mCallbacks=" + count + ")");
                    }
                    return;
                } catch (NoSuchFieldException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 拦截 {@code TetheringManager.startTethering} 时主动触发失败回调，让调用方即时复原开关状态。 */
    private static void notifyStartTetheringFailed(java.util.List<Object> args) {
        if (args == null) {
            return;
        }
        java.util.concurrent.Executor exec = null;
        Object callback = null;
        for (Object arg : args) {
            if (arg == null) {
                continue;
            }
            if (arg instanceof java.util.concurrent.Executor) {
                exec = (java.util.concurrent.Executor) arg;
            } else if (arg.getClass().getName().contains("StartTetheringCallback")) {
                callback = arg;
            }
        }
        if (callback == null) {
            return;
        }
        final Object cb = callback;
        Runnable notify = () -> {
            try {
                Method m = cb.getClass().getMethod("onTetheringFailed", int.class);
                m.invoke(cb, 1); // TETHER_ERROR_UNKNOWN_IFACE
                return;
            } catch (Throwable ignored) {
            }
            try {
                Method m = cb.getClass().getMethod("onTetheringFailed");
                m.invoke(cb);
            } catch (Throwable ignored) {
            }
        };
        if (exec != null) {
            try {
                exec.execute(notify);
                return;
            } catch (Throwable ignored) {
            }
        }
        MAIN.post(notify);
    }

    private static boolean isBypassingHotspotIntercept() {
        return android.os.SystemClock.uptimeMillis() < sBypassHotspotInterceptUntil;
    }

    private static Context resolveSysCtx() {
        Context ctx = sSysCtx;
        if (ctx != null) {
            return ctx;
        }
        ctx = currentApplication();
        if (ctx != null) {
            sSysCtx = ctx;
        }
        return ctx;
    }

    private static boolean isDialogShowing() {
        try {
            Dialog d = activeDialog;
            return d != null && d.isShowing();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean maybeInterceptHotspotEnable(Context sysCtx, String source) {
        if (!sAirdropActive) {
            return false;
        }
        int bandMask = readSoftApBandMask(sysCtx);
        int staFreq = readStaFrequency(sysCtx);
        int awdlFreq = sAirdropFreq > 0 ? sAirdropFreq : 5745;
        boolean staConflict = staFreq >= 5180 && staFreq != awdlFreq;
        boolean conflict;
        if (bandMask == SOFTAP_BAND_2GHZ) {
            // 纯 2.4 GHz 热点与当前 5G AWDL 走 DBS 共存，仅当 STA 已占异频 5G/6G 才冲突
            conflict = staConflict;
        } else {
            // 含 5 GHz / 6 GHz 或读取失败时保守拦截并弹窗裁决
            conflict = true;
        }
        if (!conflict) {
            return false;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (isDialogShowing() || (now - sLastPreDialogAt) < 400L) {
            Log.i(TAG, "coex-dialog| 前置拦截重复点击，保持当前仲裁窗 source=" + source);
            return true;
        }
        sLastPreDialogAt = now;
        final String reqId = "pre-" + java.util.UUID.randomUUID();
        final java.util.Locale loc = sysCtx.getResources().getConfiguration().getLocales().get(0);
        final String title = L10n.tr(loc,
                "关闭隔空投送以开启热点？",
                "關閉 AirDrop 以開啟熱點？",
                "Turn off AirDrop to enable Hotspot?",
                "AirDrop をオフにしてテザリングをオンにしますか？",
                "AirDrop을 끄고 핫스팟을 켤까요?");
        final boolean is6Ghz = (bandMask & SOFTAP_BAND_6GHZ) != 0 && (bandMask & SOFTAP_BAND_5GHZ) == 0;
        final boolean busy = sAirdropBusy;
        final String message = busy
                ? L10n.tr(loc,
                        "当前正在传输文件，点击开启将中断隔空投送并开启个人热点。",
                        "目前正在傳輸檔案，點擊開啟將中斷 AirDrop 並開啟個人熱點。",
                        "A transfer is in progress. Turning on Hotspot will interrupt AirDrop.",
                        "現在ファイル転送中です。オンにすると AirDrop が中断されテザリングがオンになります。",
                        "현재 파일을 전송 중입니다. 켜기를 누르면 AirDrop이 중단되고 개인용 핫스팟이 켜집니다.")
                : is6Ghz
                ? L10n.tr(loc,
                        "6 GHz 热点与隔空投送冲突，点击开启将关闭隔空投送并开启热点。",
                        "6 GHz 熱點與 AirDrop 衝突，點擊開啟將關閉 AirDrop 並開啟熱點。",
                        "6 GHz Hotspot conflicts with AirDrop. Turning on Hotspot will turn off AirDrop.",
                        "6 GHz テザリングは AirDrop と競合します。オンにすると AirDrop がオフになりテザリングがオンになります。",
                        "6 GHz 핫스팟이 AirDrop과 충돌합니다. 켜기를 누르면 AirDrop이 꺼지고 핫스팟이 켜집니다.")
                : L10n.tr(loc,
                        "5 GHz 热点与隔空投送冲突，点击开启将关闭隔空投送并开启热点。",
                        "5 GHz 熱點與 AirDrop 衝突，點擊開啟將關閉 AirDrop 並開啟熱點。",
                        "5 GHz Hotspot conflicts with AirDrop. Turning on Hotspot will turn off AirDrop.",
                        "5 GHz テザリングは AirDrop と競合します。オンにすると AirDrop がオフになりテザリングがオンになります。",
                        "5 GHz 핫스팟이 AirDrop과 충돌합니다. 켜기를 누르면 AirDrop이 꺼지고 핫스팟이 켜집니다.");
        final String positive = L10n.tr(loc, "开启", "開啟", "Turn On", "オンにする", "켜기");
        final String negative = L10n.tr(loc, "取消", "取消", "Cancel", "キャンセル", "취소");
        Log.i(TAG, "coex-dialog| 实时前置拦截热点开启 source=" + source + " band=" + bandMask
                + " staFreq=" + staFreq + " busy=" + sAirdropBusy + " req=" + reqId);
        MAIN.post(() -> showGlassSystemDialog(
                sysCtx, reqId, title, message, positive, negative, CONFLICT_AIRDROP_PRE, busy));
        return true;
    }

    private static int readSoftApBandMask(Context sysCtx) {
        try {
            Object wm = sysCtx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) {
                return 0;
            }
            Method getCfg = wm.getClass().getMethod("getSoftApConfiguration");
            Object cfg = getCfg.invoke(wm);
            if (cfg == null) {
                return 0;
            }
            try {
                Method getBands = cfg.getClass().getMethod("getBands");
                Object bandsObj = getBands.invoke(cfg);
                if (bandsObj instanceof int[]) {
                    int[] bands = (int[]) bandsObj;
                    int mask = 0;
                    for (int b : bands) {
                        mask |= b;
                    }
                    if (mask != 0) {
                        return mask;
                    }
                }
            } catch (Throwable ignored) {
            }
            Method getBand = cfg.getClass().getMethod("getBand");
            Object band = getBand.invoke(cfg);
            if (band instanceof Integer) {
                return (Integer) band;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int readStaFrequency(Context sysCtx) {
        try {
            android.net.wifi.WifiManager wm = sysCtx.getSystemService(android.net.wifi.WifiManager.class);
            if (wm == null || !wm.isWifiEnabled()) {
                return 0;
            }
            android.net.wifi.WifiInfo info = wm.getConnectionInfo();
            return info != null ? info.getFrequency() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void sendHotspotBandSync(Context sysCtx, int apState) {
        int bandMask = readSoftApBandMask(sysCtx);
        Intent sync = new Intent(ACTION_HOTSPOT_BAND_SYNC);
        sync.setPackage(SELF_PKG);
        sync.putExtra(EXTRA_SOFTAP_BAND, bandMask);
        if (apState >= 0) {
            sync.putExtra(EXTRA_AP_STATE, apState);
        }
        try {
            sysCtx.sendBroadcast(sync);
        } catch (Throwable ignored) {
        }
    }

    private static boolean verifyCallerToken(Intent intent) {
        PendingIntent token;
        if (Build.VERSION.SDK_INT >= 33) {
            token = intent.getParcelableExtra(EXTRA_CALLER_TOKEN, PendingIntent.class);
        } else {
            @SuppressWarnings("deprecation")
            PendingIntent legacy = intent.getParcelableExtra(EXTRA_CALLER_TOKEN);
            token = legacy;
        }
        return token != null && SELF_PKG.equals(token.getCreatorPackage());
    }

    private static Context currentApplication() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            Object obj = m.invoke(null);
            return obj instanceof Context ? (Context) obj : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void registerReceiver(Context context) {
        if (receiverRegistered || context == null) {
            return;
        }
        synchronized (CoexDialogHook.class) {
            if (receiverRegistered) {
                return;
            }
            Context app = context.getApplicationContext();
            if (app == null) {
                app = context;
            }
            final Context sysCtx = app;
            sSysCtx = sysCtx;
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (ACTION_WIFI_AP_STATE_CHANGED.equals(action)) {
                        int apState = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1);
                        sendHotspotBandSync(sysCtx, apState);
                        return;
                    }
                    if (!ACTION_START_HOTSPOT.equals(action)
                            && !ACTION_SHOW.equals(action)
                            && !ACTION_SYNC_AIRDROP_STATE.equals(action)) {
                        return;
                    }
                    if (!verifyCallerToken(intent)) {
                        Log.w(TAG, "coex-dialog| 拒绝未认证的广播 action=" + action);
                        return;
                    }
                    if (ACTION_SYNC_AIRDROP_STATE.equals(action)) {
                        sAirdropActive = intent.getBooleanExtra(EXTRA_AIRDROP_ACTIVE, false);
                        sAirdropBusy = intent.getBooleanExtra(EXTRA_AIRDROP_BUSY, false);
                        int freq = intent.getIntExtra(EXTRA_AIRDROP_FREQ, 5745);
                        if (freq > 0) {
                            sAirdropFreq = freq;
                        }
                        sendHotspotBandSync(sysCtx, -1);
                        return;
                    }
                    if (ACTION_START_HOTSPOT.equals(action)) {
                        MAIN.post(() -> startWifiHotspot(sysCtx));
                        return;
                    }
                    String reqId = intent.getStringExtra(EXTRA_REQ_ID);
                    String title = intent.getStringExtra(EXTRA_TITLE);
                    String message = intent.getStringExtra(EXTRA_MESSAGE);
                    String positive = intent.getStringExtra(EXTRA_POSITIVE);
                    String negative = intent.getStringExtra(EXTRA_NEGATIVE);
                    String conflict = intent.getStringExtra(EXTRA_CONFLICT);
                    if (reqId == null || title == null || message == null) {
                        return;
                    }
                    sendAck(sysCtx, reqId);
                    java.util.Locale loc = sysCtx.getResources().getConfiguration().getLocales().get(0);
                    String defaultPositive = L10n.tr(loc, "开启", "開啟", "Turn On", "オンにする", "켜기");
                    String defaultNegative = L10n.tr(loc, "取消", "取消", "Cancel", "キャンセル", "취소");
                    MAIN.post(() ->
                            showGlassSystemDialog(sysCtx, reqId, title, message,
                                    positive != null ? positive : defaultPositive,
                                    negative != null ? negative : defaultNegative,
                                    conflict != null ? conflict : "hotspot", false));
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_SHOW);
            filter.addAction(ACTION_START_HOTSPOT);
            filter.addAction(ACTION_SYNC_AIRDROP_STATE);
            filter.addAction(ACTION_WIFI_AP_STATE_CHANGED);
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    sysCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    sysCtx.registerReceiver(receiver, filter);
                }
                receiverRegistered = true;
                Log.i(TAG, "coex-dialog| SystemUI 仲裁弹窗广播接收器已注册");
            } catch (Throwable t) {
                Log.e(TAG, "coex-dialog| SystemUI 广播注册失败：" + t);
            }
        }
    }

    private static void showGlassSystemDialog(Context sysCtx,
                                              String reqId,
                                              String title,
                                              String message,
                                              String positiveText,
                                              String negativeText,
                                              String conflictType, boolean warnedBusy) {
        try {
            Dialog prev = activeDialog;
            if (prev != null && prev.isShowing()) {
                Log.i(TAG, "coex-dialog| 仲裁弹窗已在展示，忽略重复弹出 req=" + reqId
                        + " conflict=" + conflictType);
                return;
            }
        } catch (Throwable ignored) {
        }

        boolean light = (sysCtx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES;
        float density = sysCtx.getResources().getDisplayMetrics().density;
        int radiusPx = dp(density, SHEET_RADIUS_DP);
        int displayW = sysCtx.getResources().getDisplayMetrics().widthPixels;
        int sheetW = Math.min(Math.max(displayW - dp(density, 32), dp(density, 280)), dp(density, 360));

        final boolean[] responded = {false};
        Dialog dialog = new Dialog(sysCtx, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        // 禁止点击空白区域或返回键关闭，必须通过「取消」或「开启」明确操作
        dialog.setCanceledOnTouchOutside(false);
        dialog.setCancelable(false);

        int shadowPad = dp(density, 22);
        FrameLayout shadowWrap = new FrameLayout(sysCtx);
        shadowWrap.setClipChildren(false);
        shadowWrap.setClipToPadding(false);
        shadowWrap.setPadding(shadowPad, shadowPad, shadowPad, shadowPad);

        // 外层玻璃卡片容器（PanelGlass 挂载前先用半透明兜底；挂载后替换为 ColorOS 17 系统弹窗原生实时模糊）
        int fallbackColor = light ? 0xE6F2F3F7 : 0xE6262628;
        FrameLayout card = new FrameLayout(sysCtx);
        GradientDrawable fallbackBg = new GradientDrawable();
        fallbackBg.setCornerRadius(radiusPx);
        fallbackBg.setColor(fallbackColor);
        card.setBackground(fallbackBg);
        card.setClipToOutline(true);
        card.setElevation(dp(density, 18));
        if (Build.VERSION.SDK_INT >= 28) {
            card.setOutlineAmbientShadowColor(light ? 0x1A000000 : 0x3D000000);
            card.setOutlineSpotShadowColor(light ? 0x26000000 : 0x52000000);
        }
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                setSmoothOutline(outline, view.getWidth(), view.getHeight(), radiusPx, SMOOTH_CORNER_WEIGHT);
            }
        });
        card.setForeground(new SystemDialogEdgeDrawable(radiusPx, density, light));

        LinearLayout content = new LinearLayout(sysCtx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setClipChildren(false);
        content.setClipToPadding(false);
        // 左右与底边距对齐 ColorOS 17 文件管理浮窗 COUIButtonBarLayout（16dp）；标题与正文另加 6dp 水平留白
        content.setPadding(dp(density, 16), dp(density, 24), dp(density, 16), dp(density, 16));
        // 对齐 ColorOS 17 coui_dialog_list_background_color_above_blur = @android:color/transparent
        content.setBackground(null);

        // 保留现状：标题 couiColorLabelPrimary (#E6000000/#E6FFFFFF)，正文 couiColorLabelSecondary (#8A000000/#8AFFFFFF)
        int titleColor = light ? 0xE6000000 : 0xE6FFFFFF;
        int bodyColor = light ? 0x8A000000 : 0x8AFFFFFF;
        int textPadH = dp(density, 6);

        TextView titleView = new TextView(sysCtx);
        titleView.setText(title);
        titleView.setTextColor(titleColor);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        titleView.setPadding(textPadH, 0, textPadH, 0);
        content.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView msgView = new TextView(sysCtx);
        msgView.setText(message);
        msgView.setTextColor(bodyColor);
        msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        msgView.setLineSpacing(dp(density, 3), 1.0f);
        msgView.setGravity(Gravity.CENTER_HORIZONTAL);
        msgView.setPadding(textPadH, 0, textPadH, 0);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = dp(density, 10);
        content.addView(msgView, msgLp);

        // 底部左右双全胶囊按钮（对齐 ColorOS 17 文件管理浮窗 COUIButtonBarLayout：44dp 高、8dp 间距、全胶囊平滑圆角+材质+拖动形变弹簧动效）
        LinearLayout btnRow = new LinearLayout(sysCtx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setClipChildren(false);
        btnRow.setClipToPadding(false);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(density, 20);

        // 左侧「取消」按钮：COUIButton SECONDARY（TYPE_CONTENT_SECONDARY_BUTTON 模糊 + TYPE_CONTENT_CAPSULE_2 边光内阴影 + coui_color_label_primary 文字）
        int cancelText = light ? 0xE6000000 : 0xE6FFFFFF;
        int cancelRipple = light ? 0x14000000 : 0x22FFFFFF;
        TextView cancelBtn = buildCapsuleButton(sysCtx, density, light, false, negativeText,
                cancelText, cancelRipple);
        int btnH = dp(density, BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        leftLp.rightMargin = dp(density, 4);
        cancelBtn.setOnClickListener(v -> {
            sLastPreDialogAt = 0L;
            if (!responded[0]) {
                responded[0] = true;
                sendResult(sysCtx, reqId, conflictType, false);
            }
            if (CONFLICT_AIRDROP_PRE.equals(conflictType)
                    || "airdrop".equals(conflictType)
                    || "airdrop_active_ap".equals(conflictType)) {
                scheduleHotspotTileReset(null);
            }
            dialog.dismiss();
        });
        btnRow.addView(cancelBtn, leftLp);

        // 右侧主操作按钮：COUIButton PRIMARY（TYPE_CONTENT_PRIMARY_BUTTON 主题蓝模糊 #E50080FF/#E61A8CFF + TYPE_CONTENT_CAPSULE_1 边光内阴影 + 白色文字）
        TextView okBtn = buildCapsuleButton(sysCtx, density, light, true, positiveText,
                Color.WHITE, 0x2EFFFFFF);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        rightLp.leftMargin = dp(density, 4);
        okBtn.setOnClickListener(v -> {
            if (!responded[0]) {
                responded[0] = true;
                sendResult(sysCtx, reqId, conflictType, true, warnedBusy);
            }
            dialog.dismiss();
        });
        btnRow.addView(okBtn, rightLp);

        content.addView(btnRow, rowLp);
        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        shadowWrap.addView(card, new FrameLayout.LayoutParams(sheetW, ViewGroup.LayoutParams.WRAP_CONTENT));

        int totalW = sheetW + shadowPad * 2;
        dialog.setContentView(shadowWrap, new ViewGroup.LayoutParams(totalW, ViewGroup.LayoutParams.WRAP_CONTENT));

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(totalW, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            if (lp != null) {
                // 对齐实机 SurfaceFlinger 采得的 ColorOS 17 系统跳转弹窗暗角（浅色 0.20f）
                lp.dimAmount = light ? 0.20f : 0.40f;
                // TYPE_SYSTEM_ERROR (2010) 层级高于通知中心与控制中心下拉面板
                lp.type = TYPE_SYSTEM_ERROR;
                window.setAttributes(lp);
            }
        }

        try {
            dialog.show();
        } catch (Throwable firstErr) {
            // 若部分 ROM 限制 2010，降级到 2008 / TYPE_APPLICATION_OVERLAY
            try {
                if (window != null) {
                    WindowManager.LayoutParams lp = window.getAttributes();
                    if (lp != null) {
                        lp.type = Build.VERSION.SDK_INT >= 26
                                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                : TYPE_SYSTEM_DIALOG;
                        window.setAttributes(lp);
                    }
                }
                dialog.show();
            } catch (Throwable secondErr) {
                Log.e(TAG, "coex-dialog| 系统级弹窗展示失败：" + secondErr);
                if (!responded[0]) {
                    sendResult(sysCtx, reqId, conflictType, false);
                }
                return;
            }
        }

        activeDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });
        // 挂载与 ColorOS 17 系统弹窗完全一致的实时模糊材质（必须在 show/attach 之后取 ViewRootImpl）
        card.post(() -> attachGlass(card, content, density, radiusPx, light));
        Log.i(TAG, "coex-dialog| 系统级毛玻璃居中弹窗已展示 req=" + reqId + " conflict=" + conflictType);
    }

    private static void attachGlass(FrameLayout card, LinearLayout content,
                                    float density, int radiusPx, boolean light) {
        try {
            PanelGlass glass = PanelGlass.attach(card);
            if (glass == null) {
                Log.i(TAG, "coex-dialog| PanelGlass 不可用，保持半透明兜底");
                return;
            }
            boolean material = glass.applyMaterial(light, true);
            boolean round = glass.corners(radiusPx, radiusPx);
            int blurPx = dp(density, SHEET_BLUR_DP);
            boolean blur = glass.radius(blurPx);
            card.setBackground(glass.drawable());
            card.setForeground(new SystemDialogEdgeDrawable(radiusPx, density, light));
            // ColorOS 17 原生 OplusBlurParam（blendMode=2 轻度叠色）已含完整通透玻璃材质，上层内容保持全透明；
            // 仅在 material 反射失败的旧 ROM 上补半透明兜底。
            if (material) {
                content.setBackground(null);
            } else {
                GradientDrawable fallbackTint = new GradientDrawable();
                fallbackTint.setCornerRadius(radiusPx);
                fallbackTint.setColor(light ? 0x7AF6F7FA : 0x7A1C1D22);
                content.setBackground(fallbackTint);
            }
            card.invalidateOutline();
            card.invalidate();
            Log.i(TAG, "coex-dialog| glass=" + glass.source()
                    + " translucentMaterial=" + material
                    + " blurPx=" + blurPx + (blur ? "" : "(rejected)")
                    + " round=" + round);
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| 毛玻璃降级为半透明圆角卡片：" + t);
        }
    }

    /** 使用 ColorOS 原生 {@code OplusOutline.setSmoothRoundRect} 裁剪超椭圆，不可用时回退标准圆角。 */
    private static void setSmoothOutline(Outline outline, int w, int h, float radiusPx, float weight) {
        try {
            Class<?> cls = Class.forName("com.oplus.graphics.OplusOutline");
            Object oplusOutline = cls.getConstructor(Outline.class).newInstance(outline);
            cls.getMethod("setSmoothRoundRect",
                            int.class, int.class, int.class, int.class, float.class, float.class)
                    .invoke(oplusOutline, 0, 0, w, h, radiusPx, weight);
            return;
        } catch (Throwable ignored) {
        }
        outline.setRoundRect(0, 0, w, h, radiusPx);
    }

    /**
     * 对齐 ColorOS 17 {@code COUIAlertDialogRootLayout} 的弹窗边界高光与内阴影：
     * Android 13+ 直接运行反编译提取的 COUI AGSL {@code ShadowEdge}（{@code NEW_G2} 超椭圆 +
     * {@code EDGE_STYLE_2} + {@code SHADOW_STYLE_0} + {@code DialogShadowEdgeParams}），
     * 低版本优雅回退到 Canvas 细高光描边。
     */
    private static final class SystemDialogEdgeDrawable extends Drawable {
        private static final String AGSL_NEW_G2_SHADOW_EDGE =
                "uniform float u_commonArray[12];\n"
                        + "uniform float u_shadow;\n"
                        + "uniform float u_shadowArray[16];\n"
                        + "uniform float u_edge;\n"
                        + "uniform float u_edgeArray[16];\n"
                        + "const float EPS = 1e-6;\n"
                        + "const float EFFECT_PARAM_THRESHOLD = 0.001;\n"
                        + "const float DEFAULT_TRANSITION_PIXELS = 4.0;\n"
                        + "const float kAbs = 1.0;\n"
                        + "const float kMax = 26.6;\n"
                        + "const float junctionXBand = 70.0;\n"
                        + "const float junctionYBand = 60.0;\n"
                        + "struct CommonDataRect {\n"
                        + "    vec2 halfResolution;\n"
                        + "    vec2 pos;\n"
                        + "    vec2 halfSize;\n"
                        + "    float coner;\n"
                        + "    float weight;\n"
                        + "    float preCalcMinC;\n"
                        + "};\n"
                        + "float getQuadrantValue(vec2 pos, vec4 values) {\n"
                        + "    vec2 s = step(vec2(0.0), pos);\n"
                        + "    float valueTop = mix(values.x, values.y, s.x);\n"
                        + "    float valueBot = mix(values.w, values.z, s.x);\n"
                        + "    return mix(valueTop, valueBot, s.y);\n"
                        + "}\n"
                        + "float noise(vec2 p) {\n"
                        + "    return fract(sin(dot(p.yx, vec2(79.1214, 78.233))) * 43760.5453);\n"
                        + "}\n"
                        + "float softLight(float A, float B) {\n"
                        + "    float l = B - (1.0 - 2.0 * A) * B * (1.0 - B);\n"
                        + "    float h = B + (2.0 * A - 1.0) * (sqrt(B) - B);\n"
                        + "    return mix(l, h, step(0.5, A));\n"
                        + "}\n"
                        + "float smoothAbs(float x, float k) { return sqrt(x * x + k * k); }\n"
                        + "float smoothMaxSqrt(float a, float b, float k) {\n"
                        + "    float d = a - b;\n"
                        + "    return 0.5 * (a + b + sqrt(d * d + k * k));\n"
                        + "}\n"
                        + "float sdCapsule(vec2 pLocal, vec2 halfSize, inout float zoneCap, inout float transitionPixels) {\n"
                        + "    bool isVertical = halfSize.x < halfSize.y;\n"
                        + "    vec2 hs = isVertical ? halfSize.yx : halfSize;\n"
                        + "    vec2 pl = isVertical ? pLocal.yx : pLocal;\n"
                        + "    vec2 q = vec2(smoothAbs(pl.x, kAbs), smoothAbs(pl.y, kAbs));\n"
                        + "    float r = hs.y;\n"
                        + "    float a = max(hs.x - r, 0.0);\n"
                        + "    zoneCap = abs(pl.x) - a;\n"
                        + "    float scale = r * 0.0125;\n"
                        + "    float kMaxEff = kMax * scale;\n"
                        + "    float xBandEff = junctionXBand * scale;\n"
                        + "    float yBandEff = junctionYBand * scale;\n"
                        + "    transitionPixels = max(DEFAULT_TRANSITION_PIXELS, xBandEff);\n"
                        + "    float s = q.x - a;\n"
                        + "    float xHard = max(s, 0.0);\n"
                        + "    float xSoft = (kMaxEff > 0.0) ? smoothMaxSqrt(s, 0.0, kMaxEff) : xHard;\n"
                        + "    float wx = 1.0 - smoothstep(0.0, max(xBandEff, 1e-3), abs(s));\n"
                        + "    float wy = smoothstep(r - max(yBandEff, 1e-3), r, q.y);\n"
                        + "    float x = mix(xHard, xSoft, clamp(wx * wy, 0.0, 1.0));\n"
                        + "    return length(vec2(x, q.y)) - r;\n"
                        + "}\n"
                        + "float powFast(float x, float n) { return exp2(log2(max(x, 1e-8)) * n); }\n"
                        + "float lpNorm(vec2 v, float n) {\n"
                        + "    v = abs(v);\n"
                        + "    float m = max(v.x, v.y);\n"
                        + "    if (m < 1e-8) return 0.0;\n"
                        + "    vec2 u = v / m;\n"
                        + "    float s = powFast(u.x, n) + powFast(u.y, n);\n"
                        + "    return m * exp2(log2(max(s, EPS)) / n);\n"
                        + "}\n"
                        + "float lpNorm4(vec2 v) {\n"
                        + "    v = abs(v);\n"
                        + "    vec2 v2 = v * v;\n"
                        + "    vec2 v4 = v2 * v2;\n"
                        + "    return sqrt(sqrt(max(v4.x + v4.y, 0.0)));\n"
                        + "}\n"
                        + "float sdRoundRect(vec2 p, vec2 halfSize, float r, float n, inout vec2 q) {\n"
                        + "    q = abs(p) - halfSize + vec2(r);\n"
                        + "    float nClamped = max(n, 2.0);\n"
                        + "    float dCorner = (abs(nClamped - 4.0) < 1e-3) ? lpNorm4(max(q, 0.0)) : lpNorm(max(q, 0.0), nClamped);\n"
                        + "    if (q.x > 0.0 && q.y > 0.0) return dCorner - r;\n"
                        + "    return max(q.x, q.y) - r;\n"
                        + "}\n"
                        + "float smoothSDF_D(vec2 p, vec2 b, float corner, float weight, inout float aaFactor) {\n"
                        + "    float rectSdf = 0.0;\n"
                        + "    float d_corner_zone = 0.0;\n"
                        + "    vec2 q_rect = vec2(0.0, 0.0);\n"
                        + "    float transitionPixels = DEFAULT_TRANSITION_PIXELS;\n"
                        + "    if (weight < 2.0) {\n"
                        + "        float zoneCap = 0.0;\n"
                        + "        if (weight > 1.005) {\n"
                        + "            float t = smoothstep(2.0, 1.0, weight);\n"
                        + "            float d_G2 = sdRoundRect(p, b, corner, 2.0, q_rect);\n"
                        + "            float zone_G2 = min(q_rect.x, q_rect.y);\n"
                        + "            float d_Capsule = sdCapsule(p, b, zoneCap, transitionPixels);\n"
                        + "            rectSdf = mix(d_G2, d_Capsule, t);\n"
                        + "            d_corner_zone = mix(zone_G2, zoneCap, t);\n"
                        + "        } else {\n"
                        + "            rectSdf = sdCapsule(p, b, zoneCap, transitionPixels);\n"
                        + "            d_corner_zone = zoneCap;\n"
                        + "        }\n"
                        + "    } else {\n"
                        + "        rectSdf = sdRoundRect(p, b, corner, weight, q_rect);\n"
                        + "        d_corner_zone = min(q_rect.x, q_rect.y);\n"
                        + "    }\n"
                        + "    aaFactor = smoothstep(-transitionPixels - 2.0, -transitionPixels * 0.2, d_corner_zone);\n"
                        + "    return rectSdf;\n"
                        + "}\n"
                        + "vec4 blendShadowColor(CommonDataRect rectData, vec4 color, float d, vec2 fragCoord) {\n"
                        + "    vec3 uFadeColor = vec3(u_shadowArray[0], u_shadowArray[1], u_shadowArray[2]);\n"
                        + "    vec3 uFadeAlpha = vec3(u_shadowArray[3], u_shadowArray[4], u_shadowArray[5]);\n"
                        + "    float uFadeIn = u_shadowArray[6];\n"
                        + "    vec2 uFadeOffset = vec2(u_shadowArray[7], u_shadowArray[8]);\n"
                        + "    vec2 uFadeScale = vec2(u_shadowArray[9], u_shadowArray[10]);\n"
                        + "    float uFadeInPara1 = u_shadowArray[11];\n"
                        + "    float uFadeInPara2 = u_shadowArray[12];\n"
                        + "    float uFadeOut = u_shadowArray[13];\n"
                        + "    float uFadeOutPara1 = u_shadowArray[14];\n"
                        + "    float uFadeOutPara2 = u_shadowArray[15];\n"
                        + "    vec2 fadeConer;\n"
                        + "    fadeConer.y = min(rectData.preCalcMinC, max(uFadeOut * 1.2, rectData.coner));\n"
                        + "    float fadeAlpha = 0.0;\n"
                        + "    if (any(greaterThan(uFadeAlpha.xy, vec2(EFFECT_PARAM_THRESHOLD)))) {\n"
                        + "        vec2 pos_new = rectData.pos - uFadeOffset;\n"
                        + "        fadeConer.x = getQuadrantValue(pos_new, vec4(u_commonArray[6], u_commonArray[7], u_commonArray[8], u_commonArray[9]));\n"
                        + "        float fadeLine = uFadeIn * -1.0;\n"
                        + "        vec2 halfSizeFade = rectData.halfSize * uFadeScale;\n"
                        + "        fadeConer.x = min(min(halfSizeFade.x, halfSizeFade.y), max(uFadeIn * 1.2, fadeConer.x));\n"
                        + "        if (rectData.weight < 2.0 || any(greaterThan(abs(pos_new), halfSizeFade - vec2(fadeConer.x)))) {\n"
                        + "            float aaF = 1.0;\n"
                        + "            float fadeSdf = smoothSDF_D(pos_new, halfSizeFade, fadeConer.x, rectData.weight, aaF);\n"
                        + "            float alpha = smoothstep(fadeLine, 0.0, fadeSdf);\n"
                        + "            if (uFadeInPara2 > EFFECT_PARAM_THRESHOLD) {\n"
                        + "                alpha = pow(alpha, uFadeInPara1) * uFadeInPara2 + (1.0 - uFadeInPara2) * alpha;\n"
                        + "            }\n"
                        + "            fadeAlpha = alpha * (uFadeAlpha.x - uFadeAlpha.y) + uFadeAlpha.y;\n"
                        + "        } else {\n"
                        + "            fadeAlpha = uFadeAlpha.y;\n"
                        + "        }\n"
                        + "    }\n"
                        + "    if (uFadeAlpha.z > EFFECT_PARAM_THRESHOLD) {\n"
                        + "        float fadeLine = uFadeOut * -1.0;\n"
                        + "        if (rectData.weight < 2.0 || any(greaterThan(abs(rectData.pos), rectData.halfSize - vec2(fadeConer.y)))) {\n"
                        + "            float fadeSdf = d;\n"
                        + "            if (abs(fadeConer.y - rectData.coner) >= EFFECT_PARAM_THRESHOLD) {\n"
                        + "                float aaF = 1.0;\n"
                        + "                fadeSdf = smoothSDF_D(rectData.pos, rectData.halfSize, fadeConer.y, rectData.weight, aaF);\n"
                        + "            }\n"
                        + "            float alpha = smoothstep(fadeLine, 0.0, fadeSdf);\n"
                        + "            if (uFadeOutPara2 > EFFECT_PARAM_THRESHOLD) {\n"
                        + "                alpha = pow(alpha, uFadeOutPara1) * uFadeOutPara2 + (1.0 - uFadeOutPara2) * alpha;\n"
                        + "            }\n"
                        + "            fadeAlpha = mix(fadeAlpha, 1.0, alpha * uFadeAlpha.z);\n"
                        + "        }\n"
                        + "    }\n"
                        + "    vec2 uv_pos = fragCoord.xy * 0.013;\n"
                        + "    float n = clamp((noise(uv_pos) - 0.5) * 0.01 + 0.5, 0.0, 1.0);\n"
                        + "    fadeAlpha = clamp(softLight(n, fadeAlpha), 0.0, 1.0);\n"
                        + "    vec4 fadeColor = vec4(uFadeColor * fadeAlpha, fadeAlpha);\n"
                        + "    vec4 reColor;\n"
                        + "    reColor.rgb = color.rgb * (1.0 - fadeColor.a) + fadeColor.rgb;\n"
                        + "    reColor.a = color.a * (1.0 - fadeColor.a) + fadeColor.a;\n"
                        + "    return reColor;\n"
                        + "}\n"
                        + "float getDis(vec2 pos, vec2 halfsize) {\n"
                        + "    vec2 rect = abs(pos - halfsize);\n"
                        + "    return rect.x + rect.y;\n"
                        + "}\n"
                        + "vec4 blendEdge(CommonDataRect rectData, vec4 color, float d) {\n"
                        + "    vec3 uRectLineColor = vec3(u_edgeArray[0], u_edgeArray[1], u_edgeArray[2]);\n"
                        + "    vec2 rectLineNear = vec2(u_edgeArray[3], u_edgeArray[4]);\n"
                        + "    vec2 rectLineFar = vec2(u_edgeArray[5], u_edgeArray[6]);\n"
                        + "    vec2 uRectLineAlpha = vec2(u_edgeArray[7], u_edgeArray[8]);\n"
                        + "    vec4 rectLineFade = vec4(u_edgeArray[9], u_edgeArray[10], u_edgeArray[11], u_edgeArray[12]);\n"
                        + "    float uAngle = u_edgeArray[13];\n"
                        + "    float uRectLinePara1 = u_edgeArray[14];\n"
                        + "    float uRectLinePara2 = u_edgeArray[15];\n"
                        + "    if (d < -max(rectLineNear.y, rectLineFar.y)) return color;\n"
                        + "    float distanceAll = (rectData.halfSize.x + rectData.halfSize.y) * 2.0;\n"
                        + "    vec2 halfSize = rectData.halfSize;\n"
                        + "    float ratio = mod(uAngle + rectData.halfSize.x / distanceAll * 0.5 + 0.5, 1.0);\n"
                        + "    vec2 dir_pos = normalize(rectData.pos);\n"
                        + "    vec2 dirAbs_pos = abs(dir_pos);\n"
                        + "    vec2 pos_n = min(vec2(dirAbs_pos.xy * halfSize.yx / max(vec2(EFFECT_PARAM_THRESHOLD), dirAbs_pos.yx)), halfSize) * sign(dir_pos);\n"
                        + "    vec2 halfSize_sym = vec2(-halfSize.y, halfSize.x);\n"
                        + "    float flag = mix(-1.0, 1.0, step(ratio, 0.5)) * dot(halfSize_sym, pos_n);\n"
                        + "    float dis_point = distanceAll * min(ratio, 1.0 - ratio) * 2.0;\n"
                        + "    float dis_pos = getDis(pos_n, halfSize);\n"
                        + "    float distance_near = mix(dis_point + dis_pos, abs(dis_point - dis_pos), step(0.0, flag));\n"
                        + "    distance_near = min(2.0 * distanceAll - distance_near, distance_near);\n"
                        + "    float lineNearAlpha = uRectLineAlpha.x * smoothstep(rectLineFade.y * distanceAll, rectLineFade.x * distanceAll, distance_near);\n"
                        + "    float lineFarAlpha = uRectLineAlpha.y * smoothstep(rectLineFade.w * distanceAll, rectLineFade.z * distanceAll, distanceAll - distance_near);\n"
                        + "    float lineNearSdf = smoothstep(-rectLineNear.y, -rectLineNear.x, d);\n"
                        + "    float lineFarSdf = smoothstep(-rectLineFar.y, -rectLineFar.x, d);\n"
                        + "    if (uRectLinePara2 > EFFECT_PARAM_THRESHOLD) {\n"
                        + "        lineNearSdf = pow(lineNearSdf, uRectLinePara1) * uRectLinePara2 + (1.0 - uRectLinePara2) * lineNearSdf;\n"
                        + "        lineFarSdf = pow(lineFarSdf, uRectLinePara1) * uRectLinePara2 + (1.0 - uRectLinePara2) * lineFarSdf;\n"
                        + "    }\n"
                        + "    float lineAlpha = clamp(lineNearAlpha * lineNearSdf + lineFarAlpha * lineFarSdf, 0.0, 1.0);\n"
                        + "    vec4 rectLineColor = vec4(uRectLineColor * lineAlpha, lineAlpha);\n"
                        + "    vec4 reColor;\n"
                        + "    reColor.rgb = color.rgb * (1.0 - rectLineColor.a) + rectLineColor.rgb;\n"
                        + "    reColor.a = color.a * (1.0 - rectLineColor.a) + rectLineColor.a;\n"
                        + "    return reColor;\n"
                        + "}\n"
                        + "vec4 main(vec2 fragCoord) {\n"
                        + "    CommonDataRect rectData;\n"
                        + "    rectData.halfResolution = vec2(u_commonArray[0], u_commonArray[1]) * 0.5;\n"
                        + "    rectData.pos = vec2(fragCoord.x, u_commonArray[1] - fragCoord.y) - vec2(u_commonArray[2], u_commonArray[3]) - rectData.halfResolution;\n"
                        + "    rectData.halfSize = vec2(u_commonArray[4], u_commonArray[5]) * 0.5;\n"
                        + "    vec2 s = step(vec2(0.0), rectData.pos);\n"
                        + "    float rTop = mix(u_commonArray[6], u_commonArray[7], s.x);\n"
                        + "    float rBot = mix(u_commonArray[9], u_commonArray[8], s.x);\n"
                        + "    rectData.coner = mix(rTop, rBot, s.y);\n"
                        + "    rectData.weight = u_commonArray[10];\n"
                        + "    rectData.preCalcMinC = min(rectData.halfSize.x, rectData.halfSize.y);\n"
                        + "    float aaFactor = 1.0;\n"
                        + "    float d = smoothSDF_D(rectData.pos, rectData.halfSize, rectData.coner, rectData.weight, aaFactor);\n"
                        + "    float aa = mix(EPS, 1.0, aaFactor);\n"
                        + "    float shape = 1.0 - smoothstep(-aa, aa, d);\n"
                        + "    if (shape < EFFECT_PARAM_THRESHOLD) return vec4(0.0);\n"
                        + "    vec4 color = vec4(0.0);\n"
                        + "    if (u_shadow > 0.5) color = blendShadowColor(rectData, color, d, fragCoord);\n"
                        + "    if (u_edge > 0.5) color = blendEdge(rectData, color, d);\n"
                        + "    return color * shape;\n"
                        + "}\n";

        private final float radius;
        private final float density;
        private final boolean light;
        private final Paint shaderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fallbackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF fallbackRect = new RectF();
        private final float[] commonArr = new float[12];
        private final float[] shadowArr = new float[16];
        private final float[] edgeArr = new float[16];
        private RuntimeShader runtimeShader;
        private int lastW;
        private int lastH;

        SystemDialogEdgeDrawable(int radiusPx, float density, boolean light) {
            this.radius = radiusPx;
            this.density = density;
            this.light = light;
            fallbackPaint.setStyle(Paint.Style.STROKE);
            fallbackPaint.setStrokeWidth(Math.max(1f, density));
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    runtimeShader = new RuntimeShader(AGSL_NEW_G2_SHADOW_EDGE);
                    shaderPaint.setBlendMode(BlendMode.SRC_OVER);
                } catch (Throwable t) {
                    Log.w(TAG, "coex-dialog| AGSL ShadowEdge 编译失败，回退 Canvas 描边：" + t);
                    runtimeShader = null;
                }
            }
        }

        private void updateUniforms(int w, int h) {
            commonArr[0] = w;
            commonArr[1] = h;
            commonArr[2] = 0f;
            commonArr[3] = 0f;
            commonArr[4] = w;
            commonArr[5] = h;
            commonArr[6] = radius;
            commonArr[7] = radius;
            commonArr[8] = radius;
            commonArr[9] = radius;
            commonArr[10] = SMOOTH_CORNER_WEIGHT;
            commonArr[11] = 1.0f;

            float scale = Math.max(1.0f, density) * 0.34f;
            float wNorm = Math.max(1.0f, w) / scale;
            float hNorm = Math.max(1.0f, h) / scale;

            // SHADOW_STYLE_0 + DialogShadowEdgeParams (fadeAlphaX: light=0.4f, dark=0.03f)
            float fadeAlphaX = light ? 0.4f : 0.03f;
            shadowArr[0] = 1.0f;
            shadowArr[1] = 1.0f;
            shadowArr[2] = 1.0f;
            shadowArr[3] = fadeAlphaX;
            shadowArr[4] = 0.0f;
            shadowArr[5] = 0.0f;
            shadowArr[6] = 120.0f * scale;
            shadowArr[7] = 0.0f;
            shadowArr[8] = 20.0f * scale;
            shadowArr[9] = (400.0f * 0.3f) / wNorm + 1.0f;
            shadowArr[10] = (100.0f * 0.15f) / hNorm + 1.0f;
            shadowArr[11] = 4.0f;
            shadowArr[12] = 0.9f;
            shadowArr[13] = 20.0f * scale;
            shadowArr[14] = 4.0f;
            shadowArr[15] = 0.7f;

            // EDGE_STYLE_2 + DialogShadowEdgeParams (light: 4dp/0.6f, dark: 2dp/0.3f)
            float lineWidthPx = (light ? 4.0f : 2.0f) * density;
            float lineAlpha = light ? 0.6f : 0.3f;
            float f16 = lineWidthPx / 10.0f;
            edgeArr[0] = 1.0f;
            edgeArr[1] = 1.0f;
            edgeArr[2] = 1.0f;
            edgeArr[3] = Math.max(2.0f * f16, 2.0f);
            edgeArr[4] = Math.max(8.0f * f16, 2.0f) + edgeArr[3];
            edgeArr[5] = Math.max(2.0f * f16, 2.0f);
            edgeArr[6] = Math.max(2.0f * f16, 2.0f) + edgeArr[5];
            edgeArr[7] = 0.7f * lineAlpha;
            edgeArr[8] = 0.6f * lineAlpha;
            computeFade(0.18f, 0.35f, 600.0f, 200.0f, wNorm, hNorm, edgeArr, 9, 10);
            computeFade(0.25f, 0.25f, 600.0f, 200.0f, wNorm, hNorm, edgeArr, 11, 12);
            edgeArr[10] += edgeArr[9];
            edgeArr[12] += edgeArr[11];
            edgeArr[13] = 0.0f;
            edgeArr[14] = 4.0f;
            edgeArr[15] = 0.8f;

            if (Build.VERSION.SDK_INT >= 33 && runtimeShader != null) {
                runtimeShader.setFloatUniform("u_commonArray", commonArr);
                runtimeShader.setFloatUniform("u_shadow", 1.0f);
                runtimeShader.setFloatUniform("u_shadowArray", shadowArr);
                runtimeShader.setFloatUniform("u_edge", 1.0f);
                runtimeShader.setFloatUniform("u_edgeArray", edgeArr);
            }
        }

        private static void computeFade(float a0, float a1, float refW, float refH,
                                        float wNorm, float hNorm, float[] out, int idx0, int idx1) {
            float refPerim = (refH + refW) * 2.0f;
            float curPerim = (hNorm + wNorm) * 2.0f;
            float sum = a0 + a1;
            float scaled = sum * refPerim;
            if (scaled > refW) {
                float p1 = a1 * refPerim;
                out[idx0] = ((wNorm + (scaled - refW)) - p1) / curPerim;
                out[idx1] = p1 / curPerim;
                return;
            }
            float rem = refW - scaled;
            if (sum <= 0.0f) {
                out[idx0] = a0;
                out[idx1] = a1;
            } else {
                float span = (wNorm - rem) / curPerim;
                out[idx0] = (a0 * span) / sum;
                out[idx1] = (span * a1) / sum;
            }
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            int w = b.width();
            int h = b.height();
            if (w <= 0 || h <= 0) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 33 && runtimeShader != null && canvas.isHardwareAccelerated()) {
                if (w != lastW || h != lastH) {
                    lastW = w;
                    lastH = h;
                    updateUniforms(w, h);
                }
                shaderPaint.setShader(runtimeShader);
                canvas.drawPaint(shaderPaint);
                return;
            }
            float strokeW = fallbackPaint.getStrokeWidth();
            float half = strokeW * 0.5f;
            fallbackRect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            float r = Math.max(0f, radius - half);
            int topPeak = light ? 0x80FFFFFF : 0x3DFFFFFF;
            fallbackPaint.setShader(new LinearGradient(
                    0f, b.top, 0f, b.bottom,
                    new int[]{topPeak, light ? 0x38FFFFFF : 0x1AFFFFFF, topPeak},
                    new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawRoundRect(fallbackRect, r, r, fallbackPaint);
        }

        @Override public void setAlpha(int alpha) {
            shaderPaint.setAlpha(alpha);
            fallbackPaint.setAlpha(alpha);
        }

        @Override public void setColorFilter(ColorFilter cf) {
            shaderPaint.setColorFilter(cf);
            fallbackPaint.setColorFilter(cf);
        }

        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /**
     * 构造 ColorOS 17 文件管理浮窗同款全胶囊 {@code COUIButton}：
     * <ul>
     *   <li>全胶囊超椭圆轮廓（{@code OplusOutline.setSmoothRoundRect(..., r, 1.0f)}）+ {@code OplusMaterialCornerParams(r, 1.0f)}</li>
     *   <li>{@code OplusViewBackgroundRenderEffect} 实时背景模糊：
     *       SECONDARY（左）{@code blur=25, #CCFFFFFF/#33FFFFFF SRC_OVER}；
     *       PRIMARY（右）{@code blur=10, #E50080FF/#E61A8CFF SRC_OVER + #00FFFFFF/#19FFFFFF OVERLAY}</li>
     *   <li>{@code OplusMaterialUtil.setEdgeParams / setShadowParams}：
     *       SECONDARY={@code TYPE_CONTENT_CAPSULE_2}，PRIMARY={@code TYPE_CONTENT_CAPSULE_1}</li>
     *   <li>{@link ButtonTouchMotion}：复刻 {@code COUITouchMotionAnimator} 按压缩放 + 橡皮筋拖动位移动效 + 面积守恒拉伸形变回弹</li>
     * </ul>
     */
    private static TextView buildCapsuleButton(Context ctx, float density, boolean light,
                                               boolean primary, String label,
                                               int textColor, int rippleColor) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setGravity(Gravity.CENTER);
        tv.setClickable(true);
        tv.setFocusable(true);
        int pillRadius = dp(density, BUTTON_HEIGHT_DP / 2);

        boolean bgBlurApplied = applyNativeButtonBackdropBlur(tv, light, primary);
        GradientDrawable maskOrFill = new GradientDrawable();
        maskOrFill.setCornerRadius(pillRadius);
        if (bgBlurApplied) {
            // 原生背景 RenderEffect 已完成模糊 + 混合染色；背景仅保留水波纹遮罩，避免不透明覆盖糊底
            maskOrFill.setColor(Color.WHITE);
            tv.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, maskOrFill));
        } else {
            int fallbackFill = primary
                    ? (light ? 0xE50080FF : 0xE61A8CFF)
                    : (light ? 0xCCFFFFFF : 0x33FFFFFF);
            maskOrFill.setColor(fallbackFill);
            tv.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), maskOrFill, null));
        }

        tv.setClipToOutline(true);
        tv.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = view.getHeight() * 0.5f;
                setSmoothOutline(outline, view.getWidth(), view.getHeight(),
                        r > 0f ? r : pillRadius, CAPSULE_CORNER_WEIGHT);
            }
        });
        applyNativeCapsuleMaterial(tv, density, light, primary, pillRadius);
        tv.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
            int h = bottom - top;
            if (h > 0 && h != (ob - ot)) {
                applyNativeCornerParams(v, h * 0.5f);
            }
        });
        ButtonTouchMotion.attach(tv, density);
        return tv;
    }

    /**
     * 复刻 {@code COUIMaterialBlurEffect.TYPE_CONTENT_SECONDARY_BUTTON} 与
     * {@code COUIMaterialThemeBlurEffect.TYPE_CONTENT_PRIMARY_BUTTON} 的背景实时模糊。
     */
    private static boolean applyNativeButtonBackdropBlur(View view, boolean light, boolean primary) {
        if (Build.VERSION.SDK_INT < 31) {
            return false;
        }
        try {
            float blurRadius = primary ? 10.0f : 25.0f;
            int layer1Color;
            int layer2Color;
            BlendMode layer2Mode;
            if (primary) {
                layer1Color = light ? 0xE50080FF : 0xE61A8CFF;
                layer2Color = light ? 0x00FFFFFF : 0x19FFFFFF;
                layer2Mode = BlendMode.OVERLAY;
            } else {
                layer1Color = light ? 0xCCFFFFFF : 0x33FFFFFF;
                layer2Color = 0x00FFFFFF;
                layer2Mode = BlendMode.SRC_OVER;
            }
            RenderEffect blur = RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.MIRROR);
            RenderEffect c1 = RenderEffect.createColorFilterEffect(
                    new BlendModeColorFilter(layer1Color, BlendMode.SRC_OVER), blur);
            RenderEffect c2 = RenderEffect.createColorFilterEffect(
                    new BlendModeColorFilter(layer2Color, layer2Mode), c1);
            Class<?> cls = Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect");
            cls.getMethod("setBackgroundRenderEffect", RenderEffect.class, View.class)
                    .invoke(null, c2, view);
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| OplusViewBackgroundRenderEffect 不可用，按钮回退纯色填充：" + t);
            return false;
        }
    }

    private static void applyNativeCornerParams(View view, float radiusPx) {
        try {
            Class<?> utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil");
            Class<?> cornerCls = Class.forName("com.oplus.view.material.OplusMaterialCornerParams");
            Object corner = cornerCls.getConstructor(float.class, float.class)
                    .newInstance(radiusPx, CAPSULE_CORNER_WEIGHT);
            utilCls.getMethod("setCornerParams", View.class, cornerCls).invoke(null, view, corner);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 套用反编译自 ColorOS 17 {@code COUIMaterialStrokeEffect} 的原生按钮边光、内阴影与圆角材质：
     * <ul>
     *   <li>PRIMARY（右，{@code TYPE_CONTENT_CAPSULE_1}）：{@code edgeWidth=2.8dp, edgeAlpha=0.30(浅)/0.26(深),
     *       shadowFadeIn=0.10(浅)/0.08(深), shadowFadeOut=1.0, shadowFadeScale=1.0(浅)/0.8(深)}</li>
     *   <li>SECONDARY（左，{@code TYPE_CONTENT_CAPSULE_2}）：{@code edgeWidth=2.8dp, edgeAlpha=0.50,
     *       shadowFadeIn=0.10(浅)/0.05(深), shadowFadeOut=1.0, shadowFadeScale=1.0}</li>
     * </ul>
     */
    private static void applyNativeCapsuleMaterial(View view, float density, boolean light,
                                                   boolean primary, float radiusPx) {
        try {
            Class<?> utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil");
            Class<?> edgeCls = Class.forName("com.oplus.view.material.OplusMaterialEdgeParams");
            Class<?> shadowCls = Class.forName("com.oplus.view.material.OplusMaterialShadowParams");
            float edgeAlpha = primary ? (light ? 0.30f : 0.26f) : 0.50f;
            float shadowFadeIn = primary ? (light ? 0.10f : 0.08f) : (light ? 0.10f : 0.05f);
            float shadowScale = primary ? (light ? 1.0f : 0.8f) : 1.0f;
            Object edge = edgeCls.getConstructor(int.class, float.class, float.class, float.class)
                    .newInstance(1, 2.8f * density, edgeAlpha, 0.0f);
            Object shadow = shadowCls.getConstructor(int.class, float.class, float.class, float.class)
                    .newInstance(1, 1.0f, shadowFadeIn, shadowScale);
            utilCls.getMethod("setEdgeParams", View.class, edgeCls).invoke(null, view, edge);
            utilCls.getMethod("setShadowParams", View.class, shadowCls).invoke(null, view, shadow);
            applyNativeCornerParams(view, radiusPx);
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| OplusMaterialUtil 胶囊边光不可用，保持纯圆角按钮：" + t);
        }
    }

    /**
     * 复刻 ColorOS 17 {@code COUITouchMotionAnimator}（Olivelink 按钮触控/拖动弹簧物理）：
     * <ul>
     *   <li>按压缩放（{@code COUIPressAnimatorUnit} candy 模式）：按下缩至 0.94（response=0.30, bounce=0.0），松手回弹（response=0.50, bounce=0.50）</li>
     *   <li>橡皮筋跟手位移（{@code COUIRubberAnimatorUnit}）：{@code k2.p.a(delta, 0.05, 28dp)}，拖动弹簧 (0.15, 0.15)，松手回弹 (0.42, 0.65)</li>
     *   <li>面积守恒拉伸形变（{@code COUIDeformAnimatorUnit}）：{@code deformDist=150dp, factor=0.55, maxScale=1.06}，沿拖动轴拉伸、垂直轴收缩 {@code 1/s}，松手弹簧复位</li>
     * </ul>
     */
    private static final class ButtonTouchMotion implements View.OnTouchListener,
            Choreographer.FrameCallback, View.OnAttachStateChangeListener {
        private static final float PRESS_TARGET_SCALE = 0.94f;
        private static final float PRESS_DOWN_RESPONSE = 0.30f;
        private static final float PRESS_DOWN_BOUNCE = 0.0f;
        private static final float PRESS_UP_RESPONSE = 0.50f;
        private static final float PRESS_UP_BOUNCE = 0.50f;

        private static final float RUBBER_MAX_DP = 28.0f;
        private static final float RUBBER_FACTOR = 0.05f;
        private static final float DEFORM_MAX_DP = 150.0f;
        private static final float DEFORM_FACTOR = 0.55f;
        private static final float DEFORM_MAX_SCALE = 1.06f;

        private static final float DRAG_RESPONSE = 0.15f;
        private static final float DRAG_BOUNCE = 0.15f;
        private static final float RELEASE_RESPONSE = 0.42f;
        private static final float RELEASE_BOUNCE = 0.65f;

        private final View target;
        private final float rubberMaxPx;
        private final float deformMaxPx;

        private final Spring1D pressScale = new Spring1D(1.0f, PRESS_DOWN_RESPONSE, PRESS_DOWN_BOUNCE);
        private final Spring1D transX = new Spring1D(0.0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final Spring1D transY = new Spring1D(0.0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final Spring1D deformX = new Spring1D(1.0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final Spring1D deformY = new Spring1D(1.0f, DRAG_RESPONSE, DRAG_BOUNCE);

        private float downRawX;
        private float downRawY;
        private boolean tracking;
        private boolean running;
        private long lastFrameNs;

        static void attach(View view, float density) {
            ButtonTouchMotion motion = new ButtonTouchMotion(view, density);
            view.setOnTouchListener(motion);
            view.addOnAttachStateChangeListener(motion);
        }

        private ButtonTouchMotion(View target, float density) {
            this.target = target;
            this.rubberMaxPx = RUBBER_MAX_DP * density;
            this.deformMaxPx = DEFORM_MAX_DP * density;
        }

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            if (!v.isEnabled()) {
                return false;
            }
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                tracking = true;
                pressScale.setParams(PRESS_DOWN_RESPONSE, PRESS_DOWN_BOUNCE);
                pressScale.target = PRESS_TARGET_SCALE;
                transX.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                transY.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                deformX.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                deformY.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                startLoop();
            } else if (action == MotionEvent.ACTION_MOVE && tracking) {
                float dx = ev.getRawX() - downRawX;
                float dy = ev.getRawY() - downRawY;
                transX.target = rubberBand(dx, RUBBER_FACTOR, rubberMaxPx);
                transY.target = rubberBand(dy, RUBBER_FACTOR, rubberMaxPx);
                updateDeformTargets(dx, dy);
                startLoop();
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && tracking) {
                tracking = false;
                pressScale.setParams(PRESS_UP_RESPONSE, PRESS_UP_BOUNCE);
                pressScale.target = 1.0f;
                transX.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                transY.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                transX.target = 0.0f;
                transY.target = 0.0f;
                deformX.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                deformY.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                deformX.target = 1.0f;
                deformY.target = 1.0f;
                startLoop();
            }
            // 返回 false，保留原生点击与 Ripple 水波纹事件链
            return false;
        }

        private static float rubberBand(float delta, float factor, float maxDist) {
            if (maxDist <= 0f || delta == 0f) {
                return 0f;
            }
            float abs = Math.abs(delta);
            return (1.0f - (1.0f / (((factor * abs) / maxDist) + 1.0f))) * maxDist * Math.signum(delta);
        }

        private void updateDeformTargets(float dx, float dy) {
            float ax = Math.abs(dx);
            float ay = Math.abs(dy);
            float sum = ax + ay;
            if (sum <= 0.5f || deformMaxPx <= 0f) {
                deformX.target = 1.0f;
                deformY.target = 1.0f;
                return;
            }
            float sxAlong = 1.0f + (Math.abs(rubberBand(ax, DEFORM_FACTOR, deformMaxPx)) / deformMaxPx)
                    * (DEFORM_MAX_SCALE - 1.0f);
            float syAlong = 1.0f + (Math.abs(rubberBand(ay, DEFORM_FACTOR, deformMaxPx)) / deformMaxPx)
                    * (DEFORM_MAX_SCALE - 1.0f);
            float wx = ax / sum;
            float wy = ay / sum;
            double logX = wx * Math.log(sxAlong) + wy * Math.log(1.0 / syAlong);
            double logY = wx * Math.log(1.0 / sxAlong) + wy * Math.log(syAlong);
            deformX.target = (float) Math.exp(logX);
            deformY.target = (float) Math.exp(logY);
        }

        private void startLoop() {
            if (!running) {
                running = true;
                lastFrameNs = 0L;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) {
                return;
            }
            float dt = lastFrameNs == 0L ? (1.0f / 60.0f) : (frameTimeNanos - lastFrameNs) * 1e-9f;
            lastFrameNs = frameTimeNanos;
            if (dt > 0.05f) {
                dt = 0.05f;
            }
            boolean active = false;
            active |= pressScale.step(dt, 0.0005f);
            active |= transX.step(dt, 0.05f);
            active |= transY.step(dt, 0.05f);
            active |= deformX.step(dt, 0.0005f);
            active |= deformY.step(dt, 0.0005f);

            target.setTranslationX(transX.value);
            target.setTranslationY(transY.value);
            target.setScaleX(pressScale.value * deformX.value);
            target.setScaleY(pressScale.value * deformY.value);

            if (active || tracking) {
                Choreographer.getInstance().postFrameCallback(this);
            } else {
                running = false;
            }
        }

        @Override public void onViewAttachedToWindow(View v) {}

        @Override
        public void onViewDetachedFromWindow(View v) {
            running = false;
            tracking = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }

        private static final class Spring1D {
            float value;
            float target;
            float velocity;
            private float omega;
            private float damping;

            Spring1D(float initial, float response, float bounce) {
                this.value = initial;
                this.target = initial;
                setParams(response, bounce);
            }

            void setParams(float response, float bounce) {
                float r = Math.max(0.05f, response);
                this.omega = (float) (2.0 * Math.PI / r);
                this.damping = Math.max(0.15f, 1.0f - bounce);
            }

            boolean step(float dt, float eps) {
                // 两步半隐式欧拉子步进，高刚度下数值稳定
                int sub = 2;
                float h = dt / sub;
                for (int i = 0; i < sub; i++) {
                    float disp = value - target;
                    float acc = -(omega * omega) * disp - (2.0f * damping * omega) * velocity;
                    velocity += acc * h;
                    value += velocity * h;
                }
                if (Math.abs(value - target) < eps && Math.abs(velocity) < eps * 10.0f) {
                    value = target;
                    velocity = 0.0f;
                    return false;
                }
                return true;
            }
        }
    }

    private static int dp(float density, int v) {
        return Math.round(v * density);
    }

    private static void startWifiHotspot(Context sysCtx) {
        // 放行本次用户确认后的个人热点启动，避免被前置拦截钩子二次拦下
        sBypassHotspotInterceptUntil = android.os.SystemClock.uptimeMillis() + 4_000L;
        // 优先走 SystemUI 特权 TetheringManager.startTethering(TETHERING_WIFI)，与控制中心热点磁贴完全一致
        try {
            Object tm = sysCtx.getSystemService("tethering");
            if (tm != null) {
                Class<?> tmCls = tm.getClass();
                Class<?> reqCls = Class.forName("android.net.TetheringManager$TetheringRequest");
                Class<?> builderCls = Class.forName("android.net.TetheringManager$TetheringRequest$Builder");
                Class<?> cbCls = Class.forName("android.net.TetheringManager$StartTetheringCallback");
                Object builder = builderCls.getConstructor(int.class).newInstance(0); // TETHERING_WIFI = 0
                Object req = builderCls.getMethod("build").invoke(builder);
                java.util.concurrent.Executor exec = Runnable::run;
                Object cb = java.lang.reflect.Proxy.newProxyInstance(
                        cbCls.getClassLoader(),
                        new Class<?>[]{cbCls},
                        (proxy, method, args) -> null);
                Method start = tmCls.getMethod("startTethering", reqCls, java.util.concurrent.Executor.class, cbCls);
                start.invoke(tm, req, exec, cb);
                Log.i(TAG, "coex-dialog| 已通过 TetheringManager.startTethering 启动个人热点");
                return;
            }
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| TetheringManager 启动热点回退：" + t);
        }
        try {
            Object cm = sysCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                for (Method m : cm.getClass().getMethods()) {
                    if ("startTethering".equals(m.getName()) && m.getParameterTypes().length == 3) {
                        m.invoke(cm, 0, false, null);
                        Log.i(TAG, "coex-dialog| 已通过 ConnectivityManager.startTethering 启动个人热点");
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| ConnectivityManager 启动热点回退：" + t);
        }
        try {
            Object wm = sysCtx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                Method m = wm.getClass().getMethod("startTetheredHotspot",
                        Class.forName("android.net.wifi.SoftApConfiguration"));
                m.invoke(wm, new Object[]{null});
                Log.i(TAG, "coex-dialog| 已通过 WifiManager.startTetheredHotspot 启动个人热点");
            }
        } catch (Throwable t) {
            Log.e(TAG, "coex-dialog| 启动个人热点失败：" + t);
        }
    }

    private static void sendAck(Context ctx, String reqId) {
        Intent ack = new Intent(ACTION_ACK);
        ack.setPackage(SELF_PKG);
        ack.putExtra(EXTRA_REQ_ID, reqId);
        try {
            ctx.sendBroadcast(ack);
        } catch (Throwable ignored) {
        }
    }

    private static void sendResult(Context ctx, String reqId, String conflictType, boolean accepted) {
        sendResult(ctx, reqId, conflictType, accepted, false);
    }

    private static void sendResult(Context ctx, String reqId, String conflictType, boolean accepted,
            boolean warnedBusy) {
        Intent res = new Intent(ACTION_RESULT);
        res.putExtra(EXTRA_INTERRUPT_CONFIRMED, accepted && warnedBusy);
        res.setPackage(SELF_PKG);
        res.putExtra(EXTRA_REQ_ID, reqId);
        res.putExtra(EXTRA_CONFLICT, conflictType);
        res.putExtra(EXTRA_ACCEPTED, accepted);
        try {
            ctx.sendBroadcast(res);
        } catch (Throwable t) {
            Log.e(TAG, "coex-dialog| 回传结果失败：" + t);
        }
    }
}
