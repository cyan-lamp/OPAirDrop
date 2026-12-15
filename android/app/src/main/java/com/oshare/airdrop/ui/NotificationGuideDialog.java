package com.oshare.airdrop.ui;

import com.oshare.airdrop.L10n;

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

        content.addView(chrome.text(
                allOn
                        ? L10n.tr("通知与流体云", "通知與流體雲", "Notifications & Live Alerts", "通知と Live Alerts", "알림 및 Live Alerts")
                        : L10n.tr("开启流体云与横幅通知", "開啟流體雲與橫幅通知", "Enable Live Alerts & Banners", "Live Alerts とバナー通知を有効化", "Live Alerts 및 배너 알림 켜기"),
                17, true, titleColor));

        TextView intro = chrome.text(
                allOn
                        ? L10n.tr(
                                "流体云实时活动与横幅通知均已开启，如需调整提醒方式可前往系统通知管理页：",
                                "流體雲即時活動與橫幅通知均已開啟，如需調整提醒方式可前往系統通知管理頁：",
                                "Live Alerts and banner notifications are both enabled. You can adjust alert styles in system notification settings:",
                                "Live Alerts とバナー通知はどちらも有効です。通知スタイルはシステムの通知設定から変更できます：",
                                "Live Alerts와 배너 알림이 모두 켜져 있습니다. 알림 방식은 시스템 알림 설정에서 변경할 수 있습니다:")
                        : L10n.tr(
                                "为了在收到隔空投送邀请时及时弹出提醒，并在流体云展示实时传输进度，请在系统通知管理页打开以下两项：",
                                "為了在收到 AirDrop 邀請時及時彈出提醒，並在流體雲顯示即時傳輸進度，請在系統通知管理頁開啟以下兩項：",
                                "To get timely AirDrop invite pop-ups and live transfer progress in Live Alerts, enable these two options in system notification settings:",
                                "AirDrop の受信通知をすぐに表示し、Live Alerts で進捗を見るために、システム通知設定で以下の2項目をオンにしてください：",
                                "AirDrop 수신 요청을 즉시 표시하고 Live Alerts에서 전송 진행률을 보려면 시스템 알림 설정에서 아래 두 항목을 켜세요:"),
                13, false, subColor);
        intro.setLineSpacing(0f, 1.28f);
        content.addView(intro, chrome.margins(8, 0));

        LinearLayout items = chrome.column();
        items.setBackground(GlassDialog.innerBoxBgWhite(chrome, S, 14));
        items.setPadding(chrome.dp(14), chrome.dp(4), chrome.dp(14), chrome.dp(4));

        items.addView(statusRow(chrome, S, titleColor, subColor,
                L10n.tr("流体云显示实时活动", "流體雲顯示即時活動", "Live Alerts / Live Updates", "Live Alerts にライブ表示", "Live Alerts 실시간 표시"),
                L10n.tr("在状态栏胶囊和流体云展示收发进度", "在狀態列膠囊與流體雲顯示傳送進度", "Show transfer progress in status bar pill and Live Alerts", "ステータスバーと Live Alerts に送受信の進捗を表示", "상태 표시줄과 Live Alerts에 전송 진행률 표시"),
                promotedOn));
        items.addView(chrome.divider(), chrome.fixedDivider(0, 0));
        items.addView(statusRow(chrome, S, titleColor, subColor,
                L10n.tr("横幅通知", "橫幅通知", "Banner Notifications", "バナー通知", "배너 알림"),
                L10n.tr("收到隔空投送邀请时在屏幕顶部弹出提醒", "收到 AirDrop 邀請時於螢幕頂部彈出提醒", "Pop up at the top of the screen for incoming AirDrop invites", "AirDrop 受信時に画面上部へ通知を表示", "AirDrop 수신 시 화면 상단에 알림 팝업 표시"),
                bannerOn));
        content.addView(items, chrome.margins(14, 0));

        LinearLayout actions = chrome.row();
        final Dialog[] ref = new Dialog[1];
        TextView later = chrome.ghostButton(
                allOn
                        ? L10n.tr("关闭", "關閉", "Close", "閉じる", "닫기")
                        : L10n.tr("稍后再说", "稍後再說", "Later", "あとで", "나중에"),
                view -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            if (onLater != null) {
                onLater.run();
            }
        });
        TextView open = chrome.mainButton(
                allOn
                        ? L10n.tr("前往设置", "前往設定", "Open Settings", "設定を開く", "설정으로 이동")
                        : L10n.tr("前往开启", "前往開啟", "Enable Now", "設定へ進む", "켜러 가기"),
                view -> {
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

        Dialog dialog = GlassDialog.create(host, chrome, content, false, 0.86f,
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

        TextView badge = chrome.badge(
                enabled
                        ? L10n.tr("已开启", "已開啟", "On", "オン", "켜짐")
                        : L10n.tr("未开启", "未開啟", "Off", "オフ", "꺼짐"),
                enabled ? S.green : S.orange);
        badge.setGravity(Gravity.CENTER);
        row.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }
}
