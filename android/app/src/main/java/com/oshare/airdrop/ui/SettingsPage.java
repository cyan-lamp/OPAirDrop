package com.oshare.airdrop.ui;

import com.oshare.airdrop.AboutActivity;
import com.oshare.airdrop.AppExecutors;
import com.oshare.airdrop.AppUpdater;
import com.oshare.airdrop.DiagBundle;
import com.oshare.airdrop.Diagnostics;
import com.oshare.airdrop.L10n;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.PersonalizationActivity;
import com.oshare.airdrop.SettingsScreen;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * 设置页：日志级别（ColorOS 同款紧凑右对齐毛玻璃浮窗，点选即生效）、日志文件（独立成卡，查看/导出）与关于入口。
 */
public final class SettingsPage {
    private static final String LOG_KEY = "log.level";
    private static final String[] LOG_ORDER = {"debug", "info", "error", "off"};
    private static final String GROUP_CHAT_URL = "https://qm.qq.com/q/QJle5kwmKy";
    private static final String GROUP_CHAT_QQ_URI =
            "mqqapi://card/show_pslcard?src_type=internal&version=1&card_type=group&uin=1139413604";

    private final Activity host;
    private final Chrome chrome;
    private final Scheme S;
    private final LinearLayout body;

    private final Exception unreadable;
    private SettingsScreen screen;

    private TextView styleValue;
    private TextView langValue;
    private TextView logLevelSubtitle;
    private TextView logLevelValue;
    private boolean exporting;
    private final String currentVersion;
    private TextView updateLine;
    private boolean checkingUpdate;
    private AppUpdater.Release newerRelease;

    public SettingsPage(Activity host, Chrome chrome) {
        this.host = host;
        this.chrome = chrome;
        this.S = chrome.scheme();
        this.body = chrome.pageBody();
        this.currentVersion = versionName();

        File file = SettingsFile.of(host);
        Exception failed = null;
        try {
            screen = SettingsScreen.open(file.toPath());
        } catch (IOException | RuntimeException cannotRead) {
            failed = cannotRead;
        }
        unreadable = failed;
        if (failed == null) {
            fill();
        }
    }

    public View view() {
        if (unreadable != null) {
            return brokenPage(SettingsFile.of(host), unreadable);
        }
        BounceScrollView scroll = chrome.scroller(body);
        scroll.setClipToPadding(false);
        return scroll;
    }

    /** 设置页所有选项均为即时落盘，不再存在未保存脏状态。 */
    public boolean dirty() {
        return false;
    }

    public void confirmLeave(Runnable leave) {
        leave.run();
    }

    private View brokenPage(File file, Exception failed) {
        LinearLayout page = chrome.pageBody();
        page.addView(chrome.sectionTitle(L10n.tr("设置", "設定", "Settings", "設定", "설정")));
        LinearLayout card = chrome.card();
        card.addView(chrome.text(L10n.tr("设置读不出来", "無法讀取設定", "Could not read settings", "設定を読み込めません", "설정을 읽을 수 없음"), 16, true, S.text));
        TextView why = chrome.text(String.valueOf(failed.getMessage()), 13, false, S.red);
        why.setPadding(0, chrome.dp(6), 0, chrome.dp(6));
        card.addView(why);
        card.addView(chrome.caption(file.getAbsolutePath()));
        page.addView(card, chrome.margins(0, 16));

        TextView delete = chrome.mainButton(L10n.tr("删除该文件并重试", "刪除該檔案並重試", "Delete file and retry", "ファイルを削除して再試行", "파일 삭제 후 재시도"), view -> {
            if (file.delete() || !file.exists()) {
                host.recreate();
            } else {
                chrome.say(L10n.fmt("删不掉：%s", "無法刪除：%s", "Could not delete: %s", "削除できません：%s", "삭제 실패: %s", file.getAbsolutePath()));
            }
        });
        page.addView(delete, chrome.margins(0, 0));
        return chrome.scroller(page);
    }

    private View recoveredNotice() {
        Path aside = screen.recoveredFrom();
        if (aside == null) {
            return null;
        }
        LinearLayout card = chrome.card();
        card.addView(chrome.text(L10n.tr("旧的设置文件读不出来，已放到一边", "舊的設定檔無法讀取，已移至一旁", "Old settings file was unreadable and moved aside", "古い設定ファイルを読み込めないため退避しました", "이전 설정 파일을 읽을 수 없어 따로 보관했습니다"), 16, true, S.text));
        TextView why = chrome.text(
                L10n.tr(
                        "现在显示的是默认值。接收和发送都用默认值工作；原来那份文件没有被删除，它在下面这个路径下。",
                        "現在顯示的是預設值。接收和傳送都使用預設值運作；原本的檔案未被刪除，位於下方路徑。",
                        "Defaults are currently in use for sending and receiving. The original file was kept at the path below.",
                        "現在はデフォルト値が適用されています。元のファイルは削除されず、以下のパスに保存されています。",
                        "현재 기본값이 적용되어 있습니다. 원래 파일은 삭제되지 않고 아래 경로에 보관되어 있습니다."),
                13, false, S.textDim);
        why.setPadding(0, chrome.dp(6), 0, chrome.dp(6));
        card.addView(why);
        card.addView(chrome.caption(aside.toString()));
        LinearLayout page = new LinearLayout(host);
        page.setOrientation(LinearLayout.VERTICAL);
        page.addView(card, chrome.margins(0, 16));
        return page;
    }

