package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.GlassDialog;
import com.oshare.airdrop.ui.IconView;
import com.oshare.airdrop.ui.RealtimeBlurView;
import com.oshare.airdrop.ui.Scheme;
import com.oshare.airdrop.ui.Toggle;
import com.oshare.airdrop.ui.UiPrefs;
import com.oshare.airdrop.ui.UiStyle;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 个性化子页：颜色模式、界面风格（均为单行展开悬浮窗选择，行高与分隔线对齐首页），
 * 以及 Material 3 专属定制项（主题色、底栏模式、全局模糊、色彩风格、色彩标准）。
 */
public final class PersonalizationActivity extends Activity {

    private Chrome chrome;
    private Scheme S;
    private boolean lightMode;
    private FrameLayout rootView;
    private ScrollView pageScroll;

    public View blurRoot() {
        return pageScroll;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        App.syncLocale(this);
        buildContent(null, 0);
    }

    @Override
    protected void onDestroy() {
        if (chrome != null) {
            chrome.dismissTrackedDialogs();
        }
        super.onDestroy();
    }

    private void buildContent(Bitmap crossFadeSnapshot, int restoreScrollY) {
        lightMode = UiPrefs.isLightMode(this);
        S = Scheme.of(this, lightMode);
        UiPrefs.applySystemBars(this, S);
        chrome = new Chrome(this, S);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(S.bg);
        root.setClipChildren(false);
        rootView = root;

        LinearLayout body = chrome.pageBody();

        // 1. 外观：颜色模式 + 界面风格 + 底栏模式 + 全局模糊（所有风格均可用）
        body.addView(chrome.sectionTitle(L10n.tr(
                "外观", "外觀", "Appearance", "外観", "외관")),
                chrome.margins(8, 0));
        body.addView(appearanceCard(), chrome.margins(0, 16));

        // 2. Material 3 专属定制项（Material 3 色彩在上方，主题色在其下方且左侧不加图标）
        if (S.isMaterial3()) {
            body.addView(chrome.sectionTitle(L10n.tr(
                    "Material 3 色彩", "Material 3 色彩", "Material 3 Color", "Material 3 カラー", "Material 3 색상")),
                    chrome.margins(4, 0));
            body.addView(m3ColorOptionsCard(), chrome.margins(0, 16));

            body.addView(chrome.sectionTitle(L10n.tr(
                    "主题色", "主題色", "Theme Color", "テーマカラー", "테마 색상")),
                    chrome.margins(4, 0));
            body.addView(m3PaletteCard(), chrome.margins(0, 16));
        }

        com.oshare.airdrop.ui.BounceScrollView scroll = chrome.scroller(body);
        scroll.setHorizontalBounceEnabled(true);
        pageScroll = scroll;
        scroll.setClipToPadding(false);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int diameter = AboutActivity.measureTopCapsuleHeight(chrome, S);
        RealtimeBlurView frostVeil = S.useBlur
                ? AboutActivity.createTopFrostVeil(this, chrome, lightMode, scroll) : null;
        if (frostVeil != null) {
            root.addView(frostVeil, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));
        }

