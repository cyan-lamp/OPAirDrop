package com.oshare.airdrop.ui;

import android.app.Activity;
import android.app.Dialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 「通知与流体云」引导浮窗：自适应内容高度，复用 {@link GlassDialog} 统一深/浅色原生毛玻璃风格。
 */
public final class NotificationGuideDialog {

    private NotificationGuideDialog() {}

    public static Dialog show(Activity host, Chrome chrome, boolean promotedOn, boolean bannerOn,
                              Runnable onLater, Runnable onOpenSettings) {
        Scheme S = chrome.scheme();
        boolean allOn = promotedOn && bannerOn;
        int titleColor = GlassDialog.titleColor(S);
        int subColor = GlassDialog.subColor(S);

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));

        content.addView(chrome.text(allOn ? "通知与流体云" : "开启流体云与横幅通知", 17, true, titleColor));

        TextView intro = chrome.text(
                allOn
                        ? "流体云实时活动与横幅通知均已开启，如需调整提醒方式可前往系统通知管理页："
                        : "为了在收到隔空投送邀请时及时弹出提醒，并在流体云展示实时传输进度，请在系统通知管理页打开以下两项：",
                13, false, subColor);
        intro.setLineSpacing(0f, 1.28f);
        content.addView(intro, chrome.margins(8, 0));

        LinearLayout items = chrome.column();
        items.setBackground(GlassDialog.innerBoxBgWhite(chrome, S, 14));
        items.setPadding(chrome.dp(14), chrome.dp(4), chrome.dp(14), chrome.dp(4));

        items.addView(statusRow(chrome, S, titleColor, subColor, "流体云显示实时活动",
                "在状态栏胶囊和流体云展示收发进度", promotedOn));
        items.addView(chrome.divider(), chrome.fixedDivider(0, 0));
        items.addView(statusRow(chrome, S, titleColor, subColor, "横幅通知",
                "收到隔空投送邀请时在屏幕顶部弹出提醒", bannerOn));
        content.addView(items, chrome.margins(14, 0));

        LinearLayout actions = chrome.row();
        final Dialog[] ref = new Dialog[1];
        TextView later = chrome.ghostButton(allOn ? "关闭" : "稍后再说", view -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            if (onLater != null) {
                onLater.run();
            }
        });
        TextView open = chrome.mainButton(allOn ? "前往设置" : "前往开启", view -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            if (onOpenSettings != null) {
                onOpenSettings.run();
            }
        });
        GlassDialog.styleDialogSecondary(chrome, S, later);
        GlassDialog.styleDialogPrimary(chrome, S, open);

        int btnH = chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams laterLp = chrome.mm(0, btnH, 1f);
        laterLp.rightMargin = chrome.dp(GlassDialog.DIALOG_BUTTON_GAP_DP);
        actions.addView(later, laterLp);
        actions.addView(open, chrome.mm(0, btnH, 1f));
        content.addView(actions, chrome.margins(18, 0));

        Dialog dialog = GlassDialog.create(host, chrome, content, allOn, 0.86f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ref[0] = dialog;
        dialog.setOnCancelListener(d -> {
            if (onLater != null) {
                onLater.run();
            }
        });
        dialog.show();
        return dialog;
    }

    private static View statusRow(Chrome chrome, Scheme S, int titleColor, int subColor,
                                  String title, String subtitle, boolean enabled) {
        LinearLayout row = chrome.row();
        row.setPadding(0, chrome.dp(10), 0, chrome.dp(10));

        LinearLayout textCol = chrome.column();
        textCol.addView(chrome.text(title, 14.5f, true, titleColor));
        TextView sub = chrome.text(subtitle, 12, false, subColor);
        sub.setPadding(0, chrome.dp(2), 0, 0);
        textCol.addView(sub);

        LinearLayout.LayoutParams textLp = chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textLp.rightMargin = chrome.dp(10);
        row.addView(textCol, textLp);

        TextView badge = chrome.badge(enabled ? "已开启" : "未开启", enabled ? S.green : S.orange);
        badge.setGravity(Gravity.CENTER);
        row.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }
}