    private void fill() {
        body.removeAllViews();
        View recovered = recoveredNotice();
        if (recovered != null) {
            body.addView(recovered);
        }

        body.addView(chrome.sectionTitle(L10n.tr(
                "个性化与语言", "個人化與語言", "Appearance & Language", "外観と言語", "개인화 및 언어")));
        body.addView(appearanceAndLanguageCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("诊断", "診斷", "Diagnostics", "診断", "진단")), chrome.margins(4, 0));
        body.addView(diagnosticsCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("更多", "更多", "More", "その他", "더보기")), chrome.margins(4, 0));
        body.addView(moreCard(), chrome.margins(0, 16));
    }

    // ------------------------------------------------------------ 个性化与语言

    private View appearanceAndLanguageCard() {
        LinearLayout card = chrome.rowCard();

        UiStyle currentStyle = UiPrefs.style(host);
        LinearLayout styleTrailing = chrome.row();
        styleTrailing.setGravity(Gravity.CENTER_VERTICAL);
        styleValue = chrome.text(currentStyle.label(), 14, false, S.textDim);
        styleTrailing.addView(styleValue);
        LinearLayout.LayoutParams arrowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arrowLp.leftMargin = chrome.dp(4);
        arrowLp.gravity = Gravity.CENTER_VERTICAL;
        styleTrailing.addView(chrome.rightChevron(), arrowLp);

        LinearLayout styleRow = chrome.featureRow(
                IconView.PERSONALIZE,
                L10n.tr("个性化", "個人化", "Personalization", "パーソナライズ", "개인화"),
                L10n.tr(
                        "界面风格与颜色模式",
                        "介面風格與色彩模式",
                        "Interface style & color mode",
                        "UIスタイルとカラーモード",
                        "인터페이스 스타일 및 색상 모드"),
                styleTrailing);
        chrome.addRow(card, styleRow, chrome.rowHeight());
        chrome.setRowAction(styleRow, true, Scheme.CORNERS_TOP,
                () -> host.startActivity(new Intent(host, PersonalizationActivity.class)));

        card.addView(chrome.divider(), chrome.insetDivider());

        String currentLang = UiPrefs.languageTag(host);
        LinearLayout langTrailing = chrome.row();
        langTrailing.setGravity(Gravity.CENTER_VERTICAL);
        langValue = chrome.text(UiPrefs.languageLabel(currentLang), 14, false, S.textDim);
        langTrailing.addView(langValue);
        LinearLayout.LayoutParams lcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lcLp.leftMargin = chrome.dp(4);
        lcLp.gravity = Gravity.CENTER_VERTICAL;
        langTrailing.addView(chrome.doubleChevron(), lcLp);

        LinearLayout langRow = chrome.featureRow(
                IconView.LANGUAGE,
                L10n.tr("语言", "語言", "Language", "言語", "언어"),
                L10n.tr(
                        "默认跟随系统",
                        "預設跟隨系統",
                        "Follows system by default",
                        "デフォルトでシステムに従う",
                        "기본값: 시스템 언어 따름"),
                langTrailing);
        chrome.addRow(card, langRow, chrome.rowHeight());
        chrome.setRowAction(langRow, true, Scheme.CORNERS_BOTTOM, () -> showLanguageDropdown(langRow));

        return card;
    }

    private void showLanguageDropdown(View rowView) {
        String[] tags = UiPrefs.LANG_ORDER;
        String current = UiPrefs.languageTag(host);
        String[] labels = new String[tags.length];
        boolean[] selected = new boolean[tags.length];
        for (int i = 0; i < tags.length; i++) {
            labels[i] = UiPrefs.languageLabel(tags[i]);
            selected[i] = tags[i].equals(current);
        }
        showOptionDropdown(rowView, rowView, S.cornersBottom(), 196, labels, selected, idx -> {
            String chosen = tags[idx];
            if (chosen.equals(UiPrefs.languageTag(host))) {
                return;
            }
            UiPrefs.setLanguage(host, chosen);
            if (langValue != null) {
                langValue.setText(UiPrefs.languageLabel(chosen));
            }
            host.getWindow().getDecorView().postDelayed(() -> {
                if (host.isFinishing() || host.isDestroyed()) {
                    return;
                }
                if (host instanceof com.oshare.airdrop.MainActivity) {
                    ((com.oshare.airdrop.MainActivity) host).reloadUiSmoothly();
                } else {
                    host.recreate();
                }
            }, 195);
        });
    }

    private interface OptionPick {
        void onPick(int index);
    }

    private void showOptionDropdown(
            View anchor, View rowView, float[] rowCorners, int popupWidthDp,
            String[] labels, boolean[] selectedFlags, OptionPick onPick) {
        if (host.isFinishing() || host.isDestroyed()) {
            return;
        }
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int anchorWidth = anchor.getWidth();
        int anchorHeight = anchor.getHeight();
        int screenH = host.getResources().getDisplayMetrics().heightPixels;

        final boolean[] dismissing = {false};
        final Runnable[] closeRef = new Runnable[1];
        Dialog popup = new Dialog(host) {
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

        FrameLayout card = GlassDialog.newBlurCard(host);
        card.setBackground(null);
        if (S.useBlur) {
            card.setForeground(GlassDialog.popupEdgeForeground(
                    radius, host.getResources().getDisplayMetrics().density, S.light));
        }
        GlassDialog.pinRoundOutline(card, radius);

        View sideShadow = GlassDialog.newPopupOuterShadow(host, radius, shadowPadX, shadowPadY, S.light);
        FrameLayout shadowHost = new FrameLayout(host) {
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

        GlassDialog.OptionPopupList list = GlassDialog.newOptionList(host, S, shadowHost, true);
        list.setPadding(0, chrome.dp(4), 0, chrome.dp(4));

        GradientDrawable rowHighlight = new GradientDrawable();
        if (rowCorners != null && rowCorners.length == 4) {
            rowHighlight.setCornerRadii(new float[] {
                    chrome.dp(rowCorners[0]), chrome.dp(rowCorners[0]),
                    chrome.dp(rowCorners[1]), chrome.dp(rowCorners[1]),
                    chrome.dp(rowCorners[2]), chrome.dp(rowCorners[2]),
                    chrome.dp(rowCorners[3]), chrome.dp(rowCorners[3])});
        } else {
            rowHighlight.setCornerRadius(chrome.dp(S.cardRadiusDp));
        }
        rowHighlight.setColor(S.ripple);
        rowHighlight.setAlpha(255);
        if (rowView != null) {
            rowView.setForeground(rowHighlight);
        }

        int rawEstHeight = chrome.dp(46 * labels.length + 16);
        int maxPopupH = Math.max(chrome.dp(240), Math.round(screenH * 0.62f));
        boolean scrollable = rawEstHeight > maxPopupH;
        int estHeight = scrollable ? maxPopupH : rawEstHeight;
        boolean openUp = loc[1] + estHeight > screenH - chrome.dp(32);
        float density = host.getResources().getDisplayMetrics().density;

        Runnable closePopup = () -> {
            if (dismissing[0]) {
                return;
            }
            dismissing[0] = true;
            list.stopMotion();
            GlassDialog.animateOptionPopupClose(
                    shadowHost, openUp, density,
                    anim -> {
                        if (rowView != null) {
                            rowHighlight.setAlpha(Math.round(255f * (1f - anim.getAnimatedFraction())));
                            rowView.invalidateDrawable(rowHighlight);
                        }
                    },
                    () -> {
                        if (rowView != null) {
                            rowView.setForeground(null);
                        }
                        if (popup.isShowing()) {
                            popup.dismiss();
                        }
                    });
        };
        closeRef[0] = closePopup;

        for (int i = 0; i < labels.length; i++) {
            if (i > 0) {
                View div = new View(host);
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

            TextView tv = chrome.text(labels[i], 15f, selected, selected && !S.isLiquid() ? S.accent : titleColor);
            item.addView(tv, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView check = chrome.text(selected ? "✓" : "", 15.5f, true, S.isLiquid() ? titleColor : S.accent);
            item.addView(check);

            list.addOption(item, () -> {
                closePopup.run();
                onPick.onPick(idx);
            });
        }

        GlassDialog.installBlur(host, card, S, radius);
        if (scrollable) {
            BounceScrollView sv = new BounceScrollView(host);
            sv.setVerticalScrollBarEnabled(false);
            // 只有「语言」长到要滚动：越界整块平移、中等阻尼，不像页面那样贴边拉伸
            sv.setSlideRubber(true);
            sv.addView(list, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(sv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, maxPopupH));
        } else {
            card.addView(list, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        shadowHost.addView(sideShadow);
        shadowHost.addView(card);

        boolean rtl = UiPrefs.isForceRtlEnabled(host);
        shadowHost.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                shadowHost.removeOnAttachStateChangeListener(this);
                shadowHost.postOnAnimation(() -> {
                    shadowHost.setPivotX(rtl ? shadowPadX : (shadowPadX + popupW));
                    shadowHost.setPivotY(openUp ? Math.max(shadowPadY, shadowHost.getHeight() - shadowPadY) : shadowPadY);
                    GlassDialog.animateOptionPopupOpen(shadowHost, openUp, density);
                });
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        int dragPadX = chrome.dp(24);
        int dragPadY = chrome.dp(22);
        FrameLayout dragHost = GlassDialog.wrapPopupForDrag(host, shadowHost, dragPadX, dragPadY, closePopup);
        dragHost.setLayoutDirection(rtl ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        popup.setContentView(dragHost, new ViewGroup.LayoutParams(
                popupW + (shadowPadX + dragPadX) * 2, ViewGroup.LayoutParams.WRAP_CONTENT));

        Window window = popup.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = (rtl
                    ? Math.max(chrome.dp(4), loc[0] - shadowPadX)
                    : Math.max(chrome.dp(4), loc[0] + anchorWidth - popupW - shadowPadX)) - dragPadX;
            lp.y = (openUp
                    ? Math.max(chrome.dp(24), loc[1] + anchorHeight - estHeight)
                    : loc[1]) - shadowPadY - dragPadY;
            lp.width = popupW + (shadowPadX + dragPadX) * 2;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(lp);
        }

        popup.setOnDismissListener(d -> {
            if (rowView != null) {
                rowView.setForeground(null);
            }
        });
        chrome.trackDialog(popup);
        popup.show();
    }

    // ------------------------------------------------------------ 诊断（合并三行：日志级别、查看日志、导出日志）

    private View diagnosticsCard() {
        LinearLayout card = chrome.rowCard();
        String current = currentLogLevel();

        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        logLevelValue = chrome.text(current, 14, false, S.textDim);
        trailing.addView(logLevelValue);

        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chevronLp.leftMargin = chrome.dp(4);
        chevronLp.gravity = Gravity.CENTER_VERTICAL;
        trailing.addView(chrome.doubleChevron(), chevronLp);

        TextView[] subOut = new TextView[1];
        LinearLayout levelRow = chrome.featureRow(
                IconView.LOG_LEVEL,
                L10n.tr("日志级别", "日誌層級", "Log level", "ログレベル", "로그 수준"),
                describeLevel(current), trailing, subOut);
        logLevelSubtitle = subOut[0];
        chrome.addRow(card, levelRow, chrome.rowHeight());
        chrome.setRowAction(levelRow, true, Scheme.CORNERS_TOP, () -> showLogLevelDropdown(levelRow));

        card.addView(chrome.divider(), chrome.insetDivider());

        LinearLayout viewLogRow = chrome.featureRow(
                IconView.VIEW_LOG,
                L10n.tr("查看日志", "檢視日誌", "View logs", "ログを見る", "로그 보기"),
                L10n.tr(
                        "查看应用运行日志（保留7天）",
                        "檢視應用執行日誌（保留7天）",
                        "View app runtime logs (7-day retention)",
                        "アプリの実行ログを表示（7日間保持）",
                        "앱 실행 로그 보기(7일 보관)"),
                chrome.rightChevron());
        chrome.addRow(card, viewLogRow, chrome.rowHeight());
        chrome.setRowAction(viewLogRow, true, null, this::showLogViewer);

        card.addView(chrome.divider(), chrome.insetDivider());

        LinearLayout exportLogRow = chrome.featureRow(
                IconView.EXPORT_LOG,
                L10n.tr("导出日志", "匯出日誌", "Export logs", "ログを出力", "로그 내보내기"),
                L10n.tr(
                        "自动脱敏并打包运行、守护与内核日志",
                        "自動去識別化並打包執行、守護與核心日誌",
                        "Auto-redact and bundle app, daemon & kernel logs",
                        "自動マスクして実行・デーモン・カーネルログを出力",
                        "자동 마스킹 후 실행·데몬·커널 로그 묶어 내보내기"),
                chrome.rightChevron());
        chrome.addRow(card, exportLogRow, chrome.rowHeight());
        chrome.setRowAction(exportLogRow, true, Scheme.CORNERS_BOTTOM, this::exportDiagnosticBundle);

        return card;
    }

    private void showLogLevelDropdown(View rowView) {
        String current = currentLogLevel();
        String[] labels = new String[LOG_ORDER.length];
        boolean[] selected = new boolean[LOG_ORDER.length];
        for (int i = 0; i < LOG_ORDER.length; i++) {
            String opt = LOG_ORDER[i];
            labels[i] = "debug".equals(opt)
                    ? L10n.tr("debug（默认）", "debug（預設）", "debug (default)", "debug（デフォルト）", "debug(기본값)")
                    : opt;
            selected[i] = opt.equals(current);
        }
        showOptionDropdown(rowView, rowView, S.cornersTop(), 178, labels, selected,
                idx -> applyLogLevel(LOG_ORDER[idx]));
    }

    private void applyLogLevel(String chosen) {
        if (screen == null) {
            return;
        }
        screen.set(LOG_KEY, chosen);
        try {
            List<String> problems = screen.save();
            if (!problems.isEmpty()) {
                chrome.say(problems.get(0));
                return;
            }
            Log.reload(host);
            if (logLevelValue != null) {
                logLevelValue.setText(chosen);
            }
            if (logLevelSubtitle != null) {
                logLevelSubtitle.setText(describeLevel(chosen));
            }
            chrome.say(L10n.fmt("日志级别已切换为 %s", "日誌層級已切換為 %s", "Log level set to %s", "ログレベルを %s に変更しました", "로그 수준이 %s(으)로 변경됨", chosen));
        } catch (IOException failed) {
            chrome.say(L10n.fmt("保存失败：%s", "儲存失敗：%s", "Save failed: %s", "保存に失敗しました：%s", "저장 실패: %s", failed.getMessage()));
        }
    }

    private String currentLogLevel() {
        if (screen == null) {
            return "debug";
        }
        SettingsScreen.Setting setting = screen.setting(LOG_KEY);
        if (setting == null || setting.value().trim().isEmpty()) {
            return "debug";
        }
        return setting.value().trim();
    }

    private static String describeLevel(String value) {
        switch (value) {
            case "off": return L10n.tr("关闭文件日志，不写盘", "關閉檔案日誌，不寫入磁碟", "Disable file logging", "ファイルログを無効化（書き込まない）", "파일 로그 끄기(디스크에 기록 안 함)");
            case "error": return L10n.tr("仅记录错误", "僅記錄錯誤", "Errors only", "エラーのみ記録", "오류만 기록");
            case "info": return L10n.tr("记录常规流程与错误", "記錄一般流程與錯誤", "Standard events and errors", "通常の動作とエラーを記録", "일반 흐름 및 오류 기록");
            default: return L10n.tr("记录全部细节（默认）", "記錄全部細節（預設）", "Record all details (default)", "すべての詳細を記録（デフォルト）", "모든 세부 정보 기록(기본값)");
        }
    }

    // ------------------------------------------------------------ 日志导出与查看

    private void exportDiagnosticBundle() {
        if (exporting) {
            return;
        }
        exporting = true;
        chrome.say(L10n.tr("正在采集并打包脱敏诊断包…", "正在擷取並打包去識別化診斷包…", "Collecting and packaging redacted diagnostics…", "マスク済み診断パッケージを作成中…", "마스킹된 진단 패키지를 수집·압축하는 중…"));
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            try {
                DiagBundle.BundleResult result = Diagnostics.exportDiagnosticBundle(host);
                host.runOnUiThread(() -> {
                    exporting = false;
                    showExportReadyDialog(result, true);
                });
            } catch (IOException | RuntimeException failed) {
                host.runOnUiThread(() -> {
                    exporting = false;
                    chrome.say(L10n.fmt("诊断包导出失败：%s", "診斷包匯出失敗：%s", "Failed to export diagnostics: %s", "診断パッケージの出力に失敗しました：%s", "진단 패키지 내보내기 실패: %s", failed.getMessage()));
                });
            }
        });
    }

    private void showExportReadyDialog(DiagBundle.BundleResult result, boolean diagnosticBundle) {
        if (host.isFinishing() || host.isDestroyed()) {
            chrome.say((diagnosticBundle
                    ? L10n.tr("已导出诊断包：", "已匯出診斷包：", "Diagnostics exported: ", "診断パッケージを出力しました：", "진단 패키지 내보내기 완료: ")
                    : L10n.tr("已导出运行日志：", "已匯出執行日誌：", "Logs exported: ", "実行ログを出力しました：", "실행 로그 내보내기 완료: "))
                    + result.displayPath);
            return;
        }
        int titleColor = GlassDialog.titleColor(S);
        int subColor = GlassDialog.subColor(S);

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(20), chrome.dp(18), chrome.dp(20), chrome.dp(16));
        content.addView(chrome.text(
                diagnosticBundle
                        ? L10n.tr("脱敏诊断包已导出", "去識別化診斷包已匯出", "Redacted diagnostics exported", "マスク済み診断パッケージを出力しました", "마스킹된 진단 패키지 내보내기 완료")
                        : L10n.tr("运行日志已导出", "執行日誌已匯出", "Runtime logs exported", "実行ログを出力しました", "실행 로그 내보내기 완료"),
                16.5f, true, titleColor));

        String summary;
        if (diagnosticBundle) {
            String dmesgNote = result.rootOk
                    ? (result.hasDmesg
                            ? L10n.tr("含内核 dmesg", "含核心 dmesg", "kernel dmesg", "カーネル dmesg 含む", "커널 dmesg 포함")
                            : L10n.tr("内核无异常记录", "核心無異常記錄", "no kernel anomalies", "カーネル異常なし", "커널 이상 기록 없음"))
                    : L10n.tr("未获 Root，跳过内核与守护日志", "未獲 Root，略過核心與守護日誌", "no Root (kernel & daemon logs skipped)", "Root 未取得のためカーネル・デーモンログをスキップ", "Root 권한 없음(커널·데몬 로그 건너뜀)");
            String daemonNote = result.daemonLogCount > 0
                    ? L10n.fmt(" + %d 份守护日志", " + %d 份守護日誌", " + %d daemon logs", " + デーモンログ %d 件", " + 데몬 로그 %d개", result.daemonLogCount)
                    : "";
            summary = L10n.fmt(
                    "已自动去除 MAC / IP / SSID / 设备名等个人标识。\n内容：环境快照 + 脱敏配置 + %d 份运行日志%s + %s（%s）",
                    "已自動去除 MAC / IP / SSID / 裝置名稱等個人識別資訊。\n內容：環境快照 + 去識別化設定 + %d 份執行日誌%s + %s（%s）",
                    "Personal identifiers (MAC / IP / SSID / device name) were redacted.\nIncludes: env snapshot + redacted config + %d app logs%s + %s (%s)",
                    "MAC / IP / SSID / デバイス名などの個人識別情報は自動マスクされました。\n内容：環境スナップショット + マスク済み設定 + 実行ログ %d 件%s + %s（%s）",
                    "MAC / IP / SSID / 기기 이름 등 개인 식별 정보가 자동 제거되었습니다.\n내용: 환경 스냅샷 + 마스킹된 설정 + 실행 로그 %d개%s + %s(%s)",
                    result.logCount, daemonNote, dmesgNote, Explains.bytes(result.totalBytes));
        } else {
            summary = L10n.fmt(
                    "已将最近 %d 份运行日志压缩打包（原始未脱敏，适合本地排查，%s）。",
                    "已將最近 %d 份執行日誌壓縮打包（原始未去識別化，適合本機排查，%s）。",
                    "Bundled the latest %d raw runtime logs for local debugging (%s).",
                    "直近 %d 件の生ログを圧縮しました（未マスク、ローカル調査用・%s）。",
                    "최근 %d개의 실행 로그를 압축했습니다(원본 미마스킹, 로컬 분석용, %s).",
                    result.logCount, Explains.bytes(result.totalBytes));
        }
        TextView detail = chrome.text(summary, 13.5f, false, subColor);
        detail.setPadding(0, chrome.dp(8), 0, chrome.dp(10));
        content.addView(detail);

        TextView pathBox = chrome.text(result.displayPath, 12f, false, titleColor);
        pathBox.setTypeface(Typeface.MONOSPACE);
        pathBox.setPadding(chrome.dp(12), chrome.dp(10), chrome.dp(12), chrome.dp(10));
        pathBox.setBackground(GlassDialog.innerBoxBgWhite(chrome, S, 12));
        content.addView(pathBox);

        final Dialog[] ref = new Dialog[1];
        LinearLayout btns = chrome.row();
        LinearLayout.LayoutParams btnsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnsLp.topMargin = chrome.dp(14);

        TextView closeBtn = chrome.ghostButton(L10n.tr("完成", "完成", "Done", "完了", "완료"), v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
        });
        TextView shareBtn = chrome.mainButton(L10n.tr("立即分享", "立即分享", "Share now", "今すぐ共有", "지금 공유"), v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            shareExportZip(result, diagnosticBundle
                    ? L10n.tr("分享脱敏诊断包", "分享去識別化診斷包", "Share redacted diagnostics", "マスク済み診断パッケージを共有", "마스킹된 진단 패키지 공유")
                    : L10n.tr("分享运行日志", "分享執行日誌", "Share runtime logs", "実行ログを共有", "실행 로그 공유"));
        });
        GlassDialog.styleDialogSecondary(chrome, S, closeBtn);
        GlassDialog.styleDialogPrimary(chrome, S, shareBtn);

        int btnH = chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, btnH, 1f);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, btnH, 1f);
        right.setMargins(chrome.dp(GlassDialog.DIALOG_BUTTON_GAP_DP), 0, 0, 0);
        btns.addView(closeBtn, left);
        btns.addView(shareBtn, right);
        content.addView(btns, btnsLp);

        Dialog dialog = GlassDialog.create(host, chrome, content, false, 0.88f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ref[0] = dialog;
        dialog.show();
    }

    private void shareExportZip(DiagBundle.BundleResult result, String chooserTitle) {
        if (result.contentUri == null) {
            chrome.say(L10n.fmt("已保存到 %s", "已儲存至 %s", "Saved to %s", "%s に保存しました", "%s에 저장됨", result.displayPath));
            return;
        }
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(DiagBundle.MIME_ZIP);
            send.putExtra(Intent.EXTRA_STREAM, result.contentUri);
            send.putExtra(Intent.EXTRA_SUBJECT, result.fileName);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            host.startActivity(Intent.createChooser(send, chooserTitle));
        } catch (RuntimeException failed) {
            chrome.say(L10n.fmt("无法唤起分享，文件已保存在 %s", "無法開啟分享，檔案已儲存在 %s", "Could not open share sheet; file saved at %s", "共有画面を開けません。ファイルは %s に保存されています", "공유 창을 열 수 없습니다. 파일이 %s에 저장되었습니다", result.displayPath));
        }
    }

    private void showLogViewer() {
        if (host.isFinishing() || host.isDestroyed()) {
            return;
        }
        int titleColor = GlassDialog.titleColor(S);
        int bodyColor = S.light ? 0xFF1E293B : 0xFFE2E8F0;

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(18), chrome.dp(16), chrome.dp(18), chrome.dp(14));

        final Dialog[] ref = new Dialog[1];
        LinearLayout header = chrome.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(chrome.text(L10n.tr("运行日志", "執行日誌", "Runtime logs", "実行ログ", "실행 로그"), 16.5f, true, titleColor),
                chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String copyLabel = L10n.tr("复制诊断", "複製診斷", "Copy report", "診断をコピー", "진단 복사");
        TextView copyBtn = chrome.text(copyLabel, 13.5f, true, titleColor);
        copyBtn.setGravity(Gravity.CENTER);
        copyBtn.setPadding(chrome.dp(14), chrome.dp(6), chrome.dp(14), chrome.dp(6));
        GlassDialog.styleDialogSecondaryGray(chrome, S, copyBtn);
        copyBtn.setOnClickListener(v -> {
            copyBtn.setEnabled(false);
            copyBtn.setText(L10n.tr("采集中…", "擷取中…", "Collecting…", "収集中…", "수집 중…"));
            com.oshare.airdrop.AppExecutors.io().execute(() -> {
                String report = Diagnostics.buildClipboardReport(host);
                host.runOnUiThread(() -> {
                    try {
                        android.content.ClipboardManager cm =
                                host.getSystemService(android.content.ClipboardManager.class);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                    L10n.tr("OPAirDrop 诊断日志", "OPAirDrop 診斷日誌", "OPAirDrop diagnostics", "OPAirDrop 診断ログ", "OPAirDrop 진단 로그"), report));
                        }
                        copyBtn.setText(L10n.tr("已复制", "已複製", "Copied", "コピー済み", "복사됨"));
                    } catch (Throwable ignored) {
                        copyBtn.setText(L10n.tr("复制失败", "複製失敗", "Copy failed", "コピー失敗", "복사 실패"));
                    }
                    copyBtn.postDelayed(() -> {
                        copyBtn.setText(copyLabel);
                        copyBtn.setEnabled(true);
                    }, 1500L);
                });
            });
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.rightMargin = chrome.dp(8);
        header.addView(copyBtn, copyLp);

        TextView close = chrome.text(L10n.tr("关闭", "關閉", "Close", "閉じる", "닫기"), 13.5f, true, titleColor);
        close.setGravity(Gravity.CENTER);
        close.setPadding(chrome.dp(14), chrome.dp(6), chrome.dp(14), chrome.dp(6));
        GlassDialog.styleDialogSecondaryGray(chrome, S, close);
        close.setOnClickListener(v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
        });
        header.addView(close);
        content.addView(header);

        FrameLayout logBox = new FrameLayout(host);
        logBox.setBackground(GlassDialog.innerBoxBgWhite(chrome, S, 14));

        ScrollView scroller = new ScrollView(host);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setPadding(chrome.dp(12), chrome.dp(10), chrome.dp(20), chrome.dp(10));
        scroller.setClipToPadding(false);

        TextView logText = new TextView(host);
        logText.setText(L10n.tr("正在读取日志…", "正在讀取日誌…", "Loading logs…", "ログを読み込み中…", "로그를 불러오는 중…"));
        logText.setTextSize(11.5f);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextColor(bodyColor);
        logText.setLineSpacing(0f, 1.22f);
        logText.setTextIsSelectable(true);
        scroller.addView(logText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        logBox.addView(scroller, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        DraggableScrollThumbView thumb = new DraggableScrollThumbView(host, scroller, chrome, S);
        logBox.addView(thumb, new FrameLayout.LayoutParams(
                chrome.dp(20), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END));

        scroller.setOnScrollChangeListener((v, sx, sy, osx, osy) -> thumb.invalidate());
        logText.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> thumb.invalidate());

        content.addView(logBox, chrome.mm(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        ((LinearLayout.LayoutParams) logBox.getLayoutParams()).topMargin = chrome.dp(12);

        int h = (int) (host.getResources().getDisplayMetrics().heightPixels * 0.72f);
        Dialog dialog = GlassDialog.create(host, chrome, content, false, 0.90f, h);
        ref[0] = dialog;
        dialog.show();

        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            String text = Diagnostics.readRecentLogs(host);
            host.runOnUiThread(() -> {
                if (!dialog.isShowing()) {
                    return;
                }
                logText.setText(text.isEmpty()
                        ? L10n.tr("暂无日志记录。", "尚無日誌記錄。", "No log entries yet.", "ログ記録はありません。", "로그 기록이 없습니다.")
                        : text);
                scroller.post(() -> {
                    scroller.fullScroll(View.FOCUS_DOWN);
                    thumb.invalidate();
                });
            });
        });
    }

    /** 右侧四角圆润、带上下指示箭头且支持按住直接拖动的滚动滑块（高度 1.5×）。 */
    private static final class DraggableScrollThumbView extends View {
        private final ScrollView scroller;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path arrowPath = new android.graphics.Path();
        private final RectF thumbRect = new RectF();
        private final float thumbW;
        private final float padV;
        private final float arrowZone;
        private final float arrowHalfW;
        private final float arrowH;
        private final float minThumbH;
        private final float padRight;
        private final int idleColor;
        private final int activeColor;
        private boolean dragging;
        private float dragOffsetY;

        DraggableScrollThumbView(Context context, ScrollView scroller, Chrome chrome, Scheme S) {
            super(context);
            this.scroller = scroller;
            this.thumbW = chrome.dp(4.5f);
            this.padV = chrome.dp(6);
            this.arrowZone = chrome.dp(15);
            this.arrowHalfW = chrome.dp(3.4f);
            this.arrowH = chrome.dp(3.2f);
            this.minThumbH = chrome.dp(54); // 原 36dp × 1.5
            this.padRight = chrome.dp(5);
            this.idleColor = S.light ? 0x6664748B : 0x73CBD5E1;
            this.activeColor = S.light ? 0xA6334155 : 0xB3E2E8F0;
            paint.setStyle(Paint.Style.FILL);
            arrowPaint.setStyle(Paint.Style.STROKE);
            arrowPaint.setStrokeWidth(chrome.dp(1.4f));
            arrowPaint.setStrokeCap(Paint.Cap.ROUND);
            arrowPaint.setStrokeJoin(Paint.Join.ROUND);
            arrowPaint.setColor(idleColor);
        }

        private int scrollRange() {
            View child = scroller.getChildAt(0);
            if (child == null) {
                return 0;
            }
            return Math.max(0, child.getHeight() + scroller.getPaddingTop()
                    + scroller.getPaddingBottom() - scroller.getHeight());
        }

        private float trackTop() {
            return padV + arrowZone;
        }

        private float trackHeight() {
            return Math.max(1f, getHeight() - (padV + arrowZone) * 2f);
        }

        private boolean computeThumb() {
            int range = scrollRange();
            int viewH = getHeight();
            View child = scroller.getChildAt(0);
            if (range <= 0 || viewH <= 0 || child == null) {
                return false;
            }
            float trackH = trackHeight();
            int totalH = child.getHeight() + scroller.getPaddingTop() + scroller.getPaddingBottom();
            float baseH = trackH * scroller.getHeight() / (float) Math.max(1, totalH);
            float thumbH = Math.max(minThumbH, Math.min(trackH * 0.85f, baseH * 1.5f));
            float maxTravel = Math.max(1f, trackH - thumbH);
            float frac = Math.max(0f, Math.min(1f, scroller.getScrollY() / (float) range));
            float top = trackTop() + maxTravel * frac;
            float right = getWidth() - padRight;
            thumbRect.set(right - thumbW, top, right, top + thumbH);
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!computeThumb()) {
                return;
            }
            float cx = thumbRect.centerX();
            arrowPaint.setColor(dragging ? activeColor : idleColor);

            // 上指示箭头（∧）
            float upCy = padV + arrowZone * 0.45f;
            arrowPath.reset();
            arrowPath.moveTo(cx - arrowHalfW, upCy + arrowH * 0.5f);
            arrowPath.lineTo(cx, upCy - arrowH * 0.5f);
            arrowPath.lineTo(cx + arrowHalfW, upCy + arrowH * 0.5f);
            canvas.drawPath(arrowPath, arrowPaint);

            // 下指示箭头（∨）
            float dnCy = getHeight() - padV - arrowZone * 0.45f;
            arrowPath.reset();
            arrowPath.moveTo(cx - arrowHalfW, dnCy - arrowH * 0.5f);
            arrowPath.lineTo(cx, dnCy + arrowH * 0.5f);
            arrowPath.lineTo(cx + arrowHalfW, dnCy - arrowH * 0.5f);
            canvas.drawPath(arrowPath, arrowPaint);

            // 圆润滑块
            paint.setColor(dragging ? activeColor : idleColor);
            float r = thumbW / 2f;
            canvas.drawRoundRect(thumbRect, r, r, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int range = scrollRange();
            if (range <= 0) {
                return false;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (!computeThumb()) {
                        return false;
                    }
                    float y = event.getY();
                    if (y < trackTop()) {
                        scroller.smoothScrollBy(0, -Math.max(1, scroller.getHeight() / 2));
                        return true;
                    }
                    if (y > getHeight() - trackTop()) {
                        scroller.smoothScrollBy(0, Math.max(1, scroller.getHeight() / 2));
                        return true;
                    }
                    dragging = true;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    if (y >= thumbRect.top && y <= thumbRect.bottom) {
                        dragOffsetY = y - thumbRect.top;
                    } else {
                        dragOffsetY = thumbRect.height() / 2f;
                        scrollToThumbTop(y - dragOffsetY, range);
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging) {
                        scrollToThumbTop(event.getY() - dragOffsetY, range);
                        invalidate();
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        if (getParent() != null) {
                            getParent().requestDisallowInterceptTouchEvent(false);
                        }
                        invalidate();
                        return true;
                    }
                    break;
                default:
                    break;
            }
            return super.onTouchEvent(event);
        }

        private void scrollToThumbTop(float desiredTop, int range) {
            float trackH = trackHeight();
            float thumbH = thumbRect.height();
            float maxTravel = Math.max(1f, trackH - thumbH);
            float frac = Math.max(0f, Math.min(1f, (desiredTop - trackTop()) / maxTravel));
            scroller.scrollTo(0, Math.round(frac * range));
        }
    }

    // ------------------------------------------------------------ 更多（版本更新 + 加入群聊 + 关于）

    private View moreCard() {
        LinearLayout card = chrome.rowCard();

        TextView[] sub = new TextView[1];
        LinearLayout updateRow = chrome.featureRow(
                IconView.UPDATE,
                L10n.tr("版本更新", "版本更新", "Check for Updates", "アップデートを確認", "업데이트 확인"),
                L10n.fmt("当前 %s", "目前 %s", "Current: %s", "現在：%s", "현재 %s", currentVersion),
                chrome.rightChevron(), sub);
        updateLine = sub[0];
        chrome.addWrappingRow(card, updateRow);
        chrome.setRowAction(updateRow, true, Scheme.CORNERS_TOP, this::onUpdateRow);

        card.addView(chrome.divider(), chrome.insetDivider());

        LinearLayout groupRow = chrome.featureRow(
                IconView.GROUP_CHAT,
                L10n.tr("加入群聊", "加入群組", "Join Group Chat", "グループチャットに参加", "그룹 채팅 참여"),
                L10n.tr(
                        "欢迎进群测试反馈！",
                        "歡迎進群測試回饋！",
                        "Welcome to join for testing & feedback!",
                        "テストとフィードバックのご参加をお待ちしています！",
                        "테스트 및 피드백 참여를 환영합니다!"),
                chrome.rightChevron());
        chrome.addRow(card, groupRow, chrome.rowHeight());
        chrome.setRowAction(groupRow, true, null, this::openGroupChat);

        card.addView(chrome.divider(), chrome.insetDivider());

        LinearLayout aboutRow = chrome.featureRow(
                IconView.ABOUT,
                L10n.tr("关于 OPAirDrop", "關於 OPAirDrop", "About OPAirDrop", "OPAirDrop について", "OPAirDrop 정보"),
                L10n.tr(
                        "源代码、开源许可与开发者",
                        "原始碼、開源授權與開發者",
                        "Source code, open source licenses & developer",
                        "ソースコード・オープンソースライセンス・開発者",
                        "소스 코드, 오픈소스 라이선스 및 개발자"),
                chrome.rightChevron());
        chrome.addRow(card, aboutRow, chrome.rowHeight());
        chrome.setRowAction(aboutRow, true, Scheme.CORNERS_BOTTOM,
                () -> host.startActivity(new Intent(host, AboutActivity.class)));

        return card;
    }

    private void onUpdateRow() {
        if (newerRelease != null) {
            AppUpdater.showUpdateDialog(host, chrome, newerRelease, currentVersion);
            return;
        }
        checkForUpdate();
    }

    private void checkForUpdate() {
        if (checkingUpdate) {
            return;
        }
        checkingUpdate = true;
        newerRelease = null;
        if (updateLine != null) {
            updateLine.setText(L10n.tr("正在检查…", "正在檢查…", "Checking…", "確認中…", "확인 중…"));
        }
        AppExecutors.net().execute(() -> {
            AppUpdater.Release result = AppUpdater.fetchLatest(currentVersion);
            host.runOnUiThread(() -> settleUpdate(result));
        });
    }

    private void settleUpdate(AppUpdater.Release result) {
        checkingUpdate = false;
        if (host.isFinishing() || host.isDestroyed() || updateLine == null) {
            return;
        }
        if (result.problem != null) {
            updateLine.setText(L10n.fmt(
                    "检查失败：%s", "檢查失敗：%s", "Check failed: %s", "確認に失敗：%s", "확인 실패: %s",
                    result.problem));
            return;
        }
        if (result.tag == null) {
            updateLine.setText(L10n.tr("暂无新版本", "暫無新版本", "No updates available", "新しいバージョンはありません", "새 버전 없음"));
            return;
        }
        if (AppUpdater.newerThan(result.tag, currentVersion)) {
            newerRelease = result;
            updateLine.setText(L10n.fmt(
                    "发现新版本 %s（当前 %s），点此更新",
                    "發現新版本 %s（目前 %s），點此更新",
                    "New version %s available (current %s), tap to update",
                    "新バージョン %s（現在 %s）があります。タップして更新",
                    "새 버전 %s(현재 %s) 발견, 탭하여 업데이트",
                    result.tag, currentVersion));
            AppUpdater.showUpdateDialog(host, chrome, result, currentVersion);
            return;
        }
        updateLine.setText(L10n.fmt(
                "已是最新（%s）", "已是最新（%s）", "Up to date (%s)", "最新です（%s）", "최신 버전입니다(%s)",
                currentVersion));
    }

    private String versionName() {
        try {
            PackageInfo info = host.getPackageManager().getPackageInfo(
                    host.getPackageName(), PackageManager.PackageInfoFlags.of(0));
            return info.versionName == null ? "" : info.versionName;
        } catch (PackageManager.NameNotFoundException impossible) {
            return "";
        }
    }

    /** 优先带 FLAG_ACTIVITY_NEW_TASK 直接唤起手机 QQ（独立任务栈并交由系统决定跳转确认弹窗）；未安装时回退其他客户端或浏览器短链。 */
    private void openGroupChat() {
        try {
            Intent qqIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(GROUP_CHAT_QQ_URI))
                    .setPackage("com.tencent.mobileqq")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(qqIntent);
            return;
        } catch (ActivityNotFoundException ignored) {
            // 未安装手机 QQ，尝试其他支持 mqqapi 的客户端（如 TIM）
        }
        try {
            Intent otherIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(GROUP_CHAT_QQ_URI))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(otherIntent);
            return;
        } catch (ActivityNotFoundException ignored) {
            // 回退系统浏览器打开短链
        }
        try {
            Intent webIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(GROUP_CHAT_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(webIntent);
        } catch (ActivityNotFoundException noApp) {
            chrome.say(L10n.fmt(
                    "没有能打开链接的应用：%s",
                    "沒有可開啟連結的應用程式：%s",
                    "No app found to open link: %s",
                    "リンクを開けるアプリがありません：%s",
                    "링크를 열 수 있는 앱이 없습니다: %s",
                    GROUP_CHAT_URL));
        }
    }
}
