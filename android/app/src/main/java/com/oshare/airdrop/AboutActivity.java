package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.IconView;
import com.oshare.airdrop.ui.RealtimeBlurView;
import com.oshare.airdrop.ui.Scheme;
import com.oshare.airdrop.ui.UiPrefs;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 关于：源码、开源许可、开发作者与版本更新。
 */
public final class AboutActivity extends Activity {
    /** 源码仓库。行里显示的就是它，点一下交给浏览器。 */
    private static final String REPO = "https://github.com/cyan-lamp/OPAirDrop";
    /** 开发作者酷安主页。 */
    private static final String AUTHOR_UID = "5052885";
    private static final String AUTHOR_URL = "https://www.coolapk.com/u/" + AUTHOR_UID;

    private Chrome chrome;
    private Scheme S;
    private boolean lightMode;
    private ScrollView pageScroll;

    /** 供应用内浮窗（GlassDialog）复用的纯净捕获根，不包含顶部模糊视图，杜绝嵌套递归。 */
    public View blurRoot() {
        return pageScroll;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        App.syncLocale(this);

        lightMode = UiPrefs.isLightMode(this);
        S = Scheme.of(this, lightMode);
        UiPrefs.applySystemBars(this, S);
        chrome = new Chrome(this, S);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(S.bg);
        root.setClipChildren(false);

        LinearLayout body = chrome.pageBody();

        body.addView(chrome.sectionTitle(L10n.tr("开源项目", "開源專案", "Open Source", "オープンソース", "오픈소스")), chrome.margins(8, 0));
        body.addView(projectCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("开发作者", "開發作者", "Developer", "開発者", "개발자")));
        body.addView(authorCard(), chrome.margins(0, 16));