        View header = AboutActivity.buildGlassHeader(this, chrome, lightMode, scroll,
                L10n.tr("个性化", "個人化", "Personalization", "パーソナライズ", "개인화"), diameter);
        if (S.isLiquid()) {
            FrameLayout.LayoutParams headerLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            headerLp.leftMargin = chrome.dp(18);
            root.addView(header, headerLp);
        } else {
            root.addView(header, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP));
        }

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars =
                    insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout());
            if (S.isLiquid()) {
                int topMargin = Math.max(chrome.dp(8), bars.top);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) header.getLayoutParams();
                if (lp.topMargin != topMargin) {
                    lp.topMargin = topMargin;
                    header.setLayoutParams(lp);
                }
                AboutActivity.syncTopFrostVeil(frostVeil, topMargin, diameter);
                scroll.setPadding(0, topMargin + diameter + chrome.dp(14), 0, bars.bottom + chrome.dp(24));
            } else {
                header.setPadding(0, bars.top, 0, 0);
                int barH = chrome.dp(S.isMaterial3() ? 64 : 56);
                if (frostVeil != null) {
                    AboutActivity.syncTopFrostVeil(frostVeil, bars.top, barH);
                }
                scroll.setPadding(0, bars.top + barH + chrome.dp(8), 0, bars.bottom + chrome.dp(24));
            }
            return insets;
        });

        setContentView(root);
        root.requestApplyInsets();

        if (restoreScrollY > 0) {
            scroll.post(() -> scroll.scrollTo(0, restoreScrollY));
        }
        if (crossFadeSnapshot != null) {
            UiPrefs.playCrossFade(root, crossFadeSnapshot);
        }
    }

    // ------------------------------------------------------------ 外观（颜色模式 + 界面风格）

    private View appearanceCard() {
        LinearLayout card = chrome.rowCard();

        UiStyle style = UiPrefs.style(this);
        LinearLayout styleRow = chrome.featureRow(
                IconView.UI_STYLE,
                L10n.tr("界面风格", "介面風格", "Interface Style", "インターフェーススタイル", "인터페이스 스타일"),
                L10n.tr("切换应用视觉风格", "切換應用視覺風格",
                        "Switch app visual style",
                        "アプリのビジュアルスタイルを切替",
                        "앱 비주얼 스타일 전환"),
                trailingValue(style.label()));
        chrome.addRow(card, styleRow, chrome.rowHeight());
        chrome.setRowAction(styleRow, true, Scheme.CORNERS_TOP, () -> showStyleDropdown(styleRow));

        card.addView(chrome.divider(), chrome.insetDivider());

        UiPrefs.ColorMode colorMode = UiPrefs.colorMode(this);
        LinearLayout colorRow = chrome.featureRow(
                IconView.COLOR_MODE,
                L10n.tr("颜色模式", "色彩模式", "Color Mode", "カラーモード", "색상 모드"),
                L10n.tr("跟随系统、浅色和深色模式", "跟隨系統、淺色和深色模式",
                        "Follow system, light, and dark mode",
                        "システム設定・ライト・ダークモード",
                        "시스템 설정, 라이트 및 다크 모드"),
                trailingValue(colorMode.label()));
        chrome.addRow(card, colorRow, chrome.rowHeight());
        chrome.setRowAction(colorRow, true, null, () -> showColorModeDropdown(colorRow));

        card.addView(chrome.divider(), chrome.insetDivider());

        UiPrefs.M3NavMode navMode = UiPrefs.navMode(this);
        LinearLayout navRow = chrome.featureRow(
                IconView.NAV_BAR,
                L10n.tr("底栏模式", "底欄模式", "Navigation Bar", "ナビゲーションバー", "하단 바 모드"),
                L10n.tr("切换固定底栏或悬浮胶囊底栏", "切換固定底欄或懸浮膠囊底欄",
                        "Switch between docked and floating bar",
                        "固定バーまたはフローティングバーを切替",
                        "고정 바 또는 플로팅 바 선택"),
                trailingValue(navMode.label()));
        chrome.addRow(card, navRow, chrome.rowHeight());
        chrome.setRowAction(navRow, true, null, () -> showNavModeDropdown(navRow));

        card.addView(chrome.divider(), chrome.insetDivider());

        boolean blurOn = UiPrefs.globalBlur(this);
        Toggle blurToggle = new Toggle(this, S, blurOn);
        blurToggle.setOnChange((t, checked) -> {
            t.setEnabled(false);
            UiPrefs.setM3GlobalBlur(this, checked);
            // 先让开关完成 180ms 滑动与配色过渡动画，再平滑交叉淡入淡出刷新模糊层
            t.postDelayed(this::reloadUiSmoothly, 210);
        });
        LinearLayout blurRow = chrome.featureRow(
                IconView.BLUR,
                L10n.tr("全局模糊", "全域模糊", "Global Blur", "グローバルぼかし", "전체 블러"),
                L10n.tr("标题栏、顶栏、导航栏与悬浮窗", "標題欄、頂欄、導覽列與懸浮窗",
                        "Title bar, top bar, navigation bar & popups",
                        "タイトルバー・トップバー・ナビゲーションバー・ポップアップ",
                        "제목 표시줄, 상단 바, 내비게이션 바 및 팝업"),
                blurToggle);
        chrome.addRow(card, blurRow, chrome.rowHeight());
        chrome.setRowAction(blurRow, true, Scheme.CORNERS_BOTTOM, blurToggle::performClick);

        return card;
    }

    private void showColorModeDropdown(View rowView) {
        UiPrefs.ColorMode[] modes = UiPrefs.ColorMode.values();
        UiPrefs.ColorMode cur = UiPrefs.colorMode(this);
        String[] labels = new String[modes.length];
        boolean[] sel = new boolean[modes.length];
        for (int i = 0; i < modes.length; i++) {
            labels[i] = modes[i].optionLabel();
            sel[i] = modes[i] == cur;
        }
        showOptionDropdown(rowView, null, 212, labels, sel, idx -> {
            if (modes[idx] != UiPrefs.colorMode(this)) {
                UiPrefs.setColorMode(this, modes[idx]);
                reloadAfterPopup();
            }
        });
    }

    private void showStyleDropdown(View rowView) {
        UiStyle[] styles = UiStyle.values();
        UiStyle cur = UiPrefs.style(this);
        String[] labels = new String[styles.length];
        boolean[] sel = new boolean[styles.length];
        for (int i = 0; i < styles.length; i++) {
            labels[i] = styles[i].optionLabel();
            sel[i] = styles[i] == cur;
        }
        showOptionDropdown(rowView, S.cornersTop(), 204, labels, sel, idx -> {
            if (styles[idx] != UiPrefs.style(this)) {
                UiPrefs.setStyle(this, styles[idx]);
                reloadAfterPopup();
            }
        });
    }

    // ------------------------------------------------------------ Material 3 主题色板

    private View m3PaletteCard() {
        LinearLayout card = chrome.card();
        UiPrefs.M3Seed current = UiPrefs.m3Seed(this);
        UiPrefs.M3Seed[] seeds = UiPrefs.M3Seed.values();

        // 两行四列整齐排布 8 枚主题色圆点
        for (int rowIdx = 0; rowIdx < 2; rowIdx++) {
            LinearLayout row = chrome.row();
            row.setGravity(Gravity.CENTER);
            if (rowIdx > 0) {
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = chrome.dp(14);
                row.setLayoutParams(rlp);
            }
            for (int col = 0; col < 4; col++) {
                int idx = rowIdx * 4 + col;
                if (idx >= seeds.length) {
                    break;
                }
                UiPrefs.M3Seed seed = seeds[idx];
                boolean selected = seed == current;

                LinearLayout cell = chrome.column();
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setClickable(true);
                cell.setFocusable(true);
                cell.setOnClickListener(v -> {
                    if (seed != UiPrefs.m3Seed(this)) {
                        UiPrefs.setM3Seed(this, seed);
                        reloadUiSmoothly();
                    }
                });

                int swatchColor = seed == UiPrefs.M3Seed.DYNAMIC
                        ? getSystemDynamicAccent()
                        : seed.seedColor;

                FrameLayout ring = new FrameLayout(this);
                int ringSize = chrome.dp(44);
                GradientDrawable ringBg = new GradientDrawable();
                ringBg.setShape(GradientDrawable.OVAL);
                ringBg.setColor(Color.TRANSPARENT);
                if (selected) {
                    ringBg.setStroke(chrome.dp(2.5f), S.accent);
                } else {
                    ringBg.setStroke(chrome.dp(1f), S.divider);
                }
                ring.setBackground(ringBg);

                View dot = new View(this);
                GradientDrawable dotBg = new GradientDrawable();
                dotBg.setShape(GradientDrawable.OVAL);
                dotBg.setColor(swatchColor);
                dot.setBackground(dotBg);
                int dotSize = chrome.dp(selected ? 34 : 36);
                ring.addView(dot, new FrameLayout.LayoutParams(dotSize, dotSize, Gravity.CENTER));

                if (selected) {
                    TextView tick = chrome.text("✓", 15f, true, Color.WHITE);
                    tick.setGravity(Gravity.CENTER);
                    ring.addView(tick, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
                } else if (seed == UiPrefs.M3Seed.DYNAMIC) {
                    TextView star = chrome.text("✦", 14f, true, Color.WHITE);
                    star.setGravity(Gravity.CENTER);
                    ring.addView(star, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
                }

                cell.addView(ring, new LinearLayout.LayoutParams(ringSize, ringSize));

                TextView lbl = chrome.text(seed.label(), 11.5f, selected, selected ? S.accent : S.textDim);
                lbl.setPadding(0, chrome.dp(6), 0, 0);
                lbl.setSingleLine(true);
                cell.addView(lbl);

                cell.setLayoutParams(chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(cell);
            }
            card.addView(row);
        }
        return card;
    }

    private int getSystemDynamicAccent() {
        try {
            return getColor(android.R.color.system_accent1_500);
        } catch (Throwable ignored) {
            return 0xFF3959B5;
        }
    }

    // ------------------------------------------------------------ Material 3 色彩定制项

    private View m3ColorOptionsCard() {
        LinearLayout card = chrome.rowCard();

        // 1. 色彩风格
        UiPrefs.M3ColorStyle colorStyle = UiPrefs.m3ColorStyle(this);
        LinearLayout colorStyleRow = chrome.featureRow(
                IconView.COLOR_STYLE,
                L10n.tr("色彩风格", "色彩風格", "Color Style", "カラースタイル", "색상 스타일"),
                L10n.tr("调整主题色的饱和度与搭配倾向", "調整主題色的飽和度與搭配傾向",
                        "Adjust palette chroma and tonal harmony",
                        "彩度とトーンの調和スタイルを調整",
                        "팔레트 채도와 톤 조화 스타일 조정"),
                trailingValue(colorStyle.label()));
        chrome.addRow(card, colorStyleRow, chrome.rowHeight());
        chrome.setRowAction(colorStyleRow, true, Scheme.CORNERS_TOP, () -> showColorStyleDropdown(colorStyleRow));

        card.addView(chrome.divider(), chrome.insetDivider());

        // 2. 色彩标准
        UiPrefs.M3ColorSpec colorSpec = UiPrefs.m3ColorSpec(this);
        LinearLayout colorSpecRow = chrome.featureRow(
                IconView.COLOR_SPEC,
                L10n.tr("色彩标准", "色彩標準", "Color Spec", "カラー規格", "색상 규격"),
                L10n.tr("切换色阶规范与界面对比度等级", "切換色階規範與介面對比度等級",
                        "Choose tonal spec version and contrast level",
                        "トーン規格とコントラストレベルを選択",
                        "톤 규격 및 대비 수준 선택"),
                trailingValue(colorSpec.label()));
        chrome.addRow(card, colorSpecRow, chrome.rowHeight());
        chrome.setRowAction(colorSpecRow, true, Scheme.CORNERS_BOTTOM, () -> showColorSpecDropdown(colorSpecRow));

        return card;
    }

    private LinearLayout trailingValue(String text) {
        LinearLayout box = chrome.row();
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(chrome.text(text, 14f, false, S.textDim));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = chrome.dp(4);
        lp.gravity = Gravity.CENTER_VERTICAL;
        box.addView(chrome.doubleChevron(), lp);
        return box;
    }

    private void showNavModeDropdown(View rowView) {
        UiPrefs.M3NavMode[] opts = UiPrefs.M3NavMode.values();
        UiPrefs.M3NavMode cur = UiPrefs.navMode(this);
        String[] labels = new String[opts.length];
        boolean[] sel = new boolean[opts.length];
        for (int i = 0; i < opts.length; i++) {
            labels[i] = opts[i].optionLabel();
            sel[i] = opts[i] == cur;
        }
        showOptionDropdown(rowView, null, 188, labels, sel, idx -> {
            if (opts[idx] != UiPrefs.navMode(this)) {
                UiPrefs.setM3NavMode(this, opts[idx]);
                reloadAfterPopup();
            }
        });
    }

    private void showColorStyleDropdown(View rowView) {
        UiPrefs.M3ColorStyle[] opts = UiPrefs.M3ColorStyle.values();
        UiPrefs.M3ColorStyle cur = UiPrefs.m3ColorStyle(this);
        String[] labels = new String[opts.length];
        boolean[] sel = new boolean[opts.length];
        for (int i = 0; i < opts.length; i++) {
            labels[i] = opts[i].label();
            sel[i] = opts[i] == cur;
        }
        showOptionDropdown(rowView, S.cornersTop(), 184, labels, sel, idx -> {
            if (opts[idx] != UiPrefs.m3ColorStyle(this)) {
                UiPrefs.setM3ColorStyle(this, opts[idx]);
                reloadAfterPopup();
            }
        });
    }

    private void showColorSpecDropdown(View rowView) {
        UiPrefs.M3ColorSpec[] opts = UiPrefs.M3ColorSpec.values();
        UiPrefs.M3ColorSpec cur = UiPrefs.m3ColorSpec(this);
        String[] labels = new String[opts.length];
        boolean[] sel = new boolean[opts.length];
        for (int i = 0; i < opts.length; i++) {
            labels[i] = opts[i].label();
            sel[i] = opts[i] == cur;
        }
        showOptionDropdown(rowView, S.cornersBottom(), 184, labels, sel, idx -> {
            if (opts[idx] != UiPrefs.m3ColorSpec(this)) {
                UiPrefs.setM3ColorSpec(this, opts[idx]);
                reloadAfterPopup();
            }
        });
    }

    private interface OptionPick {
        void onPick(int index);
    }

    private void showOptionDropdown(
            View rowView, float[] rowCorners, int popupWidthDp,
            String[] labels, boolean[] selectedFlags, OptionPick onPick) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        int[] loc = new int[2];
        rowView.getLocationOnScreen(loc);
        int anchorWidth = rowView.getWidth();
        int anchorHeight = rowView.getHeight();
        int screenH = getResources().getDisplayMetrics().heightPixels;

        final boolean[] dismissing = {false};
        final Runnable[] closeRef = new Runnable[1];
        Dialog popup = new Dialog(this) {
            @Override
            public void cancel() {
                if (closeRef[0] != null) {
                    closeRef[0].run();
                } else {
                    super.cancel();
                }
            }
        };
        popup.requestWindowFeature(Window.FEATURE_NO_TITLE);
        popup.setCanceledOnTouchOutside(true);

        int radius = chrome.dp(S.isMaterial3() ? 16 : (S.isCoui() ? 18 : 26));
        int titleColor = GlassDialog.titleColor(S);
        int dividerColor = S.light ? 0x1A000000 : 0x1AFFFFFF;
        int popupW = chrome.dp(popupWidthDp);
        int shadowPadX = chrome.dp(12);
        int shadowPadY = chrome.dp(6);

        FrameLayout card = GlassDialog.newBlurCard(this);
        card.setBackground(null);
        if (S.useBlur) {
            card.setForeground(GlassDialog.popupEdgeForeground(
                    radius, getResources().getDisplayMetrics().density, S.light));
        }
        GlassDialog.pinRoundOutline(card, radius);

        View sideShadow = GlassDialog.newPopupOuterShadow(this, radius, shadowPadX, shadowPadY, S.light);
        FrameLayout shadowHost = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int cardWSpec = MeasureSpec.makeMeasureSpec(popupW, MeasureSpec.EXACTLY);
                card.measure(cardWSpec, heightSpec);
                int totalW = popupW + shadowPadX * 2;
                int totalH = card.getMeasuredHeight() + shadowPadY * 2;
                setMeasuredDimension(totalW, totalH);
                sideShadow.measure(
                        MeasureSpec.makeMeasureSpec(totalW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(totalH, MeasureSpec.EXACTLY));
            }

            @Override
            protected void onLayout(boolean changed, int l, int t, int r, int b) {
                sideShadow.layout(0, 0, getMeasuredWidth(), getMeasuredHeight());
                card.layout(shadowPadX, shadowPadY,
                        shadowPadX + card.getMeasuredWidth(),
                        shadowPadY + card.getMeasuredHeight());
            }
        };
        shadowHost.setClipChildren(false);
        shadowHost.setClipToPadding(false);
        shadowHost.setAlpha(0f);
        shadowHost.setScaleX(0.90f);
        shadowHost.setScaleY(0.90f);

        GlassDialog.OptionPopupList list = GlassDialog.newOptionList(this, S, shadowHost, true);
        list.setPadding(0, chrome.dp(4), 0, chrome.dp(4));

        GradientDrawable rowHighlight = new GradientDrawable();
        if (rowCorners != null && rowCorners.length == 4) {
            rowHighlight.setCornerRadii(new float[] {
                    chrome.dp(rowCorners[0]), chrome.dp(rowCorners[0]),
                    chrome.dp(rowCorners[1]), chrome.dp(rowCorners[1]),
                    chrome.dp(rowCorners[2]), chrome.dp(rowCorners[2]),
                    chrome.dp(rowCorners[3]), chrome.dp(rowCorners[3])});
        } else {
            rowHighlight.setCornerRadius(0f);
        }
        rowHighlight.setColor(S.ripple);
        rowHighlight.setAlpha(255);
        rowView.setForeground(rowHighlight);

        int estHeight = chrome.dp(46 * labels.length + 16);
        boolean openUp = loc[1] + estHeight > screenH - chrome.dp(32);
        float density = getResources().getDisplayMetrics().density;

        Runnable closePopup = () -> {
            if (dismissing[0]) {
                return;
            }
            dismissing[0] = true;
            list.stopMotion();
            GlassDialog.animateOptionPopupClose(
                    shadowHost, openUp, density,
                    anim -> {
                        rowHighlight.setAlpha(Math.round(255f * (1f - anim.getAnimatedFraction())));
                        rowView.invalidateDrawable(rowHighlight);
                    },
                    () -> {
                        rowView.setForeground(null);
                        if (popup.isShowing()) {
                            popup.dismiss();
                        }
                    });
        };
        closeRef[0] = closePopup;

        for (int i = 0; i < labels.length; i++) {
            if (i > 0) {
                View div = new View(this);
                div.setBackgroundColor(dividerColor);
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, chrome.dp(0.6f)));
                divLp.leftMargin = chrome.dp(18);
                divLp.rightMargin = chrome.dp(18);
                list.addView(div, divLp);
            }
            final int idx = i;
            boolean selected = selectedFlags[i];

            LinearLayout item = chrome.row();
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(chrome.dp(18), chrome.dp(12), chrome.dp(16), chrome.dp(12));

            TextView tv = chrome.text(labels[i], 15f, selected, selected ? S.accent : titleColor);
            item.addView(tv, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView check = chrome.text(selected ? "✓" : "", 15.5f, true, S.accent);
            item.addView(check);

            list.addOption(item, () -> {
                closePopup.run();
                onPick.onPick(idx);
            });
        }

        GlassDialog.installBlur(this, card, S, radius);
        card.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        shadowHost.addView(sideShadow);
        shadowHost.addView(card);

        shadowHost.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                shadowHost.removeOnAttachStateChangeListener(this);
                shadowHost.postOnAnimation(() -> {
                    shadowHost.setPivotX(shadowPadX + popupW);
                    shadowHost.setPivotY(openUp ? Math.max(shadowPadY, shadowHost.getHeight() - shadowPadY) : shadowPadY);
                    GlassDialog.animateOptionPopupOpen(shadowHost, openUp, density);
                });
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        int dragPadX = chrome.dp(24);
        int dragPadY = chrome.dp(22);
        FrameLayout dragHost = GlassDialog.wrapPopupForDrag(this, shadowHost, dragPadX, dragPadY, closePopup);
        popup.setContentView(dragHost, new ViewGroup.LayoutParams(
                popupW + (shadowPadX + dragPadX) * 2, ViewGroup.LayoutParams.WRAP_CONTENT));

        Window window = popup.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = Math.max(chrome.dp(4), loc[0] + anchorWidth - popupW - shadowPadX) - dragPadX;
            lp.y = (openUp
                    ? Math.max(chrome.dp(24), loc[1] + anchorHeight - estHeight)
                    : loc[1]) - shadowPadY - dragPadY;
            lp.width = popupW + (shadowPadX + dragPadX) * 2;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(lp);
        }

        popup.setOnDismissListener(d -> rowView.setForeground(null));
        chrome.trackDialog(popup);
        popup.show();
    }

    private void reloadAfterPopup() {
        if (rootView != null) {
            rootView.postDelayed(this::reloadUiSmoothly, 195);
        } else {
            reloadUiSmoothly();
        }
    }

    private void reloadUiSmoothly() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        int savedScroll = pageScroll != null ? pageScroll.getScrollY() : 0;
        Bitmap snapshot = UiPrefs.captureSnapshot(rootView);
        if (chrome != null) {
            chrome.dismissTrackedDialogs();
        }
        buildContent(snapshot, savedScroll);
    }
}
