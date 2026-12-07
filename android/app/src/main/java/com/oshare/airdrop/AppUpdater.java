package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.PanelGlass;
import com.oshare.airdrop.ui.Scheme;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub Releases 版本检查、冷启动自动提示、APK 下载（支持进度与后台下载）及未知来源安装授权。
 */
public final class AppUpdater {

    public static final String REPO = "https://github.com/cyan-lamp/OPAirDrop";
    private static final String RELEASES_API =
            "https://api.github.com/repos/cyan-lamp/OPAirDrop/releases?per_page=1";
    private static final int TIMEOUT_MS = 8000;
    private static final int DOWNLOAD_TIMEOUT_MS = 20000;
    private static final int MAX_REDIRECTS = 6;

    private static volatile boolean coldStartChecked;
    private static final AtomicBoolean downloading = new AtomicBoolean(false);
    private static volatile File pendingInstallApk;
    private static volatile WeakReference<Activity> activeHostRef = new WeakReference<>(null);

    private AppUpdater() {}

    /** GitHub 最新发行版信息。 */
    public static final class Release {
        public static final Release EMPTY = new Release(null, null, null, null, null, null, 0L, null);

        public final String tag;
        public final String name;
        public final String body;
        public final String htmlUrl;
        public final String apkUrl;
        public final String apkName;
        public final long apkSize;
        public final String problem;

        private Release(String tag, String name, String body, String htmlUrl,
                        String apkUrl, String apkName, long apkSize, String problem) {
            this.tag = tag;
            this.name = name;
            this.body = body;
            this.htmlUrl = htmlUrl;
            this.apkUrl = apkUrl;
            this.apkName = apkName;
            this.apkSize = apkSize;
            this.problem = problem;
        }

        public static Release of(String tag, String name, String body, String htmlUrl,
                                 String apkUrl, String apkName, long apkSize) {
            return new Release(tag, name, body, htmlUrl, apkUrl, apkName, apkSize, null);
        }

        public static Release problem(String why) {
            return new Release(null, null, null, null, null, null, 0L, why);
        }
    }

