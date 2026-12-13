package com.oshare.airdrop.hook;

import com.oshare.airdrop.L10n;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 运行在 {@code com.android.systemui} 进程内的控制中心磁贴适配钩子。
 *
 * <p>1. 副标题渲染：开启时在 2×1 / 2×2 磁贴副标题位显示「所有人」，关闭时不显示副标题。
 * <p>2. 长按 / 二级展开面板：仿一加互传（OShare）原生 {@code layout_oshare_inline_view} 样式，
 * 钩住 {@code CustomTileEx} 与 {@code CustomTileDetailAdapter}，让「隔空投送」磁贴支持长按与
 * 二级展开，展示「所有人（10分钟）」与「接收关闭」两个单选项，实时倒计时「mm : ss 后将关闭接收」，
 * 底部原生「更多设置」按钮直接跳转应用首页。
 */
public final class TileUiHook {

    private static final String TAG = "OPAirDrop";
    private static final String PKG = "com.oshare.airdrop";
    private static final String TARGET_SPEC = "custom(com.oshare.airdrop/.AirdropTile)";
    private static final String ACTION_SET_MODE = "com.oshare.airdrop.ACTION_SET_RECEIVE_MODE";
    private static final String RECEIVER_CLASS = "com.oshare.airdrop.ReceiveModeReceiver";
    private static final String MAIN_ACTIVITY_CLASS = "com.oshare.airdrop.MainActivity";

    private static final String HANDLER_CLASS =
            "com.oplus.systemui.plugins.qs.customize.view.tile.OplusQSHighlightTileViewLabelTextHandler";
    private static final String CUSTOM_TILE_EX_CLASS =
            "com.oplus.systemui.qs.tileex.CustomTileEx";
    private static final String DETAIL_ADAPTER_CLASS =
            "com.oplus.systemui.qs.tileex.CustomTileEx$CustomTileDetailAdapter";
    private static final String QS_TILE_IMPL_CLASS =
            "com.android.systemui.qs.tileimpl.QSTileImpl";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 从最新一次 QSTile.State 同步的接收状态，供展开面板即时展示。 */
    private static volatile boolean cachedOn = false;
    private static volatile long cachedUntilMs = 0L;
    private static volatile WeakReference<DetailPanel> activePanel = new WeakReference<>(null);

    private TileUiHook() {}

    public static void install(XposedModule module, ClassLoader loader) {
        installSubtitleHook(module, loader);
        installExpandablePanelHooks(module, loader);
    }

    private static void installSubtitleHook(XposedModule module, ClassLoader loader) {
        Class<?> handlerCls;
        try {
            handlerCls = Class.forName(HANDLER_CLASS, false, loader);
        } catch (ClassNotFoundException ignored) {
            return;
        }

        Method target = null;
        for (Method m : handlerCls.getDeclaredMethods()) {
            if (m.getName().startsWith("handleSpecialCases") && m.getParameterTypes().length == 3) {
                target = m;
                break;
            }
        }
        if (target == null) {
            module.log(Log.WARN, TAG, "未找到 OplusQSHighlightTileViewLabelTextHandler.handleSpecialCases*");
            return;
        }

        Class<?> stateCls = target.getParameterTypes()[2];
        Field specField = findField(stateCls, "spec");
        Field secondaryField = findField(stateCls, "secondaryLabel");
        Field labelDescField = findField(stateCls, "labelDesc");
        if (specField == null || secondaryField == null || labelDescField == null) {
            module.log(Log.WARN, TAG, "QSTile.State 缺少 spec/secondaryLabel/labelDesc 字段，跳过磁贴副标题钩子");
            return;
        }

        module.hook(target)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .setId("opairdrop-tile-subtitle")
                .intercept(chain -> {
                    Object state = chain.getArg(2);
                    if (state != null && TARGET_SPEC.equals(specField.get(state))) {
                        CharSequence secondary = (CharSequence) secondaryField.get(state);
                        if (!TextUtils.isEmpty(secondary)) {
                            labelDescField.set(state, secondary);
                            return secondary;
                        }
                        labelDescField.set(state, null);
                        return null;
                    }
                    return chain.proceed();
                });

        module.log(Log.INFO, TAG, "已钩住控制中心磁贴副标题渲染：" + target.getName());
    }

