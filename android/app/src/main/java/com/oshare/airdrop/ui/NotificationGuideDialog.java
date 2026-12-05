package com.oshare.airdrop.ui;

import com.oshare.airdrop.Log;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 首次启动「流体云显示实时活动」与「横幅通知」引导弹窗。
 *
 * <p>Android 16/17 的 {@code POST_PROMOTED_NOTIFICATIONS} 属于特殊应用访问权限，ColorOS 的
 * 「横幅通知」则由系统通知管理维护——两者都没有系统原生的「允许/拒绝」运行时权限框。
 * 好在 ColorOS 17 上这两个开关正好落在同一个系统页（「通知管理 → OPAirDrop」），因此这里用一张
 * 与 {@link FeaturePage} 同配方的毛玻璃浮窗把两项的实时状态说清，用户点一次「前往开启」即可直达
 * 该页面一起打开。
 */
public final class NotificationGuideDialog {
    private static final String TAG = "OPAirDrop";
    private static final float SHEET_RADIUS_DP = 22f;
    private static final float SHEET_BLUR_RADIUS = 20f;
    private static final int SHEET_CONTROL_ALPHA = 0xBF;

    private NotificationGuideDialog() {}

    public static Dialog show(Activity host, Chrome chrome, boolean promotedOn, boolean bannerOn,
                       Runnable onLater, Runnable onOpenSettings) {
        Scheme S = chrome.scheme();
        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);

        int radius = chrome.dp(SHEET_RADIUS_DP);
        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));

        content.addView(chrome.text("开启流体云与横幅通知", 17, true, S.text));

        TextView intro = chrome.text(
                "为了在收到隔空投送邀请时及时弹出提醒，并在流体云展示实时传输进度，请在系统通知管理页打开以下两项：",
                13, false, S.textDim);
        intro.setLineSpacing(0f, 1.25f);
        content.addView(intro, chrome.margins(8, 0));

        LinearLayout items = chrome.column();
        GradientDrawable listBg = new GradientDrawable();
        listBg.setCornerRadius(chrome.dp(14));
        listBg.setColor((S.cardHi & 0x00FFFFFF) | SHEET_CONTROL_ALPHA << 24);
        items.setBackground(listBg);
        items.setPadding(chrome.dp(14), chrome.dp(4), chrome.dp(14), chrome.dp(4));

        items.addView(statusRow(chrome, S, "流体云显示实时活动",
                "在状态栏胶囊和流体云展示收发进度", promotedOn));
        items.addView(chrome.divider(), chrome.fixedDivider(0, 0));
        items.addView(statusRow(chrome, S, "横幅通知",
                "收到隔空投送邀请时在屏幕顶部弹出提醒", bannerOn));
        content.addView(items, chrome.margins(14, 0));

        LinearLayout actions = chrome.row();
        TextView later = chrome.ghostButton("稍后再说", view -> {
            dialog.dismiss();
            if (onLater != null) {
                onLater.run();
            }
        });
        TextView open = chrome.mainButton("前往开启", view -> {
            dialog.dismiss();
            if (onOpenSettings != null) {
                onOpenSettings.run();
            }
        });
        washControl(chrome, later, S.cardHi, 16);
        washControl(chrome, open, S.accent, 16);

        LinearLayout.LayoutParams laterLp = chrome.mm(0, chrome.dp(46), 1f);
        laterLp.rightMargin = chrome.dp(10);
        actions.addView(later, laterLp);
        actions.addView(open, chrome.mm(0, chrome.dp(46), 1f));
        content.addView(actions, chrome.margins(18, 0));

        FrameLayout card = new FrameLayout(host);
        GradientDrawable base = new GradientDrawable();
        base.setCornerRadius(radius);
        base.setColor(S.card);
        card.setBackground(base);

        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                card.removeOnAttachStateChangeListener(this);
                card.post(() -> installGlass(card, chrome, S));
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dialog.setContentView(card, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setOnCancelListener(d -> {
            if (onLater != null) {
                onLater.run();
            }
        });

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.45f);
            int width = (int) (host.getResources().getDisplayMetrics().widthPixels * 0.86f);
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        dialog.show();
        return dialog;
    }

    private static View statusRow(Chrome chrome, Scheme S, String title, String subtitle,
                                  boolean enabled) {
        LinearLayout row = chrome.row();
        row.setPadding(0, chrome.dp(10), 0, chrome.dp(10));

        LinearLayout textCol = chrome.column();
        textCol.addView(chrome.text(title, 14.5f, true, S.text));
        TextView sub = chrome.text(subtitle, 12, false, S.textDim);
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

    private static void installGlass(FrameLayout card, Chrome chrome, Scheme S) {
        int radius = chrome.dp(SHEET_RADIUS_DP);
        PanelGlass glass = PanelGlass.attach(card);
        if (glass == null) {
            Log.i(TAG, "notification guide glass: unavailable, solid background");
            return;
        }
        glass.corners(radius, radius);
        glass.radius(chrome.dp(SHEET_BLUR_RADIUS));
        card.setBackground(glass.drawable());

        GradientDrawable tint = new GradientDrawable();
        tint.setCornerRadius(radius);
        tint.setColor((S.navTint & 0x00FFFFFF) | 0x4D << 24);
        card.setForeground(tint);
    }

    private static void washControl(Chrome chrome, View control, int color, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor((color & 0x00FFFFFF) | SHEET_CONTROL_ALPHA << 24);
        control.setBackground(bg);
    }
}
