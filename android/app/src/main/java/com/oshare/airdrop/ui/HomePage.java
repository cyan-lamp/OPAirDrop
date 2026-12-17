package com.oshare.airdrop.ui;

import com.oshare.airdrop.L10n;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.hook.Lsp;
import com.oshare.airdrop.MainActivity;
import com.oshare.airdrop.Native;
import com.oshare.airdrop.receive.Notices;
import com.oshare.airdrop.ReceiveService;
import com.oshare.airdrop.net.DriverSetup;
import com.oshare.airdrop.net.HotspotState;
import com.oshare.airdrop.net.RootInfo;
import com.oshare.airdrop.SendActivity;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * 首页：一眼看完「这台设备现在是什么状况」。
 *
 * <p># 三块，从上到下
 *
 * <p>传输两张卡（发送文件 / 接收文件）、环境一张卡（root 权限）、设备信息六行。最上面那张开
 * 场白卡片已经拿掉：它说的是「这个应用是什么」，而打开应用的人已经知道了——它占掉的正好是
 * 第一屏最贵的那块位置。现在页首直接就是「传输」分组标题。
 *
 * <p># 为什么收发挨在一起、root 单列在环境
 *
 * <p>接收文件原先在「环境」里，和发送文件分在两处——可收发本是一件事的两面，人打开这一页
 * 要先同时看到「我要发」和「我在收」。于是接收挪到传输板块、紧跟发送下面，用分隔线分开；
 * 环境板块让位给 root 权限，它回答的是「这台机器给没给 root、是谁给的」，是这一个 app 能否
 * 装驱动的前提，和收发不是一个层面。
 *
 * <p># 这一页只回答问题，不放开关
 *
 * <p>开关会改行为，而这里每一行说的都是「刚刚发生了什么」。把两者放在同一页，人就会以为那
 * 一行是按钮，或者以为那个按钮只是状态。改行为的东西全在「功能」页。
 */
public final class HomePage {
    /**
     * 本次构建编译时对齐的 ABI。
     *
     * <p>与库自报的数字比一次：APK 里的 {@code .so} 比调用它的 Java 旧时，这两个数就会不
     * 相等。这一步要在第一次结构化调用之前完成——两个数字是一句诊断，段错误不是。
     *
     * <p>数字本身在 {@link Native#ABI_VERSION}。这里原本也写着一个 2，于是库升到 3 的时候
     * 它没跟着动，接收端拒绝启动并报「库的 ABI 是 3，本版需要 2」——明明是新的库，却说它旧。
     */
    private static final int EXPECTED_ABI = Native.ABI_VERSION;

    private final Activity host;
    private final Chrome chrome;
    private final Scheme S;
    private final Listener listener;
    /** root 探测结束后用来重画那一行；由 MainActivity 传进来（就是 refresh）。 */
    private final Runnable onRootChecked;

    public HomePage(Activity host, Chrome chrome, Listener listener, Runnable onRootChecked) {
        this.host = host;
        this.chrome = chrome;
        this.S = chrome.scheme();
        this.listener = listener;
        this.onRootChecked = onRootChecked;
    }