    private static void installExpandablePanelHooks(XposedModule module, ClassLoader loader) {
        Class<?> customTileExCls;
        Class<?> adapterCls;
        try {
            customTileExCls = Class.forName(CUSTOM_TILE_EX_CLASS, false, loader);
            adapterCls = Class.forName(DETAIL_ADAPTER_CLASS, false, loader);
        } catch (ClassNotFoundException ignored) {
            return;
        }

        Method postUpdate = findMethod(customTileExCls, "postHandleUpdateState", 3);
        Method secondaryClick = findMethod(customTileExCls, "handleSecondaryClick", 3);
        Method getDetailAdapter = findDeclaredMethodNoArgs(customTileExCls, "getDetailAdapter");
        Method getDetailInteractor = findDeclaredMethodNoArgs(customTileExCls, "getDetailInteractor");
        Method createDetailView = findMethod(adapterCls, "createDetailView", 3);
        Method setTag = findMethod(adapterCls, "setTag", 1);
        Method setSettingsIntent = findMethod(adapterCls, "setSettingsIntent", 1);
        Field tileSpecField = findField(adapterCls, "tileSpec");
        Field outerExField = findField(adapterCls, "this$0");

        if (postUpdate == null || secondaryClick == null || createDetailView == null
                || getDetailAdapter == null || getDetailInteractor == null
                || setTag == null || setSettingsIntent == null || tileSpecField == null) {
            module.log(Log.WARN, TAG, "CustomTileEx 展开面板所需反射符号不全，跳过长按展开钩子");
            return;
        }

        Class<?> stateCls = postUpdate.getParameterTypes()[1];
        Field dualTargetField = findField(stateCls, "dualTarget");
        Field stateIntField = findField(stateCls, "state");
        Field stateDescField = findField(stateCls, "stateDescription");

        // 1) 标记「隔空投送」磁贴为 dualTarget=true，并同步最新接收状态与倒计时到期时间戳。
        module.hook(postUpdate)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .setId("opairdrop-tile-dual-target")
                .intercept(chain -> {
                    Object res = chain.proceed();
                    Object tile = chain.getArg(0);
                    Object state = chain.getArg(1);
                    if (tile != null && state != null && TARGET_SPEC.equals(getTileSpec(tile))) {
                        if (dualTargetField != null) {
                            dualTargetField.setBoolean(state, true);
                        }
                        syncStateFromTile(state, stateIntField, stateDescField);
                    }
                    return res;
                });

        // 2) 二级点击 / 长按路由到展开面板。
        module.hook(secondaryClick)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .setId("opairdrop-tile-secondary-click")
                .intercept(chain -> {
                    Object tile = chain.getArg(0);
                    if (tile == null || !TARGET_SPEC.equals(getTileSpec(tile))) {
                        return chain.proceed();
                    }
                    Object self = chain.getThisObject();
                    Object tileState = invokeNoArgs(tile, "getState");
                    if (tileState != null && stateIntField != null && stateIntField.getInt(tileState) == 0) {
                        return false;
                    }
                    if (tileState != null) {
                        syncStateFromTile(tileState, stateIntField, stateDescField);
                    }
                    Object interactor = getDetailInteractor.invoke(self);
                    if (interactor == null) {
                        return false;
                    }
                    Object showing = invokeNoArgs(interactor, "isShowing");
                    if (Boolean.TRUE.equals(showing)) {
                        return true;
                    }
                    Object adapter = getDetailAdapter.invoke(self);
                    if (adapter == null) {
                        return false;
                    }
                    setTag.invoke(adapter, TARGET_SPEC);
                    setSettingsIntent.invoke(adapter, buildMoreSettingsIntent());

                    View expandableView = extractExpandableView(chain.getArg(1));
                    Method showMethod = findMethod(interactor.getClass(), "show", 1);
                    if (showMethod != null) {
                        showMethod.invoke(interactor, expandableView);
                        return true;
                    }
                    return chain.proceed();
                });

        // 3) 拦截 CustomTileDetailAdapter.createDetailView，返回仿一加互传样式的原生详情面板。
        module.hook(createDetailView)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .setId("opairdrop-tile-detail-view")
                .intercept(chain -> {
                    Object self = chain.getThisObject();
                    Object spec = tileSpecField.get(self);
                    if (!TARGET_SPEC.equals(spec)) {
                        return chain.proceed();
                    }
                    Context ctx = (Context) chain.getArg(0);
                    boolean isDark = resolveDarkTheme(ctx, self, outerExField, getDetailInteractor);
                    DetailPanel panel = new DetailPanel(ctx, isDark);
                    activePanel = new WeakReference<>(panel);
                    return panel.root;
                });

        // 4) 兜底：若磁贴在 1×1 或 2×1 上长按走 QSTileImpl.handleLongClick(Expandable)，转交 secondaryClick 展开面板。
        installLongClickFallback(module, loader);

        module.log(Log.INFO, TAG, "已钩住控制中心磁贴长按展开面板（CustomTileEx + DetailAdapter）");
    }