        com.oshare.airdrop.ui.BounceScrollView scroll = chrome.scroller(body);
        scroll.setHorizontalBounceEnabled(true);
        pageScroll = scroll;
        scroll.setClipToPadding(false);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int diameter = measureTopCapsuleHeight(chrome, S);
        RealtimeBlurView frostVeil = S.useBlur
                ? createTopFrostVeil(this, chrome, lightMode, scroll) : null;
        if (frostVeil != null) {
            root.addView(frostVeil, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));
        }

        View header = buildGlassHeader(this, chrome, lightMode, scroll,
                L10n.tr("关于", "關於", "About", "このアプリについて", "정보"), diameter);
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
                syncTopFrostVeil(frostVeil, topMargin, diameter);
                scroll.setPadding(0, topMargin + diameter + chrome.dp(14), 0, bars.bottom + chrome.dp(24));
            } else {
                header.setPadding(0, bars.top, 0, 0);
                int barH = chrome.dp(S.isMaterial3() ? 64 : 56);
                if (frostVeil != null) {
                    syncTopFrostVeil(frostVeil, bars.top, barH);
                }
                scroll.setPadding(0, bars.top + barH + chrome.dp(8), 0, bars.bottom + chrome.dp(24));
            }
            return insets;
        });
        setContentView(root);
    }

    /** 关于页 & 开源许可页共用顶部全宽渐隐霜面（与主界面顶部渐隐霜面参数一致，随滚动淡入）。 */
    static RealtimeBlurView createTopFrostVeil(Activity host, Chrome chrome,
                                               boolean lightMode, ScrollView scroll) {
        Scheme S = chrome.scheme();
        RealtimeBlurView veil = new RealtimeBlurView(host);
        veil.setCaptureRoot(scroll);
        veil.setFill(S.bg);
        veil.setBlurRadius(RealtimeBlurView.RADIUS_26PX);
        veil.setSheen(lightMode ? 0x1FFFFFFF : 0x26FFFFFF);
        veil.setGlassLift(lightMode ? 8 : 0);
        veil.setOpacity(255);
        veil.setTint((S.navTint & 0x00FFFFFF) | 0x4D << 24);
        veil.setLiquidGlass(S.isLiquid());
        veil.setCornerRadius(0f);
        veil.setBackingEnabled(false);
        veil.setFrostStrength(0f);
        scroll.setTag(veil);
        float fadeSpan = Math.max(1f, chrome.dp(24));
        scroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
            float t = Math.min(1f, Math.max(0f, sy / fadeSpan));
            veil.setFrostStrength(t);
        });
        return veil;
    }

    static void syncTopFrostVeil(RealtimeBlurView veil, int topMargin, int diameter) {
        if (veil == null || diameter <= 0) {
            return;
        }
        int veilH = Math.round(topMargin + diameter * 2.25f);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) veil.getLayoutParams();
        if (lp.height != veilH) {
            lp.height = veilH;
            veil.setLayoutParams(lp);
        }
        if (veilH > 0) {
            veil.setVerticalFade((topMargin + diameter) / (float) veilH, 1f);
        }
    }

    /** 精确测量主界面标题胶囊高度，作为圆形返回按钮的直径，确保两页位置与尺寸严格一致。 */
    static int measureTopCapsuleHeight(Chrome chrome, Scheme S) {
        TextView sample = chrome.text("OPAirDrop", 20, true, S.text);
        sample.setPadding(chrome.dp(11), chrome.dp(4), chrome.dp(11), chrome.dp(4));
        int unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        sample.measure(unspec, unspec);
        return Math.max(chrome.dp(36), sample.getMeasuredHeight());
    }

    /**
     * 顶部栏：左侧圆形毛玻璃返回按钮（位置与直径严格对齐主界面标题胶囊，采用同款模糊与轮廓效果，
     * 并对模糊视图本身强制做圆形硬件轮廓裁剪，彻底消除方角溢出），右侧紧跟页面标题。
     */
    static LinearLayout buildGlassHeader(Activity host, Chrome chrome, boolean lightMode,
                                         View captureRoot, String titleText, int diameter) {
        Scheme S = chrome.scheme();
        if (!S.isLiquid()) {
            LinearLayout bar = chrome.column();
            bar.setBackgroundColor(S.barBg);

            LinearLayout row = chrome.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(chrome.dp(8), 0, chrome.dp(16), 0);

            int btnSize = chrome.dp(44);
            FrameLayout backBtn = new FrameLayout(host);
            android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
            mask.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            mask.setColor(0xFFFFFFFF);
            backBtn.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(S.ripple), null, mask));
            BackArrowView arrow = new BackArrowView(host, S.text);
            int arrowSize = chrome.dp(20);
            backBtn.addView(arrow, new FrameLayout.LayoutParams(arrowSize, arrowSize, Gravity.CENTER));
            backBtn.setClickable(true);
            backBtn.setFocusable(true);
            backBtn.setContentDescription(L10n.tr("返回", "返回", "Back", "戻る", "뒤로"));
            backBtn.setOnClickListener(view -> host.finish());
            row.addView(backBtn, new LinearLayout.LayoutParams(btnSize, btnSize));

            TextView title = chrome.text(titleText, 20, !S.isMaterial3(), S.text);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            titleLp.leftMargin = chrome.dp(6);
            row.addView(title, titleLp);

            bar.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, chrome.dp(S.isMaterial3() ? 64 : 56)));

            View div = new View(host);
            div.setBackgroundColor(S.divider);
            div.setAlpha(0f);
            bar.addView(div, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, chrome.dp(0.6f))));

            if (captureRoot instanceof ScrollView) {
                Object tag = captureRoot.getTag();
                RealtimeBlurView veil = tag instanceof RealtimeBlurView ? (RealtimeBlurView) tag : null;
                float fadeSpan = Math.max(1f, chrome.dp(24));
                captureRoot.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
                    float t = Math.min(1f, Math.max(0f, sy / fadeSpan));
                    if (veil != null) {
                        veil.setFrostStrength(t);
                    }
                    if (S.isCoui()) {
                        div.setAlpha(t);
                    }
                    int a = Math.round(((S.barBg >>> 24) & 0xFF) + (((S.barScrolledBg >>> 24) & 0xFF) - ((S.barBg >>> 24) & 0xFF)) * t);
                    int r = Math.round(((S.barBg >> 16) & 0xFF) + (((S.barScrolledBg >> 16) & 0xFF) - ((S.barBg >> 16) & 0xFF)) * t);
                    int g = Math.round(((S.barBg >> 8) & 0xFF) + (((S.barScrolledBg >> 8) & 0xFF) - ((S.barBg >> 8) & 0xFF)) * t);
                    int b = Math.round((S.barBg & 0xFF) + ((S.barScrolledBg & 0xFF) - (S.barBg & 0xFF)) * t);
                    bar.setBackgroundColor((a << 24) | (r << 16) | (g << 8) | b);
                });
            }
            return bar;
        }
        LinearLayout row = chrome.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        // 关键：关闭父容器子视图裁剪，避免圆形返回按钮的 elevation 投影被矩形边框裁成方角灰块
        row.setClipChildren(false);
        row.setClipToPadding(false);

        FrameLayout backBtn = new FrameLayout(host);
        com.oshare.airdrop.ui.GlassDialog.applyGalleryBackButton(backBtn, diameter / 2f, lightMode);

        BackArrowView arrow = new BackArrowView(host, S.text);
        int arrowSize = Math.round(diameter * 0.50f);
        backBtn.addView(arrow, new FrameLayout.LayoutParams(arrowSize, arrowSize, Gravity.CENTER));

        backBtn.setClickable(true);
        backBtn.setFocusable(true);
        backBtn.setContentDescription(L10n.tr("返回", "返回", "Back", "戻る", "뒤로"));
        backBtn.setOnClickListener(view -> host.finish());
        com.oshare.airdrop.ui.GlassDialog.attachTouchMotion(backBtn);
        row.addView(backBtn, new LinearLayout.LayoutParams(diameter, diameter));

        TextView title = chrome.text(titleText, 20, true, S.text);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.leftMargin = chrome.dp(12);
        row.addView(title, titleLp);
        return row;
    }

    /** 矢量向左返回箭头（←）。 */
    private static final class BackArrowView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        BackArrowView(Context context, int color) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            paint.setStrokeWidth(Math.max(2f, w * 0.11f));
            float cy = h / 2f;
            float left = w * 0.20f;
            float right = w * 0.80f;
            float head = w * 0.27f;

            path.reset();
            path.moveTo(left + head, cy - head);
            path.lineTo(left, cy);
            path.lineTo(left + head, cy + head);
            path.moveTo(left, cy);
            path.lineTo(right, cy);
            canvas.drawPath(path, paint);
        }
    }

    /** 行尾统一圆角右向箭头。 */
    private View chevron() {
        return chrome.rightChevron();
    }

    /** 开源项目：合并源代码仓库与开源许可两行。 */
    private View projectCard() {
        LinearLayout card = chrome.rowCard();

        LinearLayout repoRow = chrome.featureRow(
                IconView.REPO,
                L10n.tr("源代码仓库", "原始碼儲存庫", "Source Repository", "ソースリポジトリ", "소스 저장소"),
                "github.com/cyan-lamp/OPAirDrop", chevron());
        chrome.addRow(card, repoRow, chrome.rowHeight());
        chrome.setRowAction(repoRow, true, Scheme.CORNERS_TOP, () -> open(REPO));

        card.addView(chrome.divider(), chrome.insetDivider());

        LinearLayout licenseRow = chrome.featureRow(
                IconView.LICENSE,
                L10n.tr("开源许可", "開源授權", "Open Source Licenses", "オープンソースライセンス", "오픈소스 라이선스"),
                L10n.tr(
                        "GNU GPL-2.0 与第三方组件许可",
                        "GNU GPL-2.0 與第三方元件授權",
                        "GNU GPL-2.0 and third-party licenses",
                        "GNU GPL-2.0 およびサードパーティライセンス",
                        "GNU GPL-2.0 및 서드파티 라이선스"),
                chevron());
        chrome.addRow(card, licenseRow, chrome.rowHeight());
        chrome.setRowAction(licenseRow, true, Scheme.CORNERS_BOTTOM,
                () -> startActivity(new Intent(this, LicenseActivity.class)));
        return card;
    }

    /** 开发作者：圆形头像 + 作者名「いいの」+ 右侧箭头，点击跳转酷安主页。 */
    private View authorCard() {
        LinearLayout card = chrome.rowCard();
        LinearLayout row = chrome.row();
        row.setGravity(Gravity.CENTER_VERTICAL);

        int avatarSize = chrome.dp(44);
        ImageView avatar = new ImageView(this);
        avatar.setImageResource(R.drawable.author_avatar);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        avatar.setClipToOutline(true);
        row.addView(avatar, new LinearLayout.LayoutParams(avatarSize, avatarSize));

        TextView name = chrome.text("いいの", 15, true, S.text);
        LinearLayout.LayoutParams nameLp = chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nameLp.leftMargin = chrome.dp(12);
        row.addView(name, nameLp);

        row.addView(chevron());

        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, this::openAuthorCoolApk);
        return card;
    }

    /** 优先唤起酷安 App 打开作者主页，未安装时回退到系统浏览器。 */
    private void openAuthorCoolApk() {
        try {
            Intent appIntent = new Intent(Intent.ACTION_VIEW, Uri.parse("coolmarket://u/" + AUTHOR_UID));
            appIntent.setPackage("com.coolapk.market");
            startActivity(appIntent);
            return;
        } catch (ActivityNotFoundException ignored) {
            // 回退尝试酷安接管 https 链接或系统浏览器
        }
        try {
            Intent webInApp = new Intent(Intent.ACTION_VIEW, Uri.parse(AUTHOR_URL));
            webInApp.setPackage("com.coolapk.market");
            startActivity(webInApp);
            return;
        } catch (ActivityNotFoundException ignored) {
            // 未安装酷安，回退浏览器
        }
        open(AUTHOR_URL);
    }

    /** 打开一个链接。没有浏览器时不能静默——把地址本身交出来，人还能抄走。 */
    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException noBrowser) {
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle(L10n.tr("没有能打开链接的应用", "沒有可開啟連結的應用程式", "No app found to open link", "リンクを開けるアプリがありません", "링크를 열 수 있는 앱이 없습니다"))
                    .setMessage(url)
                    .setPositiveButton(L10n.tr("知道了", "知道了", "OK", "OK", "확인"), null)
                    .create();
            dialog.setCanceledOnTouchOutside(false);
            dialog.show();
        }
    }
}