    public View view() {
        LinearLayout body = chrome.pageBody();

        if (DriverSetup.driverUpdateAvailable(host)) {
            body.addView(driverUpdateCard(), chrome.margins(6, 12));
        }

        // 6dp：题头自己只有 8dp 下留白、没有上留白，直接贴着滚动容器的 4dp 顶边会顶到导航
        // 胶囊下沿上。不是 16——那是原来那张开场白卡片的间距，一张 48dp 高的卡片才需要那么多。
        body.addView(chrome.sectionTitle(L10n.tr("传输", "傳輸", "Transfer", "転送", "전송")), chrome.margins(6, 0));
        body.addView(sendCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("环境", "環境", "Environment", "環境", "환경")));
        body.addView(envCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("设备信息", "裝置資訊", "Device Info", "デバイス情報", "기기 정보")));
        body.addView(devCard(), chrome.margins(0, 16));

        return chrome.scroller(body);
    }

    /** 覆盖升级后检测到内核仍运行旧版驱动时，在首页顶部给出轻量跳转提示，更新完成后自动消失。 */
    private View driverUpdateCard() {
        LinearLayout card = chrome.rowCard();
        TextView pill = chrome.statusPill(L10n.tr("去更新", "去更新", "Update", "更新", "업데이트"), S.accent);
        LinearLayout row = chrome.featureRow(
                IconView.UPDATE,
                L10n.tr("检测到新版内核驱动", "偵測到新版核心驅動", "New Kernel Driver Available", "新しいカーネルドライバを検出", "새 커널 드라이버 감지됨"),
                L10n.tr(
                        "点击前往功能页一键更新（自动卸旧装新）",
                        "點選前往功能頁一鍵更新（自動卸舊裝新）",
                        "Tap to open Features and update in one tap",
                        "タップして機能タブでワンタップ更新",
                        "기능 탭으로 이동해 원터치로 업데이트"),
                pill);
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> {
            if (host instanceof MainActivity) {
                ((MainActivity) host).openFeatureTab();
            }
        });
        return card;
    }

    /**
     * 发送入口：整个应用被打开的理由，所以排在最前。
     *
     * <p># 这一行和系统分享面板进的是同一页
     *
     * <p>两条路的区别只在「手上有没有文件」：从别的应用分享过来时，文件已经在 intent 里；
     * 从这里点进去时，人只有「我要发点东西」这个念头。所以这里不塞任何 data，就让
     * {@link SendActivity} 自己先弹出选择器——判断只有一处，不会出现「分享进来的和点进来
     * 的不是同一页」这种两套逻辑。空手进去时那一页也知道该怎么开场。
     */
    private View sendCard() {
        LinearLayout card = chrome.rowCard();
        LinearLayout row = chrome.featureRow(
                IconView.SEND,
                L10n.tr("发送文件", "傳送檔案", "Send Files", "ファイルを送信", "파일 보내기"),
                L10n.tr("选文件，发给附近 Apple 设备", "選擇檔案，傳送至附近 Apple 裝置", "Pick files to share with nearby Apple devices", "ファイルを選んで近くの Apple デバイスへ送信", "파일을 선택해 근처 Apple 기기로 전송"),
                chrome.rightChevron());
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_TOP, () -> {
            android.content.Intent send = new android.content.Intent(host, SendActivity.class);
            try {
                host.startActivity(send);
            } catch (Throwable unavailable) {
                // 起不来只可能是这一版的清单里没有它。说清楚，而不是什么都不发生。
                chrome.say(L10n.fmt(
                        "发送页打不开：%s", "無法開啟傳送頁：%s", "Cannot open send screen: %s",
                        "送信画面を開けません：%s", "전송 화면을 열 수 없습니다: %s", unavailable));
            }
        });

        card.addView(chrome.divider(), chrome.insetDivider());
        TextView[] receiveSubOut = new TextView[1];
        LinearLayout receiveRow = chrome.featureRow(
                IconView.RECEIVE,
                L10n.tr("接收文件", "接收檔案", "Receive Files", "ファイルを受信", "파일 받기"),
                receiveSubtitle(), buildReceiveTrailing(), receiveSubOut);
        receiveSub = receiveSubOut[0];
        if (receiveSub != null) {
            receiveSub.setFontFeatureSettings("tnum");
        }
        chrome.addRow(card, receiveRow, chrome.rowHeight());
        chrome.setRowAction(receiveRow, true, Scheme.CORNERS_BOTTOM,
                () -> showReceiveModePopup(receiveRow));

        receiveRow.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                receiveRowAttached = true;
                updateReceiveRow();
                scheduleReceiveTick();
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                receiveRowAttached = false;
                RECEIVE_TICKER.removeCallbacks(receiveTick);
            }
        });
        return card;
    }

    private static final Handler RECEIVE_TICKER = new Handler(Looper.getMainLooper());
    private TextView receiveStatusText;
    private TextView receiveSub;
    private boolean receiveRowAttached;

    private final Runnable receiveTick = new Runnable() {
        @Override
        public void run() {
            if (!receiveRowAttached) {
                return;
            }
            updateReceiveRow();
            scheduleReceiveTick();
        }
    };

    /** 接收文件行右侧：状态文字（所有人 / 接收关闭）+ 统一上下展开双箭头。 */
    private LinearLayout buildReceiveTrailing() {
        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        receiveStatusText = chrome.text(receiveStatusLabel(), 13.5f, false, S.textDim);
        receiveStatusText.setPadding(0, 0, chrome.dp(4), 0);
        trailing.addView(receiveStatusText);
        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chevronLp.gravity = Gravity.CENTER_VERTICAL;
        trailing.addView(chrome.doubleChevron(), chevronLp);
        return trailing;
    }

    private boolean isReceiveOn() {
        return !HotspotState.active(host) && ReceiveService.listening(host);
    }

    private String receiveStatusLabel() {
        return isReceiveOn()
                ? L10n.tr("所有人", "所有人", "Everyone", "すべての人", "모든 사람")
                : L10n.tr("接收关闭", "關閉接收", "Off", "オフ", "끔");
    }

    private String receiveSubtitle() {
        if (!isReceiveOn()) {
            return L10n.tr("不可被 Apple 设备发现", "無法被 Apple 裝置發現", "Not discoverable by Apple devices", "Apple デバイスから検出されません", "Apple 기기에서 검색되지 않음");
        }
        long left = ReceiveService.remaining(host);
        if (left > 0L) {
            long totalSecs = (left + 999L) / 1000L;
            String mmss = String.format(Locale.US, "%02d : %02d", totalSecs / 60L, totalSecs % 60L);
            return L10n.fmt(
                    "%s 后将关闭接收",
                    "%s 後將關閉接收",
                    "Turning off in %s",
                    "%s 後に受信をオフにします",
                    "%s 후 수신 꺼짐",
                    mmss);
        }
        if (left < 0L) {
            return L10n.tr("传输完成后将关闭接收", "傳輸完成後將關閉接收", "Will turn off after transfer finishes", "転送完了後に受信をオフにします", "전송 완료 후 수신 꺼짐");
        }
        return L10n.tr("可被附近 Apple 设备发现", "可被附近 Apple 裝置發現", "Discoverable by nearby Apple devices", "近くの Apple デバイスから検出可能", "근처 Apple 기기에서 검색 가능");
    }

    private void updateReceiveRow() {
        if (receiveStatusText != null) {
            receiveStatusText.setText(receiveStatusLabel());
        }
        if (receiveSub != null) {
            receiveSub.setText(receiveSubtitle());
        }
    }

    private void scheduleReceiveTick() {
        RECEIVE_TICKER.removeCallbacks(receiveTick);
        if (!receiveRowAttached || !isReceiveOn()) {
            return;
        }
        long left = ReceiveService.remaining(host);
        if (left <= 0L) {
            return;
        }
        long rem = left % 1000L;
        long delay = (rem == 0L ? 1000L : rem) + 25L;
        RECEIVE_TICKER.postDelayed(receiveTick, delay);
    }

    private void applyReceiveMode(boolean enableEveryone) {
        if (enableEveryone) {
            if (HotspotState.active(host)) {
                updateReceiveRow();
                com.oshare.airdrop.net.CoexArbiter.requestResolve(host, () -> {
                    if (!HotspotState.active(host)) {
                        enableReceiveNow();
                    }
                });
                return;
            }
            enableReceiveNow();
        } else {
            ReceiveService.setManual(host, false);
            ReceiveService.apply(host);
            updateReceiveRow();
            RECEIVE_TICKER.removeCallbacks(receiveTick);
            chrome.say(L10n.tr("接收文件已关闭", "接收檔案已關閉", "Receiving turned off", "受信をオフにしました", "파일 수신이 꺼졌습니다"));
        }
    }

    private void enableReceiveNow() {
        ReceiveService.enable(host, ReceiveService.DEFAULT_WINDOW_MINUTES);
        ReceiveService.poke(host);
        boolean coreReady = Notices.ensure(host);
        String gap = Notices.gap(host);
        if (coreReady && !Notices.visualReady(host) && Notices.unseenVisual(host)
                && host instanceof MainActivity) {
            ((MainActivity) host).showNotificationGuide();
        }
        updateReceiveRow();
        scheduleReceiveTick();
        chrome.say(gap == null
                ? L10n.tr(
                        "接收文件已开启（10 分钟自动关闭）",
                        "接收檔案已開啟（10 分鐘後自動關閉）",
                        "Receiving on (turns off automatically in 10 min)",
                        "受信をオンにしました（10分後に自動オフ）",
                        "파일 수신이 켜졌습니다(10분 후 자동 종료)")
                : L10n.fmt(
                        "接收已开启，但%s",
                        "接收已開啟，但%s",
                        "Receiving is on, but %s",
                        "受信はオンですが、%s",
                        "수신이 켜졌으나 %s",
                        gap));
    }

    /** 点击首页「接收文件」行弹出的毛玻璃悬浮选项窗：所有人（10分钟） / 接收关闭。 */
    private void showReceiveModePopup(View anchor) {
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int anchorW = anchor.getWidth();
        int anchorH = anchor.getHeight();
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
        int bodyColor = S.textDim;
        int dividerColor = S.light ? 0x1A000000 : 0x1AFFFFFF;
        int popupW = chrome.dp(256);
        int shadowPadX = chrome.dp(12);
        int shadowPadY = chrome.dp(6);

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

        GradientDrawable rowHighlight = new GradientDrawable();
        rowHighlight.setCornerRadii(new float[]{
                0, 0, 0, 0,
                chrome.dp(22), chrome.dp(22), chrome.dp(22), chrome.dp(22)});
        rowHighlight.setColor(S.ripple);
        rowHighlight.setAlpha(255);
        anchor.setForeground(rowHighlight);

        boolean currentlyOn = isReceiveOn();

        GlassDialog.OptionPopupList list = GlassDialog.newOptionList(host, S, shadowHost, false);
        list.setPadding(0, chrome.dp(4), 0, chrome.dp(4));

        Runnable closePopup = () -> {
            if (dismissing[0]) {
                return;
            }
            dismissing[0] = true;
            list.stopMotion();
            shadowHost.animate()
                    .alpha(0f)
                    .scaleX(0.90f)
                    .scaleY(0.90f)
                    .setDuration(140)
                    .setInterpolator(new AccelerateInterpolator(1.3f))
                    .setUpdateListener(anim -> {
                        rowHighlight.setAlpha(Math.round(255f * (1f - anim.getAnimatedFraction())));
                        anchor.invalidateDrawable(rowHighlight);
                    })
                    .withEndAction(() -> {
                        anchor.setForeground(null);
                        if (popup.isShowing()) {
                            popup.dismiss();
                        }
                    })
                    .start();
        };
        closeRef[0] = closePopup;

        boolean[] values = {true, false};
        String[] labels = {
            L10n.tr("所有人（10分钟）", "所有人（10分鐘）", "Everyone for 10 Minutes", "すべての人（10分間）", "모든 사람(10분 동안)"),
            L10n.tr("接收关闭", "關閉接收", "Receiving Off", "受信しない", "수신 끔")
        };
        String[] descs = {
            L10n.tr("可被附近 Apple 设备发现", "可被附近 Apple 裝置發現", "Discoverable by nearby Apple devices", "近くの Apple デバイスから検出可能", "근처 Apple 기기에서 검색 가능"),
            L10n.tr("不可被 Apple 设备发现", "無法被 Apple 裝置發現", "Not discoverable by Apple devices", "Apple デバイスから検出されません", "Apple 기기에서 검색되지 않음")
        };

        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                View div = new View(host);
                div.setBackgroundColor(dividerColor);
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, chrome.dp(0.6f)));
                divLp.leftMargin = chrome.dp(18);
                divLp.rightMargin = chrome.dp(18);
                list.addView(div, divLp);
            }
            boolean opt = values[i];
            boolean selected = (opt == currentlyOn);

            LinearLayout item = chrome.row();
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(chrome.dp(18), chrome.dp(12), chrome.dp(16), chrome.dp(12));

            LinearLayout textCol = chrome.column();
            TextView tv = chrome.text(labels[i], 15f, selected, titleColor);
            TextView sub = chrome.text(descs[i], 12f, false, bodyColor);
            sub.setFontFeatureSettings("tnum");
            sub.setPadding(0, chrome.dp(3), 0, 0);
            sub.setLineSpacing(chrome.dp(2), 1f);
            textCol.addView(tv);
            textCol.addView(sub);
            item.addView(textCol, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView check = chrome.text(selected ? "✓" : "", 15.5f, true, S.accent);
            check.setPadding(chrome.dp(10), 0, 0, 0);
            item.addView(check);

            list.addOption(item, () -> {
                applyReceiveMode(opt);
                closePopup.run();
            });
        }

        GlassDialog.installBlur(host, card, S, radius);
        card.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        shadowHost.addView(sideShadow);
        shadowHost.addView(card);

        int estHeight = chrome.dp(150);
        boolean openUp = loc[1] + estHeight > screenH - chrome.dp(32);

        shadowHost.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                shadowHost.removeOnAttachStateChangeListener(this);
                shadowHost.postOnAnimation(() -> {
                    shadowHost.setPivotX(shadowPadX + popupW);
                    shadowHost.setPivotY(openUp
                            ? Math.max(shadowPadY, shadowHost.getHeight() - shadowPadY)
                            : shadowPadY);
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

        int dragPadX = chrome.dp(20);
        int dragPadY = chrome.dp(18);
        FrameLayout dragHost = GlassDialog.wrapPopupForDrag(host, shadowHost, dragPadX, dragPadY, closePopup);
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
            lp.x = Math.max(chrome.dp(4), loc[0] + anchorW - popupW - shadowPadX) - dragPadX;
            lp.y = (openUp
                    ? Math.max(chrome.dp(24), loc[1] + anchorH - estHeight)
                    : loc[1]) - shadowPadY - dragPadY;
            lp.width = popupW + (shadowPadX + dragPadX) * 2;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            window.setAttributes(lp);
        }
        chrome.trackDialog(popup);
        popup.show();
    }

    /**
     * 环境一行：root 权限。
     *
     * <p>接收端已经挪到传输板块、和发送文件挨在一起了；互传那一行早在脱离一加互传时删掉。
     * 这一张卡现在只剩一个问题：机器给没给 root、是谁给的。
     *
     * <p>第一次进来时探测还没跑完，先显示「检测中」占位；{@link RootInfo#probe} 在后台线程查完
     * 会回调 {@link #onRootChecked} 重画这一行。之后用进程内缓存，不再反复起 su 弹授权。
     */
    private View envCard() {
        LinearLayout card = chrome.rowCard();

        // 「通知与流体云」常驻环境板块顶部，方便随时核对实时活动/横幅状态或跳转系统通知页。
        boolean notifAllowed = Notices.allowed(host);
        boolean visualReady = notifAllowed && Notices.visualReady(host);
        String visualPillText;
        int visualPillColor;
        String visualSub;
        if (!notifAllowed) {
            visualPillText = L10n.tr("未开启", "未開啟", "Off", "オフ", "꺼짐");
            visualPillColor = S.orange;
            visualSub = L10n.tr(
                    "点此开启通知权限",
                    "點此開啟通知權限",
                    "Tap to allow notifications",
                    "タップして通知を許可",
                    "탭하여 알림 허용");
        } else if (!visualReady) {
            boolean hasPromoted = Notices.promoted(host);
            boolean hasBanner = Notices.banner(host);
            String shortGap = Notices.shortVisualGap(host);
            visualPillText = shortGap == null ? L10n.tr("未开启", "未開啟", "Off", "オフ", "꺼짐") : shortGap;
            visualPillColor = S.orange;
            if (!hasPromoted && !hasBanner) {
                visualSub = L10n.tr(
                        "点此开启流体云与横幅",
                        "點此開啟流體雲與橫幅",
                        "Tap to enable alerts",
                        "タップして表示をオン",
                        "탭하여 알림 표시 켜기");
            } else if (!hasPromoted) {
                visualSub = L10n.tr(
                        "点此开启实时活动",
                        "點此開啟即時活動",
                        "Tap to enable Live Alerts",
                        "リアルタイム表示をオン",
                        "실시간 활동 켜기");
            } else {
                visualSub = L10n.tr(
                        "点此开启横幅通知",
                        "點此開啟橫幅通知",
                        "Tap to enable banners",
                        "バナー通知をオン",
                        "배너 알림 켜기");
            }
        } else {
            visualPillText = L10n.tr("已开启", "已開啟", "On", "オン", "켜짐");
            visualPillColor = S.accent;
            visualSub = L10n.tr(
                    "流体云与横幅已开启",
                    "流體雲與橫幅已開啟",
                    "Live Alerts & banners on",
                    "Live Alerts・バナー有効",
                    "실시간·배너 알림 켜짐");
        }
        TextView visualStatus = chrome.statusLabel(visualPillText, visualPillColor);
        TextView[] visualSubOut = new TextView[1];
        LinearLayout visualRow = chrome.featureRow(
                IconView.BELL,
                L10n.tr("通知与流体云", "通知與流體雲", "Notifications & Live Alerts", "通知と Live Alerts", "알림 및 Live Alerts"),
                visualSub, visualStatus, visualSubOut);
        if (visualSubOut[0] != null) {
            visualSubOut[0].setMaxLines(1);
            visualSubOut[0].setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        chrome.addRow(card, visualRow, chrome.rowHeight());
        chrome.setRowAction(visualRow, true, Scheme.CORNERS_TOP, () -> {
            if (host instanceof MainActivity) {
                ((MainActivity) host).showNotificationGuide(visualRow);
            } else {
                Notices.openNotificationDisplay(host);
            }
        });
        card.addView(chrome.divider(), chrome.insetDivider());

        // LSPosed 框架一行：流体云那一刀跑在 SystemUI 进程里，它的作用域勾没勾全直接
        // 决定卡片听不听话——这是环境的一部分，和 root 排在一起。
        chrome.addRow(card, lspRow(false), chrome.rowHeight());
        card.addView(chrome.divider(), chrome.insetDivider());

        RootInfo.Snapshot root = RootInfo.get();
        String pill;
        int pillColor;
        String subtitle;
        if (!root.checked) {
            pill = L10n.tr("检测中", "偵測中", "Checking", "確認中", "확인 중");
            pillColor = S.gray;
            subtitle = L10n.tr("正在读取 root 授权状态", "正在讀取 root 授權狀態", "Checking root access status", "root 権限の状態を確認中", "root 권한 상태 확인 중");
        } else if (root.granted) {
            pill = L10n.tr("已获取", "已取得", "Granted", "許可済み", "허용됨");
            pillColor = S.accent;
            subtitle = root.manager.isEmpty()
                    ? L10n.tr("已获得 root 授权", "已取得 root 授權", "Root access granted", "root 権限を取得済み", "root 권한을 얻었습니다")
                    : root.manager + (root.version.isEmpty() ? "" : " · " + root.version);
        } else {
            pill = L10n.tr("未获取", "未取得", "Denied", "未許可", "미허용");
            pillColor = S.red;
            subtitle = L10n.tr("请在管理器授予 root 权限", "請在管理器授予 root 權限", "Grant root access in your root manager", "マネージャーで root 権限を許可してください", "관리자 앱에서 root 권한을 허용하세요");
        }
        TextView rootStatus = chrome.statusLabel(pill, pillColor);
        TextView[] rootSubOut = new TextView[1];
        LinearLayout rootRow = chrome.featureRow(
                IconView.TERMINAL,
                L10n.tr("root 权限", "root 權限", "Root Access", "root 権限", "root 권한"),
                subtitle, rootStatus, rootSubOut);
        chrome.addRow(card, rootRow, chrome.rowHeight());
        Runnable applyRootInPlace = () -> {
            RootInfo.Snapshot latest = RootInfo.get();
            if (!latest.checked) {
                chrome.setStatusLabel(rootStatus, L10n.tr("检测中", "偵測中", "Checking", "確認中", "확인 중"), S.gray);
                if (rootSubOut[0] != null) {
                    rootSubOut[0].setText(L10n.tr("正在读取 root 授权状态", "正在讀取 root 授權狀態", "Checking root access status", "root 権限の状態を確認中", "root 권한 상태 확인 중"));
                }
            } else if (latest.granted) {
                chrome.setStatusLabel(rootStatus, L10n.tr("已获取", "已取得", "Granted", "許可済み", "허용됨"), S.accent);
                if (rootSubOut[0] != null) {
                    rootSubOut[0].setText(latest.manager.isEmpty()
                            ? L10n.tr("已获得 root 授权", "已取得 root 授權", "Root access granted", "root 権限を取得済み", "root 권한을 얻었습니다")
                            : latest.manager + (latest.version.isEmpty() ? "" : " · " + latest.version));
                }
            } else {
                chrome.setStatusLabel(rootStatus, L10n.tr("未获取", "未取得", "Denied", "未許可", "미허용"), S.red);
                if (rootSubOut[0] != null) {
                    rootSubOut[0].setText(L10n.tr("请在管理器授予 root 权限", "請在管理器授予 root 權限", "Grant root access in your root manager", "マネージャーで root 権限を許可してください", "관리자 앱에서 root 권한을 허용하세요"));
                }
            }
        };
        chrome.setRowAction(rootRow, true, Scheme.CORNERS_BOTTOM, () -> {
            chrome.say(L10n.tr("正在重新检测 root 权限", "正在重新偵測 root 權限", "Re-checking root access", "root 権限を再確認しています", "root 권한을 다시 확인하는 중"));
            RootInfo.probe(host, applyRootInPlace);
        });

        // 没测过就起一次；测过了但显示「未获取」也允许点行重测，这里不自动重跑。
        if (!root.checked) {
            RootInfo.probe(host, applyRootInPlace);
        }
        return card;
    }

    /**
     * LSPosed 框架一行。三态，全部从 {@link Lsp} 的缓存现读：
     *
     * <ul>
     *   <li>框架在且作用域齐全：绿胶囊「已生效」，副标题是框架版本和我们的 API 版本——
     *       这两样回答「hook 环境是否就绪」，比一句「正常」有用。</li>
     *   <li>框架在但作用域缺：橙胶囊「作用域未齐」，行可按——走 LSPosed 官方的
     *       {@code requestScope}，框架自己弹确认框，批下来 scope 事件会重画这一行。</li>
     *   <li>框架不在/未启用：灰胶囊「未连接」。LSPosed 的服务只对它认得的模块开放，
     *       连不上就说明框架没装、模块没启用，或者框架还没下发凭据。</li>
     *   </ul>
     */
    private View lspRow(boolean top) {
        boolean ready = Lsp.framework() && Lsp.scoped();
        String pill;
        int pillColor;
        String subtitle;
        if (Lsp.framework()) {
            if (Lsp.scoped()) {
                pill = L10n.tr("已生效", "已生效", "Active", "有効", "활성");
                pillColor = S.accent;
                subtitle = Lsp.versionLine();
            } else {
                pill = L10n.tr("作用域未齐", "作用域未齊", "Scope Incomplete", "スコープ不足", "범위 미완료");
                pillColor = S.orange;
                subtitle = L10n.tr("点这里向 LSPosed 申请作用域", "點此向 LSPosed 申請作用域", "Tap to request LSPosed module scope", "タップして LSPosed にスコープを申請", "탭하여 LSPosed 범위 요청");
            }
        } else {
            pill = L10n.tr("未连接", "未連線", "Inactive", "未接続", "미연결");
            pillColor = S.gray;
            subtitle = L10n.tr("未检测到 LSPosed 框架，或模块尚未启用", "未偵測到 LSPosed 框架，或模組尚未啟用", "LSPosed framework not detected or module disabled", "LSPosed 未検出、またはモジュールが無効です", "LSPosed 프레임워크가 감지되지 않았거나 모듈이 꺼져 있습니다");
        }

        TextView lspStatus = chrome.statusLabel(pill, pillColor);
        LinearLayout row = chrome.featureRow(
                IconView.SHIELD,
                L10n.tr("LSPosed 框架", "LSPosed 框架", "LSPosed Framework", "LSPosed フレームワーク", "LSPosed 프레임워크"),
                subtitle, lspStatus);
        chrome.setRowAction(row, true, top ? Scheme.CORNERS_TOP : null, () -> {
            if (Lsp.framework()) {
                if (Lsp.scoped()) {
                    Lsp.refresh();
                    chrome.say(Lsp.scoped()
                            ? L10n.fmt("LSPosed 作用域齐全：%s", "LSPosed 作用域齊全：%s", "LSPosed scope ready: %s", "LSPosed スコープ適用済み：%s", "LSPosed 범위 정상: %s", Lsp.versionLine())
                            : L10n.tr("作用域有变化，点这行重新申请", "作用域有變更，點此行重新申請", "Scope changed; tap again to request", "スコープが変更されました。再度タップしてください", "범위가 변경되었습니다. 다시 탭하여 요청하세요"));
                } else {
                    Lsp.requestScope();
                    chrome.say(L10n.tr("已向 LSPosed 申请作用域，请在弹窗里确认", "已向 LSPosed 申請作用域，請在彈窗中確認", "Requested scope from LSPosed; please confirm in the dialog", "LSPosed にスコープを申請しました。ダイアログで確認してください", "LSPosed에 범위를 요청했습니다. 팝업에서 확인하세요"));
                }
            } else {
                chrome.say(L10n.tr("未检测到 LSPosed 框架", "未偵測到 LSPosed 框架", "LSPosed framework not detected", "LSPosed フレームワークが見つかりません", "LSPosed 프레임워크가 감지되지 않았습니다"));
            }
        });
        return row;
    }

    private static volatile String cachedWifiChip;

    /**
     * 设备信息八行：型号、处理器、WiFi 芯片、版本号、内核、ColorOS、Android、安全补丁。
     *
     * <p>八行纯展示，不挂按压高亮（2026-11-25 按用户要求去掉）：它们没有点击动作，
     * 按下去没反应的高亮反而让人以为界面出了错。
     */
    private View devCard() {
        LinearLayout card = chrome.rowCard();

        TextView model = value();
        TextView soc = value();
        TextView wifiChip = value();
        TextView build = value();
        TextView kernel = value();
        TextView coloros = value();
        TextView android = value();
        TextView patch = value();

        fillDeviceInfo(model, soc, build, coloros, android, patch);
        fillWifiChip(wifiChip);
        fillKernel(kernel);

        TextView[] values = {model, soc, wifiChip, build, kernel, coloros, android, patch};
        String[] titles = {
            L10n.tr("设备型号", "裝置型號", "Device Model", "デバイスモデル", "기기 모델"),
            L10n.tr("处理器", "處理器", "Processor", "プロセッサ", "프로세서"),
            L10n.tr("WiFi 芯片", "WiFi 晶片", "WiFi Chip", "WiFi チップ", "WiFi 칩"),
            L10n.tr("版本号", "版本號", "Build Number", "ビルド番号", "빌드 번호"),
            L10n.tr("内核版本", "核心版本", "Kernel Version", "カーネルバージョン", "커널 버전"),
            L10n.tr("ColorOS 版本", "ColorOS 版本", "ColorOS Version", "ColorOS バージョン", "ColorOS 버전"),
            L10n.tr("Android 版本", "Android 版本", "Android Version", "Android バージョン", "Android 버전"),
            L10n.tr("安全补丁", "安全性修補程式", "Security Patch", "セキュリティパッチ", "보안 패치")
        };
        int[] icons = {IconView.PHONE, IconView.CHIP, IconView.RADAR, IconView.CARD,
                IconView.KERNEL, IconView.COLOROS, IconView.ANDROID, IconView.PATCH};

        for (int i = 0; i < titles.length; i++) {
            LinearLayout row = chrome.deviceRow(icons[i], titles[i], values[i]);
            // 八行都用「最小 66」而不是「正好 66」：内核那一行折行时不该被裁掉下半截。
            chrome.addWrappingRow(card, row);
            if (i < titles.length - 1) {
                card.addView(chrome.divider(), chrome.insetDivider());
            }
        }
        return card;
    }

    // -------------------------------------------------------------- 内容

    private TextView value() {
        return chrome.text("—", 13.5f, false, S.textDim);
    }

    /** 接收端那句话；库没加载时把原因顶上来，比「未开始」有用得多。 */
    private String listenState() {
        int abi;
        try {
            abi = Native.abiVersion();
        } catch (Throwable failed) {
            return L10n.fmt("库没有加载：%s", "程式庫未載入：%s", "Library not loaded: %s", "ライブラリ未読み込み：%s", "라이브러리 로드 실패: %s", failed);
        }
        if (abi != EXPECTED_ABI) {
            return L10n.fmt(
                    "库的 ABI 是 %d，本版需要 %d",
                    "程式庫 ABI 為 %d，本版需要 %d",
                    "Library ABI is %d, expected %d",
                    "ライブラリの ABI は %d ですが %d が必要です",
                    "라이브러리 ABI가 %d입니다(필요: %d)",
                    abi, EXPECTED_ABI);
        }
        if (HotspotState.active(host)) {
            return L10n.tr("请先关闭热点以使用隔空投送", "請先關閉熱點以使用 AirDrop", "Turn off Hotspot first to use AirDrop", "AirDrop を使うにはホットスポットをオフにしてください", "AirDrop을 사용하려면 먼저 핫스팟을 꺼 주세요");
        }
        if (!listener.last().isEmpty()) {
            return listener.last();
        }
        // 没有正在发生的事，而接收端在跑、却缺一条权限：这句话要压在 `state()` 上面。
        // `state()` 说的是端口在不在听，人问的是「东西为什么没来」——这两句话在权限缺着的
        // 时候指的是完全不同的事实，而只有第二句是他需要的。
        if (ReceiveService.listening(host)) {
            String gap = Notices.gap(host);
            if (gap != null) {
                return gap;
            }
        }
        return listener.state();
    }

    /**
     * 五行来自公开 API 和两次反射读系统属性。
     *
     * <p>{@code ro.vendor.oplus.market.name} 是市场名（「一加 13」），比 {@code Build.MODEL}
     * 的设备代号好认；ColorOS 版本没有公开 API，只能反射 {@code SystemProperties}——和
     * {@code getprop} 读的是同一份数据，但不起进程、不要 root。
     *
     * <p>参数名没有一个叫 {@code android}：那会把这个文件里每一处 {@code android.os.Build}
     * 都解析成一个局部变量，而编译器只会说「找不到符号 os」。
     */
    private void fillDeviceInfo(TextView model, TextView soc, TextView build, TextView coloros,
                                TextView androidVersion, TextView patch) {
        setInfo(model, firstNonEmpty(
                sysProp("ro.vendor.oplus.market.name"), android.os.Build.MODEL));
        setInfo(soc, detectSoc());
        setInfo(build, android.os.Build.DISPLAY);
        setInfo(coloros, sysProp("ro.build.version.oplusrom"));
        setInfo(androidVersion, android.os.Build.VERSION.RELEASE);
        setInfo(patch, android.os.Build.VERSION.SECURITY_PATCH);
    }

    /** 处理器型号：优先读 {@code ro.soc.model} / {@code Build.SOC_MODEL}，常见高通型号附带易读名。 */
    private static String detectSoc() {
        String raw = sysProp("ro.soc.model");
        if (raw.isEmpty() && android.os.Build.VERSION.SDK_INT >= 31) {
            raw = android.os.Build.SOC_MODEL == null ? "" : android.os.Build.SOC_MODEL.trim();
        }
        if (raw.isEmpty() || "unknown".equalsIgnoreCase(raw)) {
            raw = firstNonEmpty(sysProp("ro.board.platform"), android.os.Build.HARDWARE);
        }
        String upper = raw.trim().toUpperCase(Locale.US);
        switch (upper) {
            case "SM8750":
                return L10n.tr(
                        "骁龙 8 至尊版 (SM8750)", "驍龍 8 至尊版 (SM8750)",
                        "Snapdragon 8 Elite (SM8750)", "Snapdragon 8 Elite (SM8750)",
                        "Snapdragon 8 Elite (SM8750)");
            case "SM8850":
                return L10n.tr(
                        "骁龙 8 至尊版 Gen 5 (SM8850)", "驍龍 8 至尊版 Gen 5 (SM8850)",
                        "Snapdragon 8 Elite Gen 5 (SM8850)", "Snapdragon 8 Elite Gen 5 (SM8850)",
                        "Snapdragon 8 Elite Gen 5 (SM8850)");
            case "SM8650":
                return L10n.tr(
                        "骁龙 8 Gen 3 (SM8650)", "驍龍 8 Gen 3 (SM8650)",
                        "Snapdragon 8 Gen 3 (SM8650)", "Snapdragon 8 Gen 3 (SM8650)",
                        "Snapdragon 8 Gen 3 (SM8650)");
            case "SM8550":
                return L10n.tr(
                        "骁龙 8 Gen 2 (SM8550)", "驍龍 8 Gen 2 (SM8550)",
                        "Snapdragon 8 Gen 2 (SM8550)", "Snapdragon 8 Gen 2 (SM8550)",
                        "Snapdragon 8 Gen 2 (SM8550)");
            case "SM8735":
                return L10n.tr(
                        "骁龙 8s Gen 4 (SM8735)", "驍龍 8s Gen 4 (SM8735)",
                        "Snapdragon 8s Gen 4 (SM8735)", "Snapdragon 8s Gen 4 (SM8735)",
                        "Snapdragon 8s Gen 4 (SM8735)");
            case "SM8635":
                return L10n.tr(
                        "骁龙 8s Gen 3 (SM8635)", "驍龍 8s Gen 3 (SM8635)",
                        "Snapdragon 8s Gen 3 (SM8635)", "Snapdragon 8s Gen 3 (SM8635)",
                        "Snapdragon 8s Gen 3 (SM8635)");
            case "SM8475":
                return L10n.tr(
                        "骁龙 8+ Gen 1 (SM8475)", "驍龍 8+ Gen 1 (SM8475)",
                        "Snapdragon 8+ Gen 1 (SM8475)", "Snapdragon 8+ Gen 1 (SM8475)",
                        "Snapdragon 8+ Gen 1 (SM8475)");
            case "SM8450":
                return L10n.tr(
                        "骁龙 8 Gen 1 (SM8450)", "驍龍 8 Gen 1 (SM8450)",
                        "Snapdragon 8 Gen 1 (SM8450)", "Snapdragon 8 Gen 1 (SM8450)",
                        "Snapdragon 8 Gen 1 (SM8450)");
            default:
                return raw.trim();
        }
    }

    /**
     * WiFi 芯片型号：优先免 root 扫描 {@code /sys/module/}；若 SELinux 拦截且已授权 root，
     * 后台执行一次单次缓存的 PCIe / 模块探测，不阻塞主线程。
     */
    private void fillWifiChip(TextView view) {
        String cached = cachedWifiChip;
        if (cached != null && !cached.isEmpty()) {
            setInfo(view, cached);
            return;
        }
        String fast = detectWifiChipNoRoot();
        if (!fast.isEmpty()) {
            cachedWifiChip = fast;
            setInfo(view, fast);
            return;
        }
        if (RootInfo.get().granted) {
            view.setText("…");
            Thread t = new Thread(() -> {
                String probed = detectWifiChipRoot();
                if (!probed.isEmpty()) {
                    cachedWifiChip = probed;
                }
                view.post(() -> setInfo(view, probed));
            }, "wifi-chip-probe");
            t.setDaemon(true);
            t.start();
        } else {
            setInfo(view, "");
        }
    }

    private static String detectWifiChipNoRoot() {
        try {
            String[] mods = new java.io.File("/sys/module").list();
            if (mods != null) {
                for (String m : mods) {
                    String mapped = mapWifiModule(m);
                    if (!mapped.isEmpty()) {
                        return mapped;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        String prop = firstNonEmpty(sysProp("ro.vendor.wlan.chip"), sysProp("vendor.wlan.chip"));
        if (!prop.isEmpty()) {
            return prop;
        }
        return "";
    }

    private static String detectWifiChipRoot() {
        try {
            Process p = new ProcessBuilder("su", "-c",
                    "for d in /sys/bus/pci/devices/*; do "
                            + "c=$(cat \"$d/class\" 2>/dev/null); "
                            + "case \"$c\" in 0x0280*) "
                            + "echo PCI:$(cat \"$d/vendor\" 2>/dev/null):$(cat \"$d/device\" 2>/dev/null); "
                            + "esac; done; "
                            + "ls /sys/module 2>/dev/null | grep -E '^(qca_cld3_|bcmdhd|wlan_drv_gen4m|mt79)' | head -n 1")
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
            String out = sb.toString();
            String pci = "";
            String mod = "";
            for (String line : out.split("\n")) {
                String s = line.trim();
                if (s.startsWith("PCI:")) {
                    pci = s.substring(4).toLowerCase(Locale.US);
                } else if (!s.isEmpty()) {
                    mod = s;
                }
            }
            if (pci.contains("17cb") && pci.contains("110e")) {
                return mod.isEmpty() ? "Qualcomm WCN7851" : "Qualcomm WCN7851 (" + mod.replace("qca_cld3_", "") + ")";
            }
            if (pci.contains("17cb") && pci.contains("1107")) {
                return mod.isEmpty() ? "Qualcomm WCN7850" : "Qualcomm WCN7850 (" + mod.replace("qca_cld3_", "") + ")";
            }
            if (!mod.isEmpty()) {
                String mapped = mapWifiModule(mod);
                if (!mapped.isEmpty()) {
                    return mapped;
                }
            }
            if (!pci.isEmpty()) {
                return "PCI " + pci;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String mapWifiModule(String mod) {
        if (mod == null || mod.isEmpty()) return "";
        switch (mod) {
            case "qca_cld3_peach_v2": return "Qualcomm WCN7851 (peach_v2)";
            case "qca_cld3_peach":    return "Qualcomm WCN7851 (peach)";
            case "qca_cld3_kiwi_v2":  return "Qualcomm WCN7850 (kiwi_v2)";
            case "qca_cld3_kiwi":     return "Qualcomm WCN7850 (kiwi)";
            case "qca_cld3_qca6750":  return "Qualcomm WCN6750 (qca6750)";
            case "qca_cld3_qca6490":  return "Qualcomm WCN6856 (qca6490)";
            case "qca_cld3_adrastea": return "Qualcomm Adrastea";
            case "qca_cld3_wlan":     return "Qualcomm WLAN (qca_cld3_wlan)";
            case "bcmdhd":            return "Broadcom (bcmdhd)";
            default:
                if (mod.startsWith("qca_cld3_")) {
                    return "Qualcomm (" + mod.substring("qca_cld3_".length()) + ")";
                }
                if (mod.startsWith("wlan_drv_gen4m") || mod.startsWith("mt79")) {
                    return "MediaTek (" + mod + ")";
                }
                return "";
        }
    }

    /**
     * 内核版本，直接问 {@code uname(2)}。
     *
     * <p>整串 release 都印出来（{@code 6.6.118-android15-8-g9bc34d5b0c79-...}）：前面几位是
     * 内核版本，后面那段是厂商的构建标记，出问题时要的正是后面那段。
     */
    private void fillKernel(TextView view) {
        try {
            setInfo(view, android.system.Os.uname().release);
        } catch (Throwable unreadable) {
            view.setText(L10n.tr("未知", "未知", "Unknown", "不明", "알 수 없음"));
        }
    }

    private static void setInfo(TextView view, String text) {
        view.setText(text == null || text.isEmpty()
                ? L10n.tr("未知", "未知", "Unknown", "不明", "알 수 없음")
                : text);
    }

    private static String firstNonEmpty(String first, String second) {
        return first != null && !first.isEmpty() ? first : (second == null ? "" : second);
    }

    private static String sysProp(String key) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            return (String) properties.getMethod("get", String.class).invoke(null, key);
        } catch (Throwable restricted) {
            return "";
        }
    }
}
