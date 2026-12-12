package com.oshare.airdrop.hook;

import com.oshare.airdrop.ui.PanelGlass;

import android.app.Application;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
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
    /** 对齐 ColorOS 17 系统弹窗（coui_round_corner_xxxl_radius_normal_16_1 = 34dp，超椭圆权重 3.0） */
    private static final int SHEET_RADIUS_DP = 34;
    /** 对齐 ColorOS 17 系统弹窗实时高斯模糊半径（coui_dialog_blur_radius = 200px @ 640dpi = 50dp） */
    private static final int SHEET_BLUR_DP = 50;
    /** 对齐 ColorOS 17 系统弹窗按钮高度与全胶囊圆角（coui_alert_dialog_button_height = 44dp） */
    private static final int BUTTON_HEIGHT_DP = 44;
    private static final float SMOOTH_CORNER_WEIGHT = 3.0f;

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
        float density = sysCtx.getResources().getDisplayMetrics().density;
        int radiusPx = dp(density, SHEET_RADIUS_DP);
        int sheetW = Math.min(
                (int) (sysCtx.getResources().getDisplayMetrics().widthPixels * 0.88f),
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
                setSmoothOutline(outline, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        card.setForeground(new SystemDialogEdgeDrawable(radiusPx, density, light));

        LinearLayout content = new LinearLayout(sysCtx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(density, 22), dp(density, 24), dp(density, 22), dp(density, 20));
        // 对齐 ColorOS 17 coui_dialog_list_background_color_above_blur = @android:color/transparent
        content.setBackground(null);

        // 对齐 ColorOS 17 COUIAlertDialog 字体色：标题 couiColorLabelPrimary (#E6000000/#E6FFFFFF)，正文 couiColorLabelSecondary (#8A000000/#8AFFFFFF)
        int titleColor = light ? 0xE6000000 : 0xE6FFFFFF;
        int bodyColor = light ? 0x8A000000 : 0x8AFFFFFF;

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

        // 底部左右双全胶囊按钮（材质与圆角对齐 ColorOS 17 COUIButton）
        LinearLayout btnRow = new LinearLayout(sysCtx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(density, 22);

        // 左侧「取消」按钮：完全采用系统弹窗 SECONDARY 按钮材质与颜色（浅色 #CCFFFFFF / 深色 #33FFFFFF）
        int cancelFill = light ? 0xCCFFFFFF : 0x33FFFFFF;
        int cancelText = light ? 0xE6000000 : 0xE6FFFFFF;
        int cancelRipple = light ? 0x14000000 : 0x22FFFFFF;
        TextView cancelBtn = buildCapsuleButton(sysCtx, density, light, negativeText,
                cancelFill, cancelText, cancelRipple);
        int btnH = dp(density, BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        leftLp.rightMargin = dp(density, 6);
        cancelBtn.setOnClickListener(v -> {
            if (!responded[0]) {
                responded[0] = true;
                sendResult(sysCtx, reqId, conflictType, false);
            }
            dialog.dismiss();
        });
        btnRow.addView(cancelBtn, leftLp);

        // 右侧主操作按钮：同款系统胶囊材质与圆角，改为柔和淡天空蓝
        int okFill = light ? 0xE064BCFF : 0xD958B4FA;
        TextView okBtn = buildCapsuleButton(sysCtx, density, light, positiveText,
                okFill, Color.WHITE, 0x2EFFFFFF);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, btnH, 1f);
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
            boolean material = glass.applySystemDialogMaterial(light);
            boolean round = glass.corners(radiusPx, radiusPx);
            int blurPx = dp(density, SHEET_BLUR_DP);
            boolean blur = glass.radius(blurPx);
            card.setBackground(glass.drawable());
            card.setForeground(new SystemDialogEdgeDrawable(radiusPx, density, light));
            // ColorOS 17 原生 OplusBlurParam 已含完整 blend/mix 材质，上层内容保持全透明；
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
                    + " sysDialogMaterial=" + material
                    + " blurPx=" + blurPx + (blur ? "" : "(rejected)")
                    + " round=" + round);
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| 毛玻璃降级为半透明圆角卡片：" + t);
        }
    }

    /** 使用 ColorOS 原生 {@code OplusOutline.setSmoothRoundRect} 裁剪超椭圆，不可用时回退标准圆角。 */
    private static void setSmoothOutline(Outline outline, int w, int h, float radiusPx) {
        try {
            Class<?> cls = Class.forName("com.oplus.graphics.OplusOutline");
            Object oplusOutline = cls.getConstructor(Outline.class).newInstance(outline);
            cls.getMethod("setSmoothRoundRect",
                            int.class, int.class, int.class, int.class, float.class, float.class)
                    .invoke(oplusOutline, 0, 0, w, h, radiusPx, SMOOTH_CORNER_WEIGHT);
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
     * 构造 ColorOS 17 系统弹窗同款全胶囊按钮：
     * 全胶囊圆角 + 原生 {@code OplusMaterialUtil.setEdgeParams / setShadowParams} 边光与内阴影。
     */
    private static TextView buildCapsuleButton(Context ctx, float density, boolean light, String label,
                                               int fillColor, int textColor, int rippleColor) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setGravity(Gravity.CENTER);
        tv.setClickable(true);
        tv.setFocusable(true);
        int pillRadius = dp(density, BUTTON_HEIGHT_DP / 2);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(pillRadius);
        shape.setColor(fillColor);
        tv.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), shape, null));
        tv.setClipToOutline(true);
        tv.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = view.getHeight() * 0.5f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r > 0f ? r : pillRadius);
            }
        });
        applyNativeCapsuleMaterial(tv, density, light);
        return tv;
    }

    /**
     * 套用反编译自 {@code COUIMaterialStrokeEffect.TYPE_CONTENT_CAPSULE_2} 的 ColorOS 17 原生按钮材质：
     * {@code strokeType=1, edgeWidth=2.8dp, edgeAlpha=0.5f, edgeAngle=0.0f, shadowFadeIn=0.1f(浅)/0.05f(深), shadowFadeOut=1.0f, shadowFadeScale=1.0f}。
     */
    private static void applyNativeCapsuleMaterial(View view, float density, boolean light) {
        try {
            Class<?> utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil");
            Class<?> edgeCls = Class.forName("com.oplus.view.material.OplusMaterialEdgeParams");
            Class<?> shadowCls = Class.forName("com.oplus.view.material.OplusMaterialShadowParams");
            Object edge = edgeCls.getConstructor(int.class, float.class, float.class, float.class)
                    .newInstance(1, 2.8f * density, 0.5f, 0.0f);
            Object shadow = shadowCls.getConstructor(int.class, float.class, float.class, float.class)
                    .newInstance(1, 1.0f, light ? 0.1f : 0.05f, 1.0f);
            utilCls.getMethod("setEdgeParams", View.class, edgeCls).invoke(null, view, edge);
            utilCls.getMethod("setShadowParams", View.class, shadowCls).invoke(null, view, shadow);
        } catch (Throwable t) {
            Log.i(TAG, "coex-dialog| OplusMaterialUtil 胶囊边光不可用，保持纯圆角按钮：" + t);
        }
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
