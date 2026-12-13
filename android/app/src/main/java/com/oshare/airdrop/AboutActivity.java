package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.IconView;
import com.oshare.airdrop.ui.RealtimeBlurView;
import com.oshare.airdrop.ui.Scheme;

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

    /** 本机版本号（只有 {@code versionName}，不带 versionCode），比较版本时用。 */
    private String currentVersion = "";

    /** 「检测更新」那一行的副标题；检查的过程与结果都写在这上面。 */
    private TextView updateLine;
    /** 正在查。<b>不是</b>「查过一次」——连点两下不该发两个请求。 */
    private boolean checking;
    /** 查到的、而且比本机新的那个发行版；{@code null} 表示「没有更新的」。 */
    private AppUpdater.Release newer;

    @Override
    protected void onResume() {
        super.onResume();
        AppUpdater.resumePendingInstall(this);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        App.syncLocale(this);

        int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        lightMode = mode != Configuration.UI_MODE_NIGHT_YES;
        S = Scheme.of(lightMode);
        chrome = new Chrome(this, S);
        currentVersion = versionName();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(S.bg);
        root.setClipChildren(false);

        LinearLayout body = chrome.pageBody();

        body.addView(chrome.sectionTitle(L10n.tr("源码", "原始碼", "Source Code", "ソースコード", "소스 코드")), chrome.margins(8, 0));
        body.addView(sourceCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("开源许可", "開源授權", "Open Source Licenses", "オープンソースライセンス", "오픈소스 라이선스")));
        body.addView(licenseCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("开发作者", "開發作者", "Developer", "開発者", "개발자")));
        body.addView(authorCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle(L10n.tr("版本更新", "版本更新", "Updates", "アップデート", "업데이트")));
        body.addView(updateCard(), chrome.margins(0, 16));

        ScrollView scroll = chrome.scroller(body);
        pageScroll = scroll;
        scroll.setClipToPadding(false);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int diameter = measureTopCapsuleHeight(chrome, S);
        RealtimeBlurView frostVeil = createTopFrostVeil(this, chrome, lightMode, scroll);
        root.addView(frostVeil, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));

        LinearLayout header = buildGlassHeader(this, chrome, lightMode, scroll,
                L10n.tr("关于", "關於", "About", "このアプリについて", "정보"), diameter);
        FrameLayout.LayoutParams headerLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        headerLp.leftMargin = chrome.dp(18);
        root.addView(header, headerLp);

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars =
                    insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout());
            int topMargin = Math.max(chrome.dp(8), bars.top);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) header.getLayoutParams();
            if (lp.topMargin != topMargin) {
                lp.topMargin = topMargin;
                header.setLayoutParams(lp);
            }
            syncTopFrostVeil(frostVeil, topMargin, diameter);
            scroll.setPadding(0, topMargin + diameter + chrome.dp(14), 0, bars.bottom + chrome.dp(24));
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
        veil.setLiquidGlass(true);
        veil.setCornerRadius(0f);
        veil.setBackingEnabled(false);
        veil.setFrostStrength(0f);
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
        LinearLayout row = chrome.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        // 关键：关闭父容器子视图裁剪，避免圆形返回按钮的 elevation 投影被矩形边框裁成方角灰块
        row.setClipChildren(false);
        row.setClipToPadding(false);

        ViewOutlineProvider circleOutline = new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                outline.setRoundRect(0, 0, w, h, Math.min(w, h) / 2f);
            }
        };

        int padX = chrome.dp(10);
        int padY = padX;
        float density = host.getResources().getDisplayMetrics().density;

        FrameLayout backWrap = new FrameLayout(host);
        backWrap.setClipChildren(false);
        backWrap.setClipToPadding(false);

        View outerShadow = com.oshare.airdrop.ui.GlassDialog.newPopupOuterShadow(
                host, diameter / 2f, padX, padY, lightMode);
        FrameLayout.LayoutParams shadowLp = new FrameLayout.LayoutParams(
                diameter + padX * 2, diameter + padY * 2);
        shadowLp.setMargins(-padX, -padY, -padX, -padY);
        backWrap.addView(outerShadow, shadowLp);

        FrameLayout backBtn = new FrameLayout(host);
        backBtn.setBackground(null);
        backBtn.setForeground(com.oshare.airdrop.ui.GlassDialog.circleButtonEdgeForeground(
                diameter / 2f, density, lightMode));
        backBtn.setOutlineProvider(circleOutline);
        backBtn.setClipToOutline(true);
        com.oshare.airdrop.ui.GlassDialog.applyCircleButtonMaterial(backBtn, diameter / 2f, lightMode);

        RealtimeBlurView backBlur = new RealtimeBlurView(host);
        backBlur.setCaptureRoot(captureRoot);
        backBlur.setFill(S.bg);
        backBlur.setLiquidGlass(true);
        backBlur.setBlurRadius(RealtimeBlurView.RADIUS_70PX);
        backBlur.setSheen(lightMode ? 0x1FFFFFFF : 0x26FFFFFF);
        backBlur.setGlassLift(lightMode ? 8 : 0);
        backBlur.setOpacity(245);
        backBlur.setTint((S.navTint & 0x00FFFFFF) | 0x4D << 24);
        backBlur.setCornerRadius(diameter / 2f);
        // 硬件圆角轮廓裁剪（setRoundRect r=w/2 保证 canClip()=true，彻底杜绝浅色模式下模糊方角溢出）
        backBlur.setOutlineProvider(circleOutline);
        backBlur.setClipToOutline(true);
        backBtn.addView(backBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        BackArrowView arrow = new BackArrowView(host, S.text);
        int arrowSize = Math.round(diameter * 0.50f);
        backBtn.addView(arrow, new FrameLayout.LayoutParams(arrowSize, arrowSize, Gravity.CENTER));

        backWrap.addView(backBtn, new FrameLayout.LayoutParams(diameter, diameter));
        backWrap.setClickable(true);
        backWrap.setFocusable(true);
        backWrap.setOnClickListener(view -> host.finish());
        com.oshare.airdrop.ui.GlassDialog.attachTouchMotion(backWrap);
        row.addView(backWrap, new LinearLayout.LayoutParams(diameter, diameter));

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

    /** 行尾那颗「›」。三行共用一份，免得三处各写一个字号。 */
    private TextView chevron() {
        return chrome.text("›", 20, true, S.textDim);
    }

    /**
     * 源码：一行，点开仓库。
     *
     * <p>副标题就是地址本身，不是「在浏览器中打开仓库」这种句式。地址是可以被读、被记住、
     * 被抄走的；一句话不能。而且这一行点下去确实会进浏览器——地址先出现，点开之后看到的是
     * 同一个地址，这一下就不算意外。
     */
    private View sourceCard() {
        LinearLayout card = chrome.rowCard();
        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("源代码仓库", "原始碼儲存庫", "Source Repository", "ソースリポジトリ", "소스 저장소"),
                "github.com/cyan-lamp/OPAirDrop", chevron());
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> open(REPO));
        return card;
    }

    /** 开源许可：单行入口，点开查看合并后的 GNU GPL-2.0 与第三方组件许可全文。 */
    private View licenseCard() {
        LinearLayout card = chrome.rowCard();
        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("开源许可", "開源授權", "Open Source Licenses", "オープンソースライセンス", "오픈소스 라이선스"),
                L10n.tr(
                        "GNU GPL-2.0 与第三方组件许可",
                        "GNU GPL-2.0 與第三方元件授權",
                        "GNU GPL-2.0 and third-party licenses",
                        "GNU GPL-2.0 およびサードパーティライセンス",
                        "GNU GPL-2.0 및 서드파티 라이선스"),
                chevron());
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL,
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

    /**
     * 检测更新：一行，副标题写过程和结果。
     *
     * <p># 为什么状态写在这一行里，而不是弹一条通知
     *
     * <p>这一页的 {@link Chrome} 没有接 {@code Notice}（那是主界面专属的一条管道，见
     * {@code MainActivity.notice}），{@code chrome.say} 在这里是空的。与其为一个页面再拉
     * 一条通知管道，不如把答案写在人按下去的那一行上：他按的是这一行，回话也该在这一行。
     *
     * <p># 为什么用 addWrappingRow
     *
     * <p>「发现新版本 v1.2.0（当前 1.0.0），点一下打开发行版页面」在窄屏上折成两行，而
     * {@code addRow} 钉死 66dp，第二行会被裁掉半截——看起来像字体坏了，而不是像有话说
     * 不完。这一行给最小高度，短的时候仍然是 66。
     */
    private View updateCard() {
        LinearLayout card = chrome.rowCard();
        TextView[] sub = new TextView[1];
        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("检测更新", "檢查更新", "Check for Updates", "アップデートを確認", "업데이트 확인"),
                L10n.fmt("当前 %s", "目前 %s", "Current: %s", "現在：%s", "현재 %s", currentVersion),
                null, sub);
        updateLine = sub[0];
        chrome.addWrappingRow(card, row);
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, this::onUpdateRow);
        return card;
    }

    private void onUpdateRow() {
        if (newer != null) {
            AppUpdater.showUpdateDialog(this, chrome, newer, currentVersion);
            return;
        }
        check();
    }

    private void check() {
        if (checking) {
            return;
        }
        checking = true;
        newer = null;
        updateLine.setText(L10n.tr("正在检查…", "正在檢查…", "Checking…", "確認中…", "확인 중…"));
        AppExecutors.net().execute(() -> {
            AppUpdater.Release result = AppUpdater.fetchLatest(currentVersion);
            runOnUiThread(() -> settle(result));
        });
    }

    private void settle(AppUpdater.Release result) {
        checking = false;
        if (isFinishing() || isDestroyed()) {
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
            newer = result;
            updateLine.setText(L10n.fmt(
                    "发现新版本 %s（当前 %s），点此更新",
                    "發現新版本 %s（目前 %s），點此更新",
                    "New version %s available (current %s), tap to update",
                    "新バージョン %s（現在 %s）があります。タップして更新",
                    "새 버전 %s(현재 %s) 발견, 탭하여 업데이트",
                    result.tag, currentVersion));
            AppUpdater.showUpdateDialog(this, chrome, result, currentVersion);
            return;
        }
        // 当前版本 >= 仓库最新发行版时，始终显示本机版本号而非落后的仓库 tag。
        updateLine.setText(L10n.fmt(
                "已是最新（%s）", "已是最新（%s）", "Up to date (%s)", "最新です（%s）", "최신 버전입니다(%s)",
                currentVersion));
    }

    /** 打开一个链接。没有浏览器时不能静默——把地址本身交出来，人还能抄走。 */
    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException noBrowser) {
            new AlertDialog.Builder(this)
                    .setTitle(L10n.tr("没有能打开链接的应用", "沒有可開啟連結的應用程式", "No app found to open link", "リンクを開けるアプリがありません", "링크를 열 수 있는 앱이 없습니다"))
                    .setMessage(url)
                    .setPositiveButton(L10n.tr("知道了", "知道了", "OK", "OK", "확인"), null)
                    .show();
        }
    }

    /** 只有 {@code versionName} 的版本号，给「检测更新」比较用。读不到就是空串。 */
    private String versionName() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(
                    getPackageName(), PackageManager.PackageInfoFlags.of(0));
            return info.versionName == null ? "" : info.versionName;
        } catch (PackageManager.NameNotFoundException impossible) {
            return "";
        }
    }
}
