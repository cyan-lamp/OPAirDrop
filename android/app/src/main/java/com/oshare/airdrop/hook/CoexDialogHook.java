package com.oshare.airdrop.hook;

import com.oshare.airdrop.ui.PanelGlass;
import com.oshare.airdrop.ui.Scheme;

import android.app.Application;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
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

    public static final String EXTRA_REQ_ID = "req_id";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_POSITIVE = "positive_text";
    public static final String EXTRA_NEGATIVE = "negative_text";
    public static final String EXTRA_CONFLICT = "conflict_type";
    public static final String EXTRA_ACCEPTED = "accepted";

    private static final int TYPE_SYSTEM_ERROR = 2010;
    private static final int TYPE_SYSTEM_DIALOG = 2008;
    private static final int SHEET_RADIUS_DP = 26;
    /** 对齐 SendPanel（81dp）的高半径实时高斯模糊，呈现 iOS 弹窗级奶油磨砂质感 */
    private static final int SHEET_BLUR_DP = 84;
    private static final int BUTTON_RADIUS_DP = 16;

    private static volatile boolean receiverRegistered;
    private static volatile Dialog activeDialog;

    private CoexDialogHook() {}

    public static void install(XposedModule module, ClassLoader loader) {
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
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (ACTION_START_HOTSPOT.equals(action)) {
                        new Handler(Looper.getMainLooper()).post(() -> startWifiHotspot(sysCtx));
                        return;
                    }
                    if (!ACTION_SHOW.equals(action)) {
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
                    new Handler(Looper.getMainLooper()).post(() ->
                            showGlassSystemDialog(sysCtx, reqId, title, message,
                                    positive != null ? positive : "开启",
                                    negative != null ? negative : "取消",
                                    conflict != null ? conflict : "hotspot"));
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_SHOW);
            filter.addAction(ACTION_START_HOTSPOT);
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
                                              String conflictType) {
        try {
            Dialog prev = activeDialog;
            if (prev != null && prev.isShowing()) {
                prev.dismiss();
            }
        } catch (Throwable ignored) {
        }

        boolean light = (sysCtx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES;
        Scheme S = Scheme.of(light);
        float density = sysCtx.getResources().getDisplayMetrics().density;
        int radiusPx = dp(density, SHEET_RADIUS_DP);
        int sheetW = Math.min(
                (int) (sysCtx.getResources().getDisplayMetrics().widthPixels * 0.86f),
                dp(density, 360));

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

        // 外层玻璃卡片容器（PanelGlass 挂载前先用半透明兜底；挂载后替换为 ColorOS 实时高斯模糊）
        int fallbackColor = light ? 0xCCF6F7FA : 0xCC1C1D22;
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
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        card.setForeground(new GlassEdgeDrawable(radiusPx, density, light));

        LinearLayout content = new LinearLayout(sysCtx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(density, 22), dp(density, 22), dp(density, 22), dp(density, 20));
        // 内容层保持透明，避免盖死底层高斯模糊；挂载 PanelGlass 后仅叠极轻一层柔雾提对比度
        content.setBackground(null);

        int titleColor = light ? 0xFF141518 : 0xFFF6F7FA;
        int bodyColor = light ? 0xFF3A3C44 : 0xFFD8DAE2;

        TextView titleView = new TextView(sysCtx);
        titleView.setText(title);
        titleView.setTextColor(titleColor);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        content.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView msgView = new TextView(sysCtx);
        msgView.setText(message);
        msgView.setTextColor(bodyColor);
        msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        msgView.setLineSpacing(dp(density, 3), 1.0f);
        msgView.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = dp(density, 10);
        content.addView(msgView, msgLp);

        // 底部左右双按钮（参照应用浮窗按钮样式）
        LinearLayout btnRow = new LinearLayout(sysCtx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(density, 20);

        int cancelFill = light ? 0xE6E5E7EE : 0xD6343640;
        int cancelText = light ? 0xFF1A1B20 : 0xFFF2F3F7;
        TextView cancelBtn = buildPillButton(sysCtx, density, negativeText,
                cancelFill, cancelText, S.ripple);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, dp(density, 46), 1f);
        leftLp.rightMargin = dp(density, 6);
        cancelBtn.setOnClickListener(v -> {
            if (!responded[0]) {
                responded[0] = true;
                sendResult(sysCtx, reqId, conflictType, false);
            }
            dialog.dismiss();
        });
        btnRow.addView(cancelBtn, leftLp);

        TextView okBtn = buildPillButton(sysCtx, density, positiveText,
                (S.accent & 0x00FFFFFF) | 0xF2000000,
                Color.WHITE, 0x33FFFFFF);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, dp(density, 46), 1f);
        rightLp.leftMargin = dp(density, 6);
        okBtn.setOnClickListener(v -> {
            if (!responded[0]) {
                responded[0] = true;
                sendResult(sysCtx, reqId, conflictType, true);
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
                // 浅色保持低暗角（0.24f）避免把背景高斯模糊压灰发闷，对齐 iOS 弹窗通透感
                lp.dimAmount = light ? 0.24f : 0.42f;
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
        // 挂载与浮窗一致的实时毛玻璃材质（必须在 show/attach 之后取 ViewRootImpl）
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
            boolean material = glass.applyMaterial(light, false);
            boolean round = glass.corners(radiusPx, radiusPx);
            int blurPx = dp(density, SHEET_BLUR_DP);
            boolean blur = glass.radius(blurPx);
            card.setBackground(glass.drawable());
            card.setForeground(new GlassEdgeDrawable(radiusPx, density, light));
            // 原生 OplusBlurParam 已含混色与实时高斯模糊：只叠极轻柔雾（约 18%~20%）保字色清晰，绝不盖死背景光晕
            GradientDrawable frostTint = new GradientDrawable();
            frostTint.setCornerRadius(radiusPx);
            frostTint.setColor(material
                    ? (light ? 0x33F8F9FC : 0x2E181A20)
                    : (light ? 0x7AF6F7FA : 0x7A1C1D22));
            content.setBackground(frostTint);
            card.invalidateOutline();
            card.invalidate();
            Log.i(TAG, "coex-dialog| glass=" + glass.source()
                    + " material=" + material
                    + " blurPx=" + blurPx + (blur ? "" : "(rejected)")
                    + " round=" + round);
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| 毛玻璃降级为半透明圆角卡片：" + t);
        }
    }

    /**
     * 仅绘制上下两条超细渐隐圆角高光描边，左右两侧无高光。
     */
    private static final class GlassEdgeDrawable extends Drawable {
        private final float radius;
        private final float strokeW;
        private final boolean light;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        GlassEdgeDrawable(int radiusPx, float density, boolean light) {
            this.radius = radiusPx;
            this.strokeW = Math.max(1f, 0.65f * density);
            this.light = light;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokeW);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            int w = b.width();
            int h = b.height();
            if (w <= 0 || h <= 0) {
                return;
            }
            float half = strokeW * 0.5f;
            rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            float r = Math.max(0f, radius - half);
            float clipH = Math.min(h * 0.45f, radius + strokeW);

            // 顶部细高光：中间亮，向左右圆角平滑淡化至透明（左右竖边无高光）
            int topPeak = light ? 0x7AFFFFFF : 0x3DFFFFFF;
            paint.setShader(new LinearGradient(
                    b.left, 0f, b.right, 0f,
                    new int[]{0x00FFFFFF, topPeak, topPeak, 0x00FFFFFF},
                    new float[]{0.02f, 0.18f, 0.82f, 0.98f},
                    Shader.TileMode.CLAMP));
            canvas.save();
            canvas.clipRect(b.left, b.top, b.right, b.top + clipH);
            canvas.drawRoundRect(rect, r, r, paint);
            canvas.restore();

            // 底部极细微高光：同样向左右圆角渐隐
            int botPeak = light ? 0x3DFFFFFF : 0x20FFFFFF;
            paint.setShader(new LinearGradient(
                    b.left, 0f, b.right, 0f,
                    new int[]{0x00FFFFFF, botPeak, botPeak, 0x00FFFFFF},
                    new float[]{0.04f, 0.22f, 0.78f, 0.96f},
                    Shader.TileMode.CLAMP));
            canvas.save();
            canvas.clipRect(b.left, b.bottom - clipH, b.right, b.bottom);
            canvas.drawRoundRect(rect, r, r, paint);
            canvas.restore();
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static TextView buildPillButton(Context ctx, float density, String label,
                                            int fillColor, int textColor, int rippleColor) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setGravity(Gravity.CENTER);
        tv.setClickable(true);
        tv.setFocusable(true);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(density, BUTTON_RADIUS_DP));
        shape.setColor(fillColor);
        tv.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), shape, null));
        return tv;
    }

    private static int dp(float density, int v) {
        return Math.round(v * density);
    }

    private static void startWifiHotspot(Context sysCtx) {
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
        Intent res = new Intent(ACTION_RESULT);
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