    /** 读取本机 versionName。 */
    public static String currentVersion(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName.trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    /** 冷启动自动检查一次新版本（每个进程生命周期仅自动触发一次）。 */
    public static void checkOnColdStart(Activity host, Chrome chrome) {
        if (coldStartChecked || host == null) {
            return;
        }
        coldStartChecked = true;
        String current = currentVersion(host);
        new Thread(() -> {
            Release latest = fetchLatest(current);
            if (latest.problem != null || latest.tag == null) {
                return;
            }
            if (!newerThan(latest.tag, current)) {
                return;
            }
            host.runOnUiThread(() -> {
                if (host.isFinishing() || host.isDestroyed()) {
                    return;
                }
                showUpdateDialog(host, chrome, latest, current);
            });
        }, "opairdrop-cold-update").start();
    }

    /** 页面 onResume 时调用：若刚从「安装未知应用」系统设置页授权返回，自动续装已下载 APK。 */
    public static void resumePendingInstall(Activity host) {
        activeHostRef = new WeakReference<>(host);
        File apk = pendingInstallApk;
        if (apk == null || !apk.isFile()) {
            pendingInstallApk = null;
            return;
        }
        if (host.getPackageManager().canRequestPackageInstalls()) {
            pendingInstallApk = null;
            launchInstaller(host, apk);
        }
    }

    /** 请求 GitHub Releases API 获取最新发行版及 APK 资产。 */
    public static Release fetchLatest(String currentVersion) {
        HttpURLConnection link = null;
        try {
            link = (HttpURLConnection) new URL(RELEASES_API).openConnection();
            link.setConnectTimeout(TIMEOUT_MS);
            link.setReadTimeout(TIMEOUT_MS);
            link.setRequestProperty("Accept", "application/vnd.github+json");
            link.setRequestProperty("User-Agent", "OPAirDrop/" + currentVersion);

            int code = link.getResponseCode();
            if (code == 404) {
                return Release.problem("仓库地址打不开（HTTP 404）");
            }
            if (code == 403 || code == 429) {
                return Release.problem("GitHub 限流了，过一会儿再试（HTTP " + code + "）");
            }
            if (code != 200) {
                return Release.problem("HTTP " + code);
            }

            JSONArray list = new JSONArray(readAllText(link.getInputStream()));
            if (list.length() == 0) {
                return Release.EMPTY;
            }
            JSONObject latest = list.getJSONObject(0);
            String tag = latest.optString("tag_name", "").trim();
            String name = latest.optString("name", "").trim();
            String body = latest.optString("body", "").trim();
            String url = latest.optString("html_url", "").trim();
            if (tag.isEmpty()) {
                return Release.problem("发行版里没有 tag");
            }

            String apkUrl = null;
            String apkName = null;
            long apkSize = 0L;
            JSONArray assets = latest.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) {
                        continue;
                    }
                    String aName = asset.optString("name", "").trim();
                    String aUrl = asset.optString("browser_download_url", "").trim();
                    if (aName.toLowerCase(Locale.US).endsWith(".apk") && !aUrl.isEmpty()) {
                        apkUrl = aUrl;
                        apkName = aName;
                        apkSize = asset.optLong("size", 0L);
                        break;
                    }
                }
            }
            return Release.of(tag, name.isEmpty() ? tag : name, body,
                    url.isEmpty() ? REPO + "/releases" : url, apkUrl, apkName, apkSize);
        } catch (Exception failed) {
            String why = failed.getMessage();
            return Release.problem(failed.getClass().getSimpleName()
                    + (why == null ? "" : ": " + why));
        } finally {
            if (link != null) {
                link.disconnect();
            }
        }
    }

    /** 弹出新版本更新对话框：展示更新日志、暂不更新 / 立即更新，下载时原位切到进度与后台下载。 */
    public static void showUpdateDialog(Activity host, Chrome chrome, Release release,
                                        String currentVersion) {
        if (host == null || host.isFinishing() || host.isDestroyed() || release == null) {
            return;
        }
        activeHostRef = new WeakReference<>(host);
        Scheme S = chrome.scheme();
        int radius = chrome.dp(22);
        int titleColor = S.light ? 0xFF0F172A : S.text;
        int subColor = S.light ? 0xFF475569 : S.textDim;

        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);

        FrameLayout card = new FrameLayout(host);
        GradientDrawable base = new GradientDrawable();
        base.setCornerRadius(radius);
        base.setColor(S.card);
        card.setBackground(base);
        com.oshare.airdrop.ui.GlassDialog.pinRoundOutline(card, radius);
        card.setElevation(chrome.dp(12));

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));

        TextView heading = chrome.text("发现新版本 " + release.tag, 17, true, titleColor);
        content.addView(heading);

        String meta = "当前版本 " + currentVersion
                + (release.apkSize > 0 ? " · 安装包 " + formatBytes(release.apkSize) : "");
        TextView sub = chrome.text(meta, 12.5f, false, subColor);
        sub.setPadding(0, chrome.dp(4), 0, 0);
        content.addView(sub);

        // 更新日志区（限高可滚动）
        ScrollView notesScroll = new ScrollView(host);
        notesScroll.setVerticalScrollBarEnabled(true);
        GradientDrawable notesBg = new GradientDrawable();
        notesBg.setCornerRadius(chrome.dp(14));
        notesBg.setColor(S.light ? 0xCCEEF2F6 : 0xB30F172A);
        notesScroll.setBackground(notesBg);
        notesScroll.setPadding(chrome.dp(14), chrome.dp(12), chrome.dp(14), chrome.dp(12));

        String notes = release.body == null || release.body.isEmpty()
                ? "包含功能优化与问题修复。"
                : release.body;
        TextView notesText = chrome.text(notes, 13, false, titleColor);
        notesText.setLineSpacing(0f, 1.3f);
        notesScroll.addView(notesText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams notesLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, chrome.dp(170));
        notesLp.topMargin = chrome.dp(14);
        content.addView(notesScroll, notesLp);

        // 下载进度区（点击「立即更新」后显示）
        LinearLayout progressBox = chrome.column();
        progressBox.setVisibility(View.GONE);
        TextView progressLabel = chrome.text("准备下载…", 13, true, titleColor);
        progressBox.addView(progressLabel);

        FrameLayout track = new FrameLayout(host);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setCornerRadius(chrome.dp(4));
        trackBg.setColor(S.light ? 0xFFE2E8F0 : 0xFF1E293B);
        track.setBackground(trackBg);
        View fill = new View(host);
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setCornerRadius(chrome.dp(4));
        fillBg.setColor(S.accent);
        fill.setBackground(fillBg);
        track.addView(fill, new FrameLayout.LayoutParams(0, chrome.dp(8)));
        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, chrome.dp(8));
        trackLp.topMargin = chrome.dp(10);
        progressBox.addView(track, trackLp);

        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progLp.topMargin = chrome.dp(14);
        content.addView(progressBox, progLp);

        // 按钮行：初始为「暂不更新 / 立即更新」，下载中切换为「后台下载」
        LinearLayout actions = chrome.row();
        TextView later = chrome.ghostButton("暂不更新", v -> dialog.dismiss());
        later.setTextColor(titleColor);
        washControl(chrome, later, S.light ? 0xFFE2E8F0 : S.cardHi, 16);

        TextView updateBtn = chrome.mainButton("立即更新", null);
        washControl(chrome, updateBtn, S.accent, 16);

        LinearLayout.LayoutParams laterLp = chrome.mm(0, chrome.dp(46), 1f);
        laterLp.rightMargin = chrome.dp(10);
        actions.addView(later, laterLp);
        actions.addView(updateBtn, chrome.mm(0, chrome.dp(46), 1f));
        content.addView(actions, chrome.margins(18, 0));

        TextView bgBtn = chrome.ghostButton("后台下载", v -> {
            dialog.dismiss();
            chrome.say("已转入后台下载，完成后自动提示安装");
        });
        bgBtn.setTextColor(titleColor);
        washControl(chrome, bgBtn, S.light ? 0xFFE2E8F0 : S.cardHi, 16);
        bgBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams bgLp = chrome.mm(
                ViewGroup.LayoutParams.MATCH_PARENT, chrome.dp(46), 0f);
        bgLp.topMargin = chrome.dp(16);
        content.addView(bgBtn, bgLp);

        updateBtn.setOnClickListener(v -> {
            if (release.apkUrl == null || release.apkUrl.isEmpty()) {
                dialog.dismiss();
                openBrowser(host, release.htmlUrl);
                return;
            }
            if (!downloading.compareAndSet(false, true)) {
                chrome.say("已有更新正在下载中");
                return;
            }
            heading.setText("正在下载 " + release.tag);
            progressBox.setVisibility(View.VISIBLE);
            actions.setVisibility(View.GONE);
            bgBtn.setVisibility(View.VISIBLE);

            startDownload(host, chrome, release, dialog, progressLabel, track, fill);
        });

        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                card.removeOnAttachStateChangeListener(this);
                card.post(() -> com.oshare.airdrop.ui.GlassDialog.applyGlass(
                        card, content, chrome, S, radius, com.oshare.airdrop.ui.GlassDialog.POPUP_BLUR_DP));
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        dialog.setContentView(card, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.45f);
            int width = (int) (host.getResources().getDisplayMetrics().widthPixels * 0.88f);
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        dialog.show();
    }

    private static void startDownload(Activity host, Chrome chrome, Release release, Dialog dialog,
                                      TextView progressLabel, FrameLayout track, View fill) {
        Context app = host.getApplicationContext();
        new Thread(() -> {
            File outFile = null;
            String error = null;
            try {
                File dir = ApkProvider.updatesDir(app);
                String safeName = sanitizeFileName(release.apkName != null
                        ? release.apkName
                        : "OPAirDrop-" + release.tag + ".apk");
                File target = new File(dir, safeName);
                File part = new File(dir, safeName + ".part");
                // 清理旧安装包节省缓存空间
                File[] old = dir.listFiles();
                if (old != null) {
                    for (File f : old) {
                        if (!f.equals(part)) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    }
                }
                downloadWithRedirects(release.apkUrl, part, release.apkSize, (done, total) -> {
                    host.runOnUiThread(() -> {
                        if (!dialog.isShowing()) {
                            return;
                        }
                        if (total > 0) {
                            int pct = (int) Math.min(100, (done * 100L) / total);
                            progressLabel.setText("正在下载… " + pct + "% · "
                                    + formatBytes(done) + " / " + formatBytes(total));
                            int w = track.getWidth();
                            if (w > 0) {
                                ViewGroup.LayoutParams lp = fill.getLayoutParams();
                                lp.width = Math.max(chrome.dp(8), (int) (w * pct / 100f));
                                fill.setLayoutParams(lp);
                            }
                        } else {
                            progressLabel.setText("正在下载… " + formatBytes(done));
                        }
                    });
                });
                if (!part.renameTo(target)) {
                    throw new IOException("无法写入目标文件 " + target.getName());
                }
                outFile = target;
            } catch (Exception failed) {
                error = failed.getMessage() != null
                        ? failed.getMessage()
                        : failed.getClass().getSimpleName();
            } finally {
                downloading.set(false);
            }

            final File readyApk = outFile;
            final String failMsg = error;
            host.runOnUiThread(() -> {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
                Activity targetHost = activeHostRef.get();
                if (targetHost == null || targetHost.isFinishing() || targetHost.isDestroyed()) {
                    targetHost = host;
                }
                if (readyApk == null) {
                    chrome.say("下载失败：" + failMsg);
                    return;
                }
                if (targetHost.isFinishing() || targetHost.isDestroyed()) {
                    pendingInstallApk = readyApk;
                    return;
                }
                installOrRequestPermission(targetHost, chrome, readyApk);
            });
        }, "opairdrop-apk-download").start();
    }

    private interface ProgressCallback {
        void onProgress(long downloaded, long total);
    }

    private static void downloadWithRedirects(String urlStr, File dest, long knownSize,
                                              ProgressCallback cb) throws IOException {
        String currentUrl = urlStr;
        HttpURLConnection conn = null;
        try {
            for (int hop = 0; hop < MAX_REDIRECTS; hop++) {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(DOWNLOAD_TIMEOUT_MS);
                conn.setReadTimeout(DOWNLOAD_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", "OPAirDrop-Updater");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String next = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (next == null || next.isEmpty()) {
                        throw new IOException("重定向缺少目标地址");
                    }
                    currentUrl = new URL(new URL(currentUrl), next).toString();
                    continue;
                }
                if (code != 200) {
                    throw new IOException("下载返回 HTTP " + code);
                }
                long total = conn.getContentLengthLong();
                if (total <= 0) {
                    total = knownSize;
                }
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(dest)) {
                    byte[] buf = new byte[16 * 1024];
                    long done = 0;
                    long lastEmit = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastEmit >= 120 || (total > 0 && done >= total)) {
                            lastEmit = now;
                            cb.onProgress(done, total);
                        }
                    }
                    cb.onProgress(done, total);
                }
                return;
            }
            throw new IOException("重定向次数过多");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static void installOrRequestPermission(Activity host, Chrome chrome, File apkFile) {
        if (host.getPackageManager().canRequestPackageInstalls()) {
            launchInstaller(host, apkFile);
            return;
        }
        pendingInstallApk = apkFile;
        showInstallPermissionDialog(host, chrome);
    }

    private static void showInstallPermissionDialog(Activity host, Chrome chrome) {
        Scheme S = chrome.scheme();
        int radius = chrome.dp(22);
        int titleColor = S.light ? 0xFF0F172A : S.text;
        int subColor = S.light ? 0xFF475569 : S.textDim;

        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);

        FrameLayout card = new FrameLayout(host);
        GradientDrawable base = new GradientDrawable();
        base.setCornerRadius(radius);
        base.setColor(S.card);
        card.setBackground(base);
        com.oshare.airdrop.ui.GlassDialog.pinRoundOutline(card, radius);
        card.setElevation(chrome.dp(12));

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));
        content.addView(chrome.text("需要授权安装未知应用", 17, true, titleColor));

        TextView intro = chrome.text(
                "新版本安装包已下载完成，请授予 OPAirDrop「安装未知应用」权限，授权返回后将自动启动安装。",
                13.5f, false, subColor);
        intro.setLineSpacing(0f, 1.3f);
        content.addView(intro, chrome.margins(10, 0));

        LinearLayout actions = chrome.row();
        TextView cancel = chrome.ghostButton("取消", v -> {
            pendingInstallApk = null;
            dialog.dismiss();
        });
        cancel.setTextColor(titleColor);
        washControl(chrome, cancel, S.light ? 0xFFE2E8F0 : S.cardHi, 16);

        TextView grant = chrome.mainButton("前往授权", v -> {
            dialog.dismiss();
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + host.getPackageName()));
                host.startActivity(intent);
            } catch (ActivityNotFoundException ignored) {
                chrome.say("无法打开安装权限设置页，请手动在系统设置中开启");
            }
        });
        washControl(chrome, grant, S.accent, 16);

        LinearLayout.LayoutParams leftLp = chrome.mm(0, chrome.dp(46), 1f);
        leftLp.rightMargin = chrome.dp(10);
        actions.addView(cancel, leftLp);
        actions.addView(grant, chrome.mm(0, chrome.dp(46), 1f));
        content.addView(actions, chrome.margins(18, 0));

        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                card.removeOnAttachStateChangeListener(this);
                card.post(() -> com.oshare.airdrop.ui.GlassDialog.applyGlass(
                        card, content, chrome, S, radius, com.oshare.airdrop.ui.GlassDialog.POPUP_BLUR_DP));
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        dialog.setContentView(card, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.45f);
            int width = (int) (host.getResources().getDisplayMetrics().widthPixels * 0.86f);
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private static void launchInstaller(Activity host, File apkFile) {
        try {
            Uri uri = ApkProvider.uriFor(host, apkFile);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(install);
        } catch (Throwable failed) {
            Log.e("OPAirDrop", "launch installer failed", failed);
        }
    }

    private static void openBrowser(Activity host, String url) {
        try {
            host.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException ignored) {
            // ignore
        }
    }

    private static void installGlass(FrameLayout card, View tintLayer, Chrome chrome, Scheme S,
                                     int radiusPx) {
        PanelGlass glass = PanelGlass.attach(card);
        if (glass == null) {
            return;
        }
        boolean material = glass.applyMaterial(S.light);
        glass.corners(radiusPx, radiusPx);
        glass.radius(chrome.dp(material ? 60f : 20f));
        card.setBackground(glass.drawable());
        if (material) {
            tintLayer.setBackground(null);
        } else {
            GradientDrawable tint = new GradientDrawable();
            tint.setCornerRadius(radiusPx);
            tint.setColor(S.light ? 0xE6FFFFFF : 0xCC111827);
            tintLayer.setBackground(tint);
        }
    }

    private static void washControl(Chrome chrome, View control, int color, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor((color & 0x00FFFFFF) | 0xD9 << 24);
        control.setBackground(bg);
    }

    /** {@code tag} 是否严格大于 {@code current}（仅比较数字版本段）。 */
    public static boolean newerThan(String tag, String current) {
        return compareVersions(tag, current) > 0;
    }

    /** 比较版本号：>0 表示 a > b，0 表示相等，<0 表示 a < b。 */
    public static int compareVersions(String a, String b) {
        int[] left = numbers(a);
        int[] right = numbers(b);
        if (left == null || right == null) {
            return 0;
        }
        int len = Math.max(left.length, right.length);
        for (int i = 0; i < len; i++) {
            int lv = i < left.length ? left[i] : 0;
            int rv = i < right.length ? right[i] : 0;
            if (lv != rv) {
                return Integer.compare(lv, rv);
            }
        }
        return 0;
    }

    private static int[] numbers(String text) {
        Matcher matcher = Pattern.compile("\\d+(?:\\.\\d+)*").matcher(text == null ? "" : text);
        if (!matcher.find()) {
            return null;
        }
        String[] parts = matcher.group().split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException overflow) {
                return null;
            }
        }
        return out;
    }

    private static String sanitizeFileName(String raw) {
        String clean = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        return clean.endsWith(".apk") ? clean : clean + ".apk";
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static String readAllText(InputStream in) throws IOException {
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }
}