    private static void installLongClickFallback(XposedModule module, ClassLoader loader) {
        try {
            Class<?> qsTileImplCls = Class.forName(QS_TILE_IMPL_CLASS, false, loader);
            Method handleLongClick = findMethod(qsTileImplCls, "handleLongClick", 1);
            Method secondaryClickCall = findMethod(qsTileImplCls, "secondaryClick", 1);
            if (handleLongClick == null || secondaryClickCall == null) {
                return;
            }
            module.hook(handleLongClick)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-tile-long-click")
                    .intercept(chain -> {
                        Object tile = chain.getThisObject();
                        if (tile != null && TARGET_SPEC.equals(getTileSpec(tile))) {
                            secondaryClickCall.invoke(tile, chain.getArg(0));
                            return null;
                        }
                        return chain.proceed();
                    });
            module.log(Log.INFO, TAG, "已钩住 QSTileImpl.handleLongClick -> 展开隔空投送面板");
        } catch (Throwable ignored) {
        }
    }

    private static void syncStateFromTile(Object state, Field stateIntField, Field stateDescField) {
        try {
            boolean on = stateIntField != null && stateIntField.getInt(state) == 2;
            long until = cachedUntilMs;
            if (stateDescField != null) {
                Object descObj = stateDescField.get(state);
                if (descObj instanceof CharSequence) {
                    String desc = descObj.toString();
                    if (desc.startsWith("EVERYONE_10M:")) {
                        on = true;
                        until = parseLongSafe(desc.substring("EVERYONE_10M:".length()), 0L);
                    } else if (desc.startsWith("OFF:")) {
                        on = false;
                        until = 0L;
                    }
                }
            }
            cachedOn = on;
            cachedUntilMs = on ? until : 0L;
            DetailPanel panel = activePanel.get();
            if (panel != null) {
                MAIN.post(panel::syncFromCache);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Intent buildMoreSettingsIntent() {
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(PKG, MAIN_ACTIVITY_CLASS));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return intent;
    }

    private static void dispatchMode(Context context, String mode) {
        try {
            Intent intent = new Intent(ACTION_SET_MODE);
            intent.setComponent(new ComponentName(PKG, RECEIVER_CLASS));
            intent.putExtra("mode", mode);
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "发送接收模式切换广播失败：" + t);
        }
    }

    private static boolean resolveDarkTheme(
            Context ctx, Object adapter, Field outerExField, Method getDetailInteractor) {
        try {
            if (outerExField != null) {
                Object ex = outerExField.get(adapter);
                if (ex != null) {
                    Object interactor = getDetailInteractor.invoke(ex);
                    Object dark = invokeNoArgs(interactor, "isDarkTheme");
                    if (dark instanceof Boolean) {
                        return (Boolean) dark;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        int night = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES;
    }

    private static View extractExpandableView(Object msgObj) {
        try {
            if (!(msgObj instanceof Message)) {
                return null;
            }
            Object payload = ((Message) msgObj).obj;
            Object expandable = payload instanceof WeakReference ? ((WeakReference<?>) payload).get() : payload;
            if (expandable == null) {
                return null;
            }
            Object view = invokeNoArgs(expandable, "getView");
            return view instanceof View ? (View) view : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 仿一加互传 {@code layout_oshare_inline_view} 构造的隔空投送展开面板。
     */
    private static final class DetailPanel {
        final LinearLayout root;
        private final Context context;
        private final TextView everyoneSub;
        private final RadioCircleView everyoneRadio;
        private final RadioCircleView offRadio;
        private boolean attached;

        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!attached) {
                    return;
                }
                render();
                scheduleNextTick();
            }
        };

        DetailPanel(Context ctx, boolean isDark) {
            this.context = ctx.getApplicationContext();

            // 控制中心在浅色/深色模式下展开面板均使用深色磨砂底，完全对齐 OShare (coui dark) 配色。
            int primaryText = 0xE6FFFFFF;
            int secondaryText = 0x8AFFFFFF;
            int dividerColor = 0x33FFFFFF;
            int rippleColor = 0x20FFFFFF;
            int radioRingColor = 0x4DFFFFFF;
            int accentBlue = 0xFF1A8CFF;

            root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setLayoutParams(new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setPadding(0, 0, 0, dp(ctx, 10));

            // Header（对齐 OShare layout_oshare_inline_view：高 66dp，paddingTop 11dp，左右 20dp）
            LinearLayout header = new LinearLayout(ctx);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(dp(ctx, 20), dp(ctx, 11), dp(ctx, 20), 0);
            Locale loc = ctx.getResources().getConfiguration().getLocales().get(0);
            TextView titleView = new TextView(ctx);
            titleView.setText(L10n.tr(loc, "隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop"));
            titleView.setTextColor(primaryText);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
            titleView.setSingleLine(true);
            titleView.setIncludeFontPadding(false);
            titleView.setTypeface(resolveOplusMedium());
            header.addView(titleView);
            root.addView(header, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 66)));

            // Row 1: 所有人（10分钟）
            everyoneRadio = new RadioCircleView(ctx, accentBlue, radioRingColor);
            TextView[] subHolder = new TextView[1];
            LinearLayout row1 = buildOptionRow(
                    ctx,
                    L10n.tr(loc, "所有人（10分钟）", "所有人（10分鐘）", "Everyone for 10 Minutes", "すべての人（10分間）", "모든 사람(10분 동안)"),
                    L10n.tr(loc, "可被附近 Apple 设备发现", "可被附近 Apple 裝置發現", "Discoverable by nearby Apple devices", "近くの Apple デバイスから検出可能", "근처 Apple 기기에서 검색 가능"),
                    primaryText, secondaryText, rippleColor, everyoneRadio, subHolder);
            everyoneSub = subHolder[0];
            everyoneSub.setFontFeatureSettings("tnum");
            row1.setOnClickListener(v -> {
                cachedOn = true;
                cachedUntilMs = System.currentTimeMillis() + 10L * 60_000L;
                dispatchMode(context, "EVERYONE_10M");
                render();
                scheduleNextTick();
            });
            root.addView(row1);

            // Divider（对齐 OShare：0.33dp / min 1px，左右 16.5dp 缩进）
            View divider = new View(ctx);
            divider.setBackgroundColor(dividerColor);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 0.33f)));
            divLp.leftMargin = dp(ctx, 16.5f);
            divLp.rightMargin = dp(ctx, 16.5f);
            root.addView(divider, divLp);

            // Row 2: 接收关闭
            offRadio = new RadioCircleView(ctx, accentBlue, radioRingColor);
            LinearLayout row2 = buildOptionRow(
                    ctx,
                    L10n.tr(loc, "接收关闭", "關閉接收", "Receiving Off", "受信しない", "수신 끔"),
                    L10n.tr(loc, "不可被 Apple 设备发现", "無法被 Apple 裝置發現", "Not discoverable by Apple devices", "Apple デバイスから検出されません", "Apple 기기에서 검색되지 않음"),
                    primaryText, secondaryText, rippleColor, offRadio, null);
            row2.setOnClickListener(v -> {
                cachedOn = false;
                cachedUntilMs = 0L;
                dispatchMode(context, "OFF");
                render();
                MAIN.removeCallbacks(tick);
            });
            root.addView(row2);

            render();

            root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    attached = true;
                    render();
                    scheduleNextTick();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    attached = false;
                    MAIN.removeCallbacks(tick);
                }
            });
        }

        void syncFromCache() {
            render();
            if (attached) {
                scheduleNextTick();
            }
        }

        private void render() {
            Locale loc = context.getResources().getConfiguration().getLocales().get(0);
            String discoverable = L10n.tr(
                    loc,
                    "可被附近 Apple 设备发现",
                    "可被附近 Apple 裝置發現",
                    "Discoverable by nearby Apple devices",
                    "近くの Apple デバイスから検出可能",
                    "근처 Apple 기기에서 검색 가능");
            boolean on = cachedOn;
            everyoneRadio.setChecked(on);
            offRadio.setChecked(!on);
            if (!on) {
                everyoneSub.setText(discoverable);
                return;
            }
            long until = cachedUntilMs;
            if (until <= 0L) {
                everyoneSub.setText(discoverable);
                return;
            }
            long left = until - System.currentTimeMillis();
            if (left > 0L) {
                long totalSecs = (left + 999L) / 1000L;
                String mmss = String.format(Locale.US, "%02d : %02d", totalSecs / 60L, totalSecs % 60L);
                everyoneSub.setText(String.format(
                        Locale.US,
                        L10n.tr(
                                loc,
                                "%s 后将关闭接收",
                                "%s 後將關閉接收",
                                "Turning off in %s",
                                "%s 後に受信をオフにします",
                                "%s 후 수신 꺼짐"),
                        mmss));
            } else {
                everyoneSub.setText(String.format(
                        Locale.US,
                        L10n.tr(
                                loc,
                                "%s 后将关闭接收",
                                "%s 後將關閉接收",
                                "Turning off in %s",
                                "%s 後に受信をオフにします",
                                "%s 후 수신 꺼짐"),
                        "00 : 00"));
            }
        }

        private void scheduleNextTick() {
            MAIN.removeCallbacks(tick);
            if (!attached || !cachedOn || cachedUntilMs <= 0L) {
                return;
            }
            long left = cachedUntilMs - System.currentTimeMillis();
            if (left <= 0L) {
                return;
            }
            long rem = left % 1000L;
            long delay = (rem == 0L ? 1000L : rem) + 25L;
            MAIN.postDelayed(tick, delay);
        }

        private static LinearLayout buildOptionRow(
                Context ctx,
                String title,
                String subtitle,
                int primaryText,
                int secondaryText,
                int rippleColor,
                RadioCircleView radio,
                TextView[] subOut) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(ctx, 20), dp(ctx, 11), dp(ctx, 20), dp(ctx, 11));
            row.setMinimumHeight(dp(ctx, 64));
            row.setClickable(true);
            row.setFocusable(true);
            row.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(rippleColor),
                    new ColorDrawable(Color.TRANSPARENT),
                    new ColorDrawable(Color.WHITE)));

            LinearLayout textCol = new LinearLayout(ctx);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView titleTv = new TextView(ctx);
            titleTv.setText(title);
            titleTv.setTextColor(primaryText);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            titleTv.setSingleLine(true);
            titleTv.setIncludeFontPadding(false);
            titleTv.setTypeface(resolveOplusRegular());
            textCol.addView(titleTv);

            TextView subTv = new TextView(ctx);
            subTv.setText(subtitle);
            subTv.setTextColor(secondaryText);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            subTv.setSingleLine(true);
            subTv.setIncludeFontPadding(false);
            subTv.setTypeface(resolveOplusRegular());
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(ctx, 3.3f);
            textCol.addView(subTv, subLp);

            if (subOut != null && subOut.length > 0) {
                subOut[0] = subTv;
            }

            row.addView(textCol, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout.LayoutParams radioLp = new LinearLayout.LayoutParams(
                    dp(ctx, 24), dp(ctx, 24));
            radioLp.setMarginStart(dp(ctx, 16));
            row.addView(radio, radioLp);
            return row;
        }
    }

    /** ColorOS 原生单选指示器（1:1 对齐 OShare coui_btn_radio_on / coui_btn_radio_off 24dp 矢量规格）。 */
    private static final class RadioCircleView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int accentColor;
        private final int ringColor;
        private boolean checked;

        RadioCircleView(Context context, int accentColor, int ringColor) {
            super(context);
            this.accentColor = accentColor;
            this.ringColor = ringColor;
        }

        void setChecked(boolean checked) {
            if (this.checked != checked) {
                this.checked = checked;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            float scale = Math.min(w, h) / 24f;
            if (checked) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(accentColor);
                canvas.drawCircle(cx, cy, 10.0f * scale, paint);
                paint.setColor(Color.WHITE);
                canvas.drawCircle(cx, cy, 6.0f * scale, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.3f * scale);
                paint.setColor(ringColor);
                canvas.drawCircle(cx, cy, 9.2f * scale, paint);
            }
        }
    }

    private static Typeface resolveOplusRegular() {
        try {
            return Typeface.create("OPlusSans 3.0", Typeface.NORMAL);
        } catch (Throwable ignored) {
            return Typeface.DEFAULT;
        }
    }

    private static Typeface resolveOplusMedium() {
        try {
            Typeface base = Typeface.create("OPlusSans 3.0", Typeface.NORMAL);
            if (Build.VERSION.SDK_INT >= 28) {
                return Typeface.create(base, 500, false);
            }
            return base;
        } catch (Throwable ignored) {
            return Typeface.DEFAULT_BOLD;
        }
    }

    private static int dp(Context ctx, float value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }

    private static String getTileSpec(Object tile) {
        Object res = invokeNoArgs(tile, "getTileSpec");
        return res instanceof String ? (String) res : null;
    }

    private static Object invokeNoArgs(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Method m = findMethod(target.getClass(), name, 0);
            return m != null ? m.invoke(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findDeclaredMethodNoArgs(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, int paramCount) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Method m : cur.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == paramCount) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static long parseLongSafe(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
