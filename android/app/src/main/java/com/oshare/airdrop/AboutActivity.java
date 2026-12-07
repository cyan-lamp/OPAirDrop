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

        int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        lightMode = mode != Configuration.UI_MODE_NIGHT_YES;
        S = Scheme.of(lightMode);
        chrome = new Chrome(this, S);
        currentVersion = versionName();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(S.bg);

        LinearLayout body = chrome.pageBody();

        body.addView(chrome.sectionTitle("源码"), chrome.margins(8, 0));
        body.addView(sourceCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle("开源许可"));
        body.addView(licenseCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle("开发作者"));
        body.addView(authorCard(), chrome.margins(0, 16));

        body.addView(chrome.sectionTitle("版本更新"));
        body.addView(updateCard(), chrome.margins(0, 16));

        ScrollView scroll = chrome.scroller(body);
        scroll.setClipToPadding(false);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int diameter = measureTopCapsuleHeight();
        LinearLayout header = buildHeader(scroll, diameter);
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
            scroll.setPadding(0, topMargin + diameter + chrome.dp(14), 0, bars.bottom + chrome.dp(24));
            return insets;
        });
        setContentView(root);
    }

    /** 精确测量主界面标题胶囊高度，作为圆形返回按钮的直径，确保两页位置与尺寸严格一致。 */
    private int measureTopCapsuleHeight() {
        TextView sample = chrome.text("OPAirDrop", 20, true, S.text);
        sample.setPadding(chrome.dp(11), chrome.dp(4), chrome.dp(11), chrome.dp(4));
        int unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        sample.measure(unspec, unspec);
        return Math.max(chrome.dp(36), sample.getMeasuredHeight());
    }

    /**
     * 顶部栏：左侧圆形毛玻璃返回按钮（位置与直径严格对齐主界面标题胶囊，采用同款模糊与轮廓效果），
     * 右侧紧跟「关于」标题。
     */
    private LinearLayout buildHeader(View captureRoot, int diameter) {
        LinearLayout row = chrome.row();
        row.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout backBtn = new FrameLayout(this);
        backBtn.setBackground(null);
        backBtn.setClipToOutline(false);
        backBtn.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        backBtn.setElevation(chrome.dp(12));

        RealtimeBlurView backBlur = new RealtimeBlurView(this);
        backBlur.setCaptureRoot(captureRoot);
        backBlur.setFill(S.bg);
        backBlur.setLiquidGlass(true);
        backBlur.setBlurRadius(5f);
        backBlur.setSheen(lightMode ? 0x1FFFFFFF : 0x26FFFFFF);
        backBlur.setGlassLift(lightMode ? 8 : 0);
        backBlur.setOpacity(240);
        backBlur.setTint((S.navTint & 0x00FFFFFF) | 0x4D << 24);
        backBlur.setCornerRadius(diameter / 2f);
        backBlur.setRim(true, chrome.dp(1.4f),
                lightMode ? 0xB3FFFFFF : 0x73FFFFFF,
                lightMode ? 0x33FFFFFF : 0x1AFFFFFF);
        backBlur.setRimDual(true);
        backBtn.addView(backBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        BackArrowView arrow = new BackArrowView(this, S.text);
        int arrowSize = Math.round(diameter * 0.50f);
        backBtn.addView(arrow, new FrameLayout.LayoutParams(arrowSize, arrowSize, Gravity.CENTER));

        backBtn.setOnClickListener(view -> finish());
        chrome.pressable(backBtn);
        row.addView(backBtn, new LinearLayout.LayoutParams(diameter, diameter));

        TextView title = chrome.text("关于", 20, true, S.text);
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
                IconView.NO_ICON, "源代码仓库",
                "github.com/cyan-lamp/OPAirDrop", chevron());
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> open(REPO));
        return card;
    }

    /**
     * 开源许可：两行，一行是项目自己的 GPL-2.0，一行是随包进来的 crate 清单。
     *
     * <p># 为什么是两行而不是一行
     *
     * <p>「许可」在这个包里其实有两份，而且不是同一个东西：{@code LICENSE} 是这个项目
     * 自己声明的 GPL-2.0（用它的条件），{@code licenses.txt} 是 13 个 Rust crate 各自的
     * MIT / Apache-2.0 / 0BSD / Zlib / Unicode-3.0（随包分发的义务）。合成一行「开源许可」
     * 会让人以为点进去能看到全部，实际上只看到一半——而漏掉的那一半正好是别人要求你必须
     * 附上的那部分。
     *
     * <p>圆角分开给：上面一行 {@code CORNERS_TOP}、下面一行 {@code CORNERS_BOTTOM}，
     * 这样按下高亮只铺到自己那一行，不会有一块直角压在卡片圆角上。
     */
    private View licenseCard() {
        LinearLayout card = chrome.rowCard();

        LinearLayout gpl = chrome.featureRow(
                IconView.NO_ICON, "GNU 通用公共许可第二版",
                "本项目自身的许可，全文 339 行", chevron());
        chrome.addRow(card, gpl, chrome.rowHeight());
        chrome.setRowAction(gpl, true, Scheme.CORNERS_TOP, () -> showDoc(
                LicenseActivity.GPL, "GNU 通用公共许可第二版"));

        // 两行都是 NO_ICON，文字从 18dp 起笔，所以用 textDivider（18dp）而不是
        // insetDivider（74dp）——后者的 74 是给 44dp 图标砖让位的。见 Chrome.textDivider。
        card.addView(chrome.divider(), chrome.textDivider());

        LinearLayout crates = chrome.featureRow(
                IconView.NO_ICON, "第三方组件许可",
                "随包分发的 Rust crate 清单，由 cargo metadata 生成", chevron());
        chrome.addRow(card, crates, chrome.rowHeight());
        chrome.setRowAction(crates, true, Scheme.CORNERS_BOTTOM, () -> showDoc(
                LicenseActivity.CRATES, "第三方组件许可"));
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
                IconView.NO_ICON, "检测更新",
                "当前 " + currentVersion, null, sub);
        updateLine = sub[0];
        chrome.addWrappingRow(card, row);
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, this::onUpdateRow);
        return card;
    }

    /**
     * 按下去做什么：查到新版本之后，这一行就变成「去打开发行版页面」。
     *
     * <p>两件事共用一行是有意的。人按「检测更新」的目的不是「看到一个版本号」，而是「拿到
     * 新的那一份」；把它拆成「检测」和「去下载」两颗按钮，中间那一步（发现有了，再去找下载
     * 在哪）就得由人自己补。副标题把当前这一行的作用说出来，所以它不是隐藏行为。
     */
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
        updateLine.setText("正在检查…");
        new Thread(() -> {
            AppUpdater.Release result = AppUpdater.fetchLatest(currentVersion);
            runOnUiThread(() -> settle(result));
        }, "opairdrop-update").start();
    }

    private void settle(AppUpdater.Release result) {
        checking = false;
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (result.problem != null) {
            updateLine.setText("检查失败：" + result.problem);
            return;
        }
        if (result.tag == null) {
            updateLine.setText("暂无新版本");
            return;
        }
        if (AppUpdater.newerThan(result.tag, currentVersion)) {
            newer = result;
            updateLine.setText("发现新版本 " + result.tag
                    + "（当前 " + currentVersion + "），点此更新");
            AppUpdater.showUpdateDialog(this, chrome, result, currentVersion);
            return;
        }
        // 当前版本 >= 仓库最新发行版时，始终显示本机版本号而非落后的仓库 tag。
        updateLine.setText("已是最新（" + currentVersion + "）");
    }

    /** 打开一个链接。没有浏览器时不能静默——把地址本身交出来，人还能抄走。 */
    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException noBrowser) {
            new AlertDialog.Builder(this)
                    .setTitle("没有能打开链接的应用")
                    .setMessage(url)
                    .setPositiveButton("知道了", null)
                    .show();
        }
    }

    /** 打开许可子页。 */
    private void showDoc(int doc, String label) {
        startActivity(new Intent(this, LicenseActivity.class)
                .putExtra(LicenseActivity.EXTRA_DOC, doc)
                .putExtra(LicenseActivity.EXTRA_LABEL, label));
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
