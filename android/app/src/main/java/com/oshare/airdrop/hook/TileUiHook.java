package com.oshare.airdrop.hook;

import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.TextSwitcher;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 运行在 {@code com.android.systemui} 进程内的控制中心磁贴副标题适配钩子。
 *
 * <p>ColorOS 17 控制中心的 2×1 / 2×2 卡片渲染副标题时，不直接读取标准 Android
 * {@code Tile.setSubtitle()}（{@code QSTile.State.secondaryLabel}），而是通过
 * {@code OplusQSHighlightTileViewLabelTextHandler.handleSpecialCases*(Context, CharSequence, State)}
 * 白名单决定是否把 {@code secondaryLabel} 映射到 {@code labelDesc}；不在白名单内的第三方磁贴
 * 一律返回 {@code null}，由系统兜底显示「开 / 关」或留空。
 *
 * <p>此外，2×1 / 2×2 磁贴的 {@code updateLabelDescText*} 每次文本变化都会走
 * {@code TextSwitcher.setText()} 触发整串淡入淡出切换动画；对每秒跳动的 {@code mm:ss}
 * 倒计时改用 {@code setCurrentText()} 原地刷新并启用等宽数字（{@code tnum}），避免整串闪烁。
 */
public final class TileUiHook {

    private static final String TAG = "OPAirDrop";
    private static final String TARGET_SPEC = "custom(com.oshare.airdrop/.AirdropTile)";
    private static final String HANDLER_CLASS =
            "com.oplus.systemui.plugins.qs.customize.view.tile.OplusQSHighlightTileViewLabelTextHandler";
    private static final String[] TILE_VIEW_CLASSES = {
            "com.oplus.systemui.plugins.qs.customize.view.tile.OplusQSResizeableTileViewTwoXOne",
            "com.oplus.systemui.plugins.qs.customize.view.tile.OplusQSResizeableTileViewTwoXTwo",
    };

    private TileUiHook() {}

    public static void install(XposedModule module, ClassLoader loader) {
        Class<?> handlerCls;
        try {
            handlerCls = Class.forName(HANDLER_CLASS, false, loader);
        } catch (ClassNotFoundException ignored) {
            // 非 ColorOS 17 / 无分离控制中心样式时静默跳过。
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
        Field stateField = findField(stateCls, "state");
        Field secondaryField = findField(stateCls, "secondaryLabel");
        Field labelDescField = findField(stateCls, "labelDesc");
        if (specField == null || stateField == null || secondaryField == null || labelDescField == null) {
            module.log(Log.WARN, TAG, "QSTile.State 缺少 spec/state/secondaryLabel/labelDesc 字段，跳过磁贴副标题钩子");
            return;
        }

        module.hook(target)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .setId("opairdrop-tile-subtitle")
                .intercept(chain -> {
                    Object state = chain.getArg(2);
                    if (state != null) {
                        Object spec = specField.get(state);
                        if (TARGET_SPEC.equals(spec)) {
                            CharSequence secondary = (CharSequence) secondaryField.get(state);
                            if (secondary != null && secondary.length() > 0) {
                                labelDescField.set(state, secondary);
                                return secondary;
                            }
                        }
                    }
                    return chain.proceed();
                });

        module.log(Log.INFO, TAG, "已钩住控制中心磁贴副标题渲染：" + target.getName());

        installInPlaceTickHook(module, loader, stateCls, specField, stateField, secondaryField, labelDescField);
    }

    private static void installInPlaceTickHook(
            XposedModule module,
            ClassLoader loader,
            Class<?> stateCls,
            Field specField,
            Field stateField,
            Field secondaryField,
            Field labelDescField) {
        for (String clsName : TILE_VIEW_CLASSES) {
            Class<?> viewCls;
            try {
                viewCls = Class.forName(clsName, false, loader);
            } catch (ClassNotFoundException ignored) {
                continue;
            }
            Field labelDescViewField = findField(viewCls, "labelDesc");
            if (labelDescViewField == null) continue;

            Method updateMethod = null;
            for (Method m : viewCls.getDeclaredMethods()) {
                if (m.getName().startsWith("updateLabelDescText")
                        && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0].isAssignableFrom(stateCls)) {
                    updateMethod = m;
                    break;
                }
            }
            if (updateMethod == null) continue;

            String simple = viewCls.getSimpleName();
            module.hook(updateMethod)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-tile-inplace-" + simple)
                    .intercept(chain -> {
                        Object tileView = chain.getThisObject();
                        Object state = chain.getArg(0);
                        if (tileView != null && state != null
                                && TARGET_SPEC.equals(specField.get(state))
                                && stateField.getInt(state) == 2) {
                            CharSequence secondary = (CharSequence) secondaryField.get(state);
                            if (isCountdownText(secondary)) {
                                Object rawSwitcher = labelDescViewField.get(tileView);
                                if (rawSwitcher instanceof TextSwitcher) {
                                    TextSwitcher switcher = (TextSwitcher) rawSwitcher;
                                    applyTabularFigures(switcher);
                                    View currentView = switcher.getCurrentView();
                                    if (currentView instanceof TextView
                                            && currentView.getVisibility() == View.VISIBLE
                                            && isCountdownText(((TextView) currentView).getText())) {
                                        labelDescField.set(state, secondary);
                                        if (!TextUtils.equals(((TextView) currentView).getText(), secondary)) {
                                            // 倒计时跳秒时原地更新当前 TextView，不触发 TextSwitcher 整串切换动画。
                                            switcher.setCurrentText(secondary);
                                        }
                                        return null;
                                    }
                                }
                            }
                        }
                        return chain.proceed();
                    });

            module.log(Log.INFO, TAG, "已钩住磁贴倒计时原地刷新：" + simple + "." + updateMethod.getName());
        }
    }

    private static void applyTabularFigures(TextSwitcher switcher) {
        int count = switcher.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = switcher.getChildAt(i);
            if (child instanceof TextView) {
                TextView tv = (TextView) child;
                if (!"tnum".equals(tv.getFontFeatureSettings())) {
                    tv.setFontFeatureSettings("tnum");
                }
            }
        }
    }

    private static boolean isCountdownText(CharSequence cs) {
        if (cs == null || cs.length() != 5 || cs.charAt(2) != ':') return false;
        return isAsciiDigit(cs.charAt(0))
                && isAsciiDigit(cs.charAt(1))
                && isAsciiDigit(cs.charAt(3))
                && isAsciiDigit(cs.charAt(4));
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }
}
