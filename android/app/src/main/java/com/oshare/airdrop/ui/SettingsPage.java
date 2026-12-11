package com.oshare.airdrop.ui;

import com.oshare.airdrop.AboutActivity;
import com.oshare.airdrop.DiagBundle;
import com.oshare.airdrop.Diagnostics;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.SettingsScreen;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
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

    private final Activity host;
    private final Chrome chrome;
    private final Scheme S;
    private final LinearLayout body;

    private final Exception unreadable;
    private SettingsScreen screen;

    private TextView logLevelSubtitle;
    private TextView logLevelValue;
    private boolean exporting;

    public SettingsPage(Activity host, Chrome chrome) {
        this.host = host;
        this.chrome = chrome;
        this.S = chrome.scheme();
        this.body = chrome.pageBody();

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
        page.addView(chrome.sectionTitle("设置"));
        LinearLayout card = chrome.card();
        card.addView(chrome.text("设置读不出来", 16, true, S.text));
        TextView why = chrome.text(String.valueOf(failed.getMessage()), 13, false, S.red);
        why.setPadding(0, chrome.dp(6), 0, chrome.dp(6));
        card.addView(why);
        card.addView(chrome.caption(file.getAbsolutePath()));
        page.addView(card, chrome.margins(0, 16));

        TextView delete = chrome.mainButton("删除该文件并重试", view -> {
            if (file.delete() || !file.exists()) {
                host.recreate();
            } else {
                chrome.say("删不掉：" + file.getAbsolutePath());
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
        card.addView(chrome.text("旧的设置文件读不出来，已放到一边", 16, true, S.text));
        TextView why = chrome.text(
                "现在显示的是默认值。接收和发送都用默认值工作；原来那份文件没有被删除，"
                        + "它在下面这个路径下。", 13, false, S.textDim);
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

        body.addView(chrome.sectionTitle("诊断"), chrome.margins(6, 0));
        body.addView(logLevelCard(), chrome.margins(0, 12));
        body.addView(logFileCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle("关于"), chrome.margins(4, 0));
        body.addView(aboutCard(), chrome.margins(0, 16));
    }

    // ------------------------------------------------------------ 日志级别（ColorOS 同款紧凑浮窗）

    private View logLevelCard() {
        LinearLayout card = chrome.rowCard();
        String current = currentLogLevel();

        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        logLevelValue = chrome.text(current, 14, false, S.textDim);
        trailing.addView(logLevelValue);

        DoubleChevronView chevron = new DoubleChevronView(host, S.textDim);
        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                chrome.dp(14), chrome.dp(18));
        chevronLp.leftMargin = chrome.dp(6);
        trailing.addView(chevron, chevronLp);

        TextView[] subOut = new TextView[1];
        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON, "日志级别", describeLevel(current), trailing, subOut);
        logLevelSubtitle = subOut[0];
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> showLogLevelDropdown(card, row));
        return card;
    }

    private void showLogLevelDropdown(View anchor, View rowView) {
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

        int radius = chrome.dp(26);
        int titleColor = GlassDialog.titleColor(S);
        int dividerColor = S.light ? 0x1A000000 : 0x1AFFFFFF;
        int popupW = chrome.dp(178);
        int shadowPadX = chrome.dp(12);
        int shadowPadY = chrome.dp(6);

        // 日志级别浮窗：上下细高光 + 一层细淡柔边外阴影（外层预留阴影留白，且按 card 高度自适应测量）。
        FrameLayout card = GlassDialog.newBlurCard(host);
        card.setBackground(null);
        card.setForeground(GlassDialog.popupEdgeForeground(
                radius, host.getResources().getDisplayMetrics().density, S.light));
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

        LinearLayout list = chrome.column();
        list.setPadding(0, chrome.dp(4), 0, chrome.dp(4));

        // 保持「日志级别」整行按压高亮不消失，直到浮窗关闭动画结束时一并淡出。
        GradientDrawable rowHighlight = new GradientDrawable();
        rowHighlight.setCornerRadius(chrome.dp(22));
        rowHighlight.setColor(S.ripple);
        rowHighlight.setAlpha(255);
        if (rowView != null) {
            rowView.setForeground(rowHighlight);
        }

        String current = currentLogLevel();
        Runnable closePopup = () -> {
            if (dismissing[0]) {
                return;
            }
            dismissing[0] = true;
            shadowHost.animate()
                    .alpha(0f)
                    .scaleX(0.90f)
                    .scaleY(0.90f)
                    .setDuration(140)
                    .setInterpolator(new AccelerateInterpolator(1.3f))
                    .setUpdateListener(anim -> {
                        if (rowView != null) {
                            rowHighlight.setAlpha(Math.round(255f * (1f - anim.getAnimatedFraction())));
                            rowView.invalidateDrawable(rowHighlight);
                        }
                    })
                    .withEndAction(() -> {
                        if (rowView != null) {
                            rowView.setForeground(null);
                        }
                        if (popup.isShowing()) {
                            popup.dismiss();
                        }
                    })
                    .start();
        };
        closeRef[0] = closePopup;

        for (int i = 0; i < LOG_ORDER.length; i++) {
            if (i > 0) {
                View div = new View(host);
                div.setBackgroundColor(dividerColor);
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, chrome.dp(0.6f)));
                // 半透明分割线与左侧文字左对齐（18dp）。
                divLp.leftMargin = chrome.dp(18);
                divLp.rightMargin = chrome.dp(18);
                list.addView(div, divLp);
            }
            String opt = LOG_ORDER[i];
            boolean selected = opt.equals(current);

            LinearLayout item = chrome.row();
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(chrome.dp(18), chrome.dp(12), chrome.dp(16), chrome.dp(12));

            String label = "debug".equals(opt) ? "debug（默认）" : opt;
            TextView tv = chrome.text(label, 15f, selected, titleColor);
            item.addView(tv, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView check = chrome.text(selected ? "✓" : "", 15.5f, true, titleColor);
            item.addView(check);

            item.setOnClickListener(v -> {
                applyLogLevel(opt);
                closePopup.run();
            });
            chrome.pressable(item);
            list.addView(item);
        }

        GlassDialog.installBlur(host, card, S, radius);
        card.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        shadowHost.addView(sideShadow);
        shadowHost.addView(card);

        int estHeight = chrome.dp(196);
        boolean openUp = loc[1] + estHeight > screenH - chrome.dp(32);

        shadowHost.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                shadowHost.removeOnAttachStateChangeListener(this);
                shadowHost.postOnAnimation(() -> {
                    shadowHost.setPivotX(shadowPadX + popupW);
                    shadowHost.setPivotY(openUp ? Math.max(shadowPadY, shadowHost.getHeight() - shadowPadY) : shadowPadY);
                    shadowHost.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(170)
                            .setInterpolator(new DecelerateInterpolator(1.8f))
                            .start();
                });
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        popup.setContentView(shadowHost, new ViewGroup.LayoutParams(
                popupW + shadowPadX * 2, ViewGroup.LayoutParams.WRAP_CONTENT));

        Window window = popup.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.gravity = Gravity.TOP | Gravity.START;
            // 右对齐贴着「日志级别」右侧选项区展开（扣除外层阴影留白，卡片位置不变）。
            lp.x = Math.max(chrome.dp(4), loc[0] + anchorWidth - popupW - shadowPadX);
            lp.y = (openUp
                    ? Math.max(chrome.dp(24), loc[1] + anchorHeight - estHeight)
                    : loc[1]) - shadowPadY;
            lp.width = popupW + shadowPadX * 2;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(lp);
        }

        popup.setOnDismissListener(d -> {
            if (rowView != null) {
                rowView.setForeground(null);
            }
        });
        popup.show();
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
            chrome.say("日志级别已切换为 " + chosen);
        } catch (IOException failed) {
            chrome.say("保存失败：" + failed.getMessage());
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
            case "off": return "关闭文件日志，不写盘";
            case "error": return "仅记录错误";
            case "info": return "记录常规流程与错误";
            default: return "记录全部细节（默认）";
        }
    }

    /** 类似 ColorOS 设置项右侧的静态上下双箭头（∧ ∨）。 */
    static final class DoubleChevronView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();

        DoubleChevronView(Context context, int color) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            paint.setStrokeWidth(Math.max(2f, w * 0.11f));
            float cx = w / 2f;
            // 收窄张开角度、拉大上下两箭头顶点间距
            float dx = w * 0.22f;
            float dy = h * 0.19f;
            float topTip = h * 0.12f;
            float botTip = h * 0.88f;

            path.reset();
            path.moveTo(cx - dx, topTip + dy);
            path.lineTo(cx, topTip);
            path.lineTo(cx + dx, topTip + dy);
            path.moveTo(cx - dx, botTip - dy);
            path.lineTo(cx, botTip);
            path.lineTo(cx + dx, botTip - dy);
            canvas.drawPath(path, paint);
        }
    }

    // ------------------------------------------------------------ 日志文件（独立成卡，查看/导出）

    private View logFileCard() {
        LinearLayout card = chrome.card();
        card.addView(chrome.text("日志与诊断包", 16, true, S.text));

        TextView sub = chrome.caption("默认存在应用私有目录（保留 7 天）；支持压缩导出全部运行日志，或一键生成含守护与内核信息的脱敏诊断包。");
        sub.setPadding(0, chrome.dp(4), 0, chrome.dp(14));
        card.addView(sub);

        LinearLayout actions = chrome.row();
        TextView viewBtn = chrome.ghostButton("查看日志", v -> showLogViewer());
        TextView exportBtn = chrome.ghostButton("导出日志", v -> exportLogs());
        GlassDialog.styleGhost(chrome, S, viewBtn, 999);
        GlassDialog.styleGhost(chrome, S, exportBtn, 999);

        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        right.setMargins(chrome.dp(8), 0, 0, 0);
        actions.addView(viewBtn, left);
        actions.addView(exportBtn, right);
        card.addView(actions);

        TextView bundleBtn = chrome.mainButton("一键导出脱敏诊断包", v -> exportDiagnosticBundle());
        bundleBtn.setPadding(chrome.dp(16), chrome.dp(11), chrome.dp(16), chrome.dp(11));
        bundleBtn.setTextSize(14);
        GlassDialog.stylePrimary(chrome, S, bundleBtn, 999);
        LinearLayout.LayoutParams bundleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bundleLp.topMargin = chrome.dp(8);
        card.addView(bundleBtn, bundleLp);
        return card;
    }

    private void exportDiagnosticBundle() {
        if (exporting) {
            return;
        }
        exporting = true;
        chrome.say("正在采集并打包脱敏诊断包…");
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
                    chrome.say("诊断包导出失败：" + failed.getMessage());
                });
            }
        });
    }

    private void showExportReadyDialog(DiagBundle.BundleResult result, boolean diagnosticBundle) {
        if (host.isFinishing() || host.isDestroyed()) {
            chrome.say((diagnosticBundle ? "已导出诊断包：" : "已导出运行日志：") + result.displayPath);
            return;
        }
        int titleColor = GlassDialog.titleColor(S);
        int subColor = GlassDialog.subColor(S);

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(20), chrome.dp(18), chrome.dp(20), chrome.dp(16));
        content.addView(chrome.text(
                diagnosticBundle ? "脱敏诊断包已导出" : "运行日志已导出",
                16.5f, true, titleColor));

        String summary;
        if (diagnosticBundle) {
            String dmesgNote = result.rootOk
                    ? (result.hasDmesg ? "含内核 dmesg" : "内核无异常记录")
                    : "未获 Root，跳过内核与守护日志";
            String daemonNote = result.daemonLogCount > 0
                    ? (" + " + result.daemonLogCount + " 份守护日志")
                    : "";
            summary = "已自动去除 MAC / IP / SSID / 设备名等个人标识。\n"
                    + "内容：环境快照 + 脱敏配置 + " + result.logCount + " 份运行日志"
                    + daemonNote + " + " + dmesgNote
                    + "（" + Explains.bytes(result.totalBytes) + "）";
        } else {
            summary = "已将最近 " + result.logCount + " 份运行日志压缩打包（原始未脱敏，适合本地排查，"
                    + Explains.bytes(result.totalBytes) + "）。";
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

        TextView closeBtn = chrome.ghostButton("完成", v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
        });
        TextView shareBtn = chrome.mainButton("立即分享", v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            shareExportZip(result, diagnosticBundle ? "分享脱敏诊断包" : "分享运行日志");
        });
        shareBtn.setPadding(chrome.dp(16), chrome.dp(11), chrome.dp(16), chrome.dp(11));
        shareBtn.setTextSize(14);
        GlassDialog.styleGhost(chrome, S, closeBtn, 999);
        GlassDialog.stylePrimary(chrome, S, shareBtn, 999);

        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        right.setMargins(chrome.dp(8), 0, 0, 0);
        btns.addView(closeBtn, left);
        btns.addView(shareBtn, right);
        content.addView(btns, btnsLp);

        Dialog dialog = GlassDialog.create(host, chrome, content, true, 0.88f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ref[0] = dialog;
        dialog.show();
    }

    private void shareExportZip(DiagBundle.BundleResult result, String chooserTitle) {
        if (result.contentUri == null) {
            chrome.say("已保存到 " + result.displayPath);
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
            chrome.say("无法唤起分享，文件已保存在 " + result.displayPath);
        }
    }

    private void exportLogs() {
        if (exporting) {
            return;
        }
        exporting = true;
        chrome.say("正在压缩导出运行日志…");
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            try {
                DiagBundle.BundleResult result = Diagnostics.exportLogsZip(host);
                host.runOnUiThread(() -> {
                    exporting = false;
                    if (result.logCount <= 0) {
                        chrome.say("暂无可导出的运行日志");
                    } else {
                        showExportReadyDialog(result, false);
                    }
                });
            } catch (IOException | RuntimeException failed) {
                host.runOnUiThread(() -> {
                    exporting = false;
                    chrome.say("日志导出失败：" + failed.getMessage());
                });
            }
        });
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
        header.addView(chrome.text("运行日志", 16.5f, true, titleColor),
                chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView copyBtn = chrome.text("复制诊断", 13.5f, true, titleColor);
        copyBtn.setGravity(Gravity.CENTER);
        copyBtn.setPadding(chrome.dp(14), chrome.dp(6), chrome.dp(14), chrome.dp(6));
        GradientDrawable copyBg = new GradientDrawable();
        copyBg.setCornerRadius(chrome.dp(999));
        copyBg.setColor(S.light ? 0xE6FFFFFF : 0xE65A5A5A);
        copyBtn.setBackground(copyBg);
        copyBtn.setTextColor(titleColor);
        copyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        copyBtn.setOnClickListener(v -> {
            copyBtn.setEnabled(false);
            copyBtn.setText("采集中…");
            com.oshare.airdrop.AppExecutors.io().execute(() -> {
                String report = Diagnostics.buildClipboardReport(host);
                host.runOnUiThread(() -> {
                    try {
                        android.content.ClipboardManager cm =
                                host.getSystemService(android.content.ClipboardManager.class);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                    "OPAirDrop 诊断日志", report));
                        }
                        copyBtn.setText("已复制");
                    } catch (Throwable ignored) {
                        copyBtn.setText("复制失败");
                    }
                    copyBtn.postDelayed(() -> {
                        copyBtn.setText("复制诊断");
                        copyBtn.setEnabled(true);
                    }, 1500L);
                });
            });
        });
        chrome.pressable(copyBtn);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.rightMargin = chrome.dp(8);
        header.addView(copyBtn, copyLp);

        TextView close = chrome.text("关闭", 13.5f, true, titleColor);
        close.setGravity(Gravity.CENTER);
        close.setPadding(chrome.dp(14), chrome.dp(6), chrome.dp(14), chrome.dp(6));
        // 运行日志右上角关闭按钮：全圆角胶囊，浅色 10% 透明 #FFFFFF、深色 10% 透明 #5A5A5A
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setCornerRadius(chrome.dp(999));
        closeBg.setColor(S.light ? 0xE6FFFFFF : 0xE65A5A5A);
        close.setBackground(closeBg);
        close.setTextColor(titleColor);
        close.setTypeface(Typeface.DEFAULT_BOLD);
        close.setOnClickListener(v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
        });
        chrome.pressable(close);
        header.addView(close);
        content.addView(header);

        FrameLayout logBox = new FrameLayout(host);
        logBox.setBackground(GlassDialog.innerBoxBgWhite(chrome, S, 14));

        ScrollView scroller = new ScrollView(host);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setPadding(chrome.dp(12), chrome.dp(10), chrome.dp(20), chrome.dp(10));
        scroller.setClipToPadding(false);

        TextView logText = new TextView(host);
        logText.setText("正在读取日志…");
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
        Dialog dialog = GlassDialog.create(host, chrome, content, true, 0.90f, h);
        ref[0] = dialog;
        dialog.show();

        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            String text = Diagnostics.readRecentLogs(host);
            host.runOnUiThread(() -> {
                if (!dialog.isShowing()) {
                    return;
                }
                logText.setText(text.isEmpty() ? "暂无日志记录。" : text);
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

    // ------------------------------------------------------------ 关于

    private View aboutCard() {
        LinearLayout card = chrome.rowCard();
        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON, "关于 OPAirDrop", "源代码与许可、开发者、版本更新",
                chrome.text("›", 20, true, S.textDim));
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL,
                () -> host.startActivity(new Intent(host, AboutActivity.class)));
        return card;
    }
}
