package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.GlassDialog;
import com.oshare.airdrop.ui.Scheme;

import android.app.Activity;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import android.widget.Toast;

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
            "https://api.github.com/repos/cyan-lamp/OPAirDrop/releases/latest";
    private static final String PLATFORM_TAG = "sm8850";
    private static final int TIMEOUT_MS = 8000;
    private static final int DOWNLOAD_TIMEOUT_MS = 20000;
    private static final int MAX_REDIRECTS = 6;
    private static final String UPDATE_CHANNEL_ID = "app_update_download";
    private static final int UPDATE_NOTIFY_ID = 0x4F505550;

    private static volatile boolean coldStartChecked;
    private static final AtomicBoolean downloading = new AtomicBoolean(false);
    private static final AtomicBoolean bgNotify = new AtomicBoolean(false);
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
        AppExecutors.net().execute(() -> {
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
        });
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
                return Release.problem(L10n.tr(
                        "仓库地址打不开（HTTP 404）", "無法開啟儲存庫（HTTP 404）",
                        "Repository not found (HTTP 404)", "リポジトリにアクセスできません（HTTP 404）",
                        "저장소에 접근할 수 없습니다(HTTP 404)"));
            }
            if (code == 403 || code == 429) {
                return Release.problem(L10n.fmt(
                        "GitHub 限流了，过一会儿再试（HTTP %d）", "GitHub 速率受限，請稍後再試（HTTP %d）",
                        "GitHub rate limited; try again later (HTTP %d)", "GitHub のレート制限に達しました。後でお試しください（HTTP %d）",
                        "GitHub 요청 제한에 도달했습니다. 잠시 후 다시 시도하세요(HTTP %d)", code));
            }
            if (code != 200) {
                return Release.problem("HTTP " + code);
            }

            JSONObject latest = new JSONObject(readAllText(link.getInputStream()));
            if (latest.optBoolean("prerelease", false) || latest.optBoolean("draft", false)) {
                return Release.EMPTY;
            }
            String tag = latest.optString("tag_name", "").trim();
            String name = latest.optString("name", "").trim();
            String body = latest.optString("body", "").trim();
            String url = latest.optString("html_url", "").trim();
            if (tag.isEmpty()) {
                return Release.problem(L10n.tr(
                        "发行版里没有 tag", "發行版缺少 tag", "Release has no tag", "リリースにタグがありません", "릴리스에 태그가 없습니다"));
            }

            String apkUrl = null;
            String apkName = null;
            long apkSize = 0L;
            JSONArray assets = latest.optJSONArray("assets");
            int picked = selectPlatformApkIndex(assets, PLATFORM_TAG);
            if (picked >= 0) {
                JSONObject asset = assets.optJSONObject(picked);
                apkName = asset.optString("name", "").trim();
                apkUrl = asset.optString("browser_download_url", "").trim();
                apkSize = asset.optLong("size", 0L);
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

    /** 按当前包目标平台（sm8750 / sm8850）筛选 Release 内的匹配 APK 资产下标，绝不跨平台误选。 */
    static int selectPlatformApkIndex(JSONArray assets, String platformTag) {
        if (assets == null || platformTag == null || platformTag.isEmpty()) {
            return -1;
        }
        String dashTag = "-" + platformTag.toLowerCase(Locale.US);
        String underTag = "_" + platformTag.toLowerCase(Locale.US);
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) {
                continue;
            }
            String aName = asset.optString("name", "").trim().toLowerCase(Locale.US);
            String aUrl = asset.optString("browser_download_url", "").trim();
            if (aName.endsWith(".apk") && !aUrl.isEmpty()
                    && (aName.contains(dashTag) || aName.contains(underTag))) {
                return i;
            }
        }
        if ("sm8750".equalsIgnoreCase(platformTag)) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) {
                    continue;
                }
                String aName = asset.optString("name", "").trim().toLowerCase(Locale.US);
                String aUrl = asset.optString("browser_download_url", "").trim();
                if (aName.endsWith(".apk") && !aUrl.isEmpty() && !aName.contains("sm8850")) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 弹出新版本更新对话框：展示更新日志、暂不更新 / 立即更新，下载时原位切到进度与后台下载。 */
    public static void showUpdateDialog(Activity host, Chrome chrome, Release release,
                                        String currentVersion) {
        if (host == null || host.isFinishing() || host.isDestroyed() || release == null) {
            return;
        }
        activeHostRef = new WeakReference<>(host);
        Scheme S = chrome.scheme();
        int titleColor = GlassDialog.titleColor(S);
        int subColor = GlassDialog.subColor(S);

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));

        TextView heading = chrome.text(
                L10n.fmt("发现新版本 %s", "發現新版本 %s", "Update Available: %s", "新バージョン %s", "새 버전 %s", release.tag),
                17, true, titleColor);
        content.addView(heading);

        String meta = L10n.fmt("当前版本 %s", "目前版本 %s", "Current: %s", "現在：%s", "현재 버전 %s", currentVersion)
                + (release.apkSize > 0
                        ? L10n.fmt(" · 安装包 %s", " · 安裝檔 %s", " · APK %s", " · APK %s", " · 설치 파일 %s", formatBytes(release.apkSize))
                        : "");
        TextView sub = chrome.text(meta, 12.5f, false, subColor);
        sub.setPadding(0, chrome.dp(4), 0, 0);
        content.addView(sub);

        // 更新日志区（限高可滚动，浅/深色统一半透明底）
        ScrollView notesScroll = new ScrollView(host);
        notesScroll.setVerticalScrollBarEnabled(true);
        notesScroll.setBackground(GlassDialog.innerBoxBgWhite(chrome, S, 14));
        notesScroll.setPadding(chrome.dp(14), chrome.dp(12), chrome.dp(14), chrome.dp(12));

        String notes = release.body == null || release.body.isEmpty()
                ? L10n.tr("包含功能优化与问题修复。", "包含功能最佳化與問題修正。", "Includes improvements and bug fixes.", "機能改善と不具合修正が含まれます。", "기능 개선 및 버그 수정이 포함되어 있습니다.")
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
        TextView progressLabel = chrome.text(L10n.tr("准备下载…", "準備下載…", "Preparing download…", "ダウンロード準備中…", "다운로드 준비 중…"), 13, true, titleColor);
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
        final Dialog[] ref = new Dialog[1];
        LinearLayout actions = chrome.row();
        TextView later = chrome.ghostButton(L10n.tr("暂不更新", "暫不更新", "Later", "あとで", "나중에"), v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
        });
        GlassDialog.styleDialogSecondary(chrome, S, later);

        TextView updateBtn = chrome.mainButton(L10n.tr("立即更新", "立即更新", "Update Now", "今すぐ更新", "지금 업데이트"), null);
        GlassDialog.styleDialogPrimary(chrome, S, updateBtn);

        int btnH = chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams laterLp = chrome.mm(0, btnH, 1f);
        laterLp.rightMargin = chrome.dp(GlassDialog.DIALOG_BUTTON_GAP_DP);
        actions.addView(later, laterLp);
        actions.addView(updateBtn, chrome.mm(0, btnH, 1f));
        content.addView(actions, chrome.margins(18, 0));

        final long[] lastProgress = {0L, release.apkSize};
        TextView bgBtn = chrome.ghostButton(L10n.tr("后台下载", "背景下載", "Download in Background", "バックグラウンドで続行", "백그라운드에서 다운로드"), v -> {
            bgNotify.set(true);
            postProgressNotification(host.getApplicationContext(), release.tag,
                    lastProgress[0], lastProgress[1]);
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            say(host, chrome, L10n.tr(
                    "已转入后台下载，可在通知栏查看进度",
                    "已轉入背景下載，可在通知列查看進度",
                    "Downloading in background — check notifications for progress",
                    "バックグラウンドダウンロードに切り替えました",
                    "백그라운드 다운로드로 전환되었습니다. 알림창에서 진행률을 확인하세요"));
        });
        GlassDialog.styleDialogSecondary(chrome, S, bgBtn);
        bgBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams bgLp = chrome.mm(
                ViewGroup.LayoutParams.MATCH_PARENT, btnH, 0f);
        bgLp.topMargin = chrome.dp(16);
        content.addView(bgBtn, bgLp);

        Dialog dialog = GlassDialog.create(host, chrome, content, false, 0.88f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ref[0] = dialog;

        updateBtn.setOnClickListener(v -> {
            if (release.apkUrl == null || release.apkUrl.isEmpty()) {
                dialog.dismiss();
                openBrowser(host, release.htmlUrl);
                return;
            }
            if (!downloading.compareAndSet(false, true)) {
                say(host, chrome, L10n.tr("已有更新正在下载中", "已有更新正在下載中", "An update is already downloading", "すでにダウンロード中です", "이미 업데이트를 다운로드 중입니다"));
                return;
            }
            bgNotify.set(false);
            heading.setText(L10n.fmt("正在下载 %s", "正在下載 %s", "Downloading %s", "%s をダウンロード中", "%s 다운로드 중", release.tag));
            progressBox.setVisibility(View.VISIBLE);
            actions.setVisibility(View.GONE);
            bgBtn.setVisibility(View.VISIBLE);

            startDownload(host, chrome, release, dialog, progressLabel, track, fill, lastProgress);
        });

        dialog.show();
    }

    private static void startDownload(Activity host, Chrome chrome, Release release, Dialog dialog,
                                      TextView progressLabel, FrameLayout track, View fill,
                                      long[] lastProgress) {
        Context app = host.getApplicationContext();
        new Thread(() -> {
            File outFile = null;
            String error = null;
            long[] lastNotifyAt = {0L};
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
                    lastProgress[0] = done;
                    if (total > 0) {
                        lastProgress[1] = total;
                    }
                    if (bgNotify.get()) {
                        long now = System.currentTimeMillis();
                        if (now - lastNotifyAt[0] >= 350 || (total > 0 && done >= total)) {
                            lastNotifyAt[0] = now;
                            postProgressNotification(app, release.tag, done, total);
                        }
                    }
                    host.runOnUiThread(() -> {
                        if (!dialog.isShowing()) {
                            return;
                        }
                        if (total > 0) {
                            int pct = (int) Math.min(100, (done * 100L) / total);
                            progressLabel.setText(L10n.fmt(
                                    "正在下载… %d%% · %s / %s",
                                    "正在下載… %d%% · %s / %s",
                                    "Downloading… %d%% · %s / %s",
                                    "ダウンロード中… %d%% · %s / %s",
                                    "다운로드 중… %d%% · %s / %s",
                                    pct, formatBytes(done), formatBytes(total)));
                            int w = track.getWidth();
                            if (w > 0) {
                                ViewGroup.LayoutParams lp = fill.getLayoutParams();
                                lp.width = Math.max(chrome.dp(8), (int) (w * pct / 100f));
                                fill.setLayoutParams(lp);
                            }
                        } else {
                            progressLabel.setText(L10n.fmt(
                                    "正在下载… %s", "正在下載… %s", "Downloading… %s", "ダウンロード中… %s", "다운로드 중… %s",
                                    formatBytes(done)));
                        }
                    });
                });
                if (!part.renameTo(target)) {
                    throw new IOException(L10n.fmt(
                            "无法写入目标文件 %s", "無法寫入目標檔案 %s", "Could not write %s",
                            "%s に書き込めません", "%s 파일에 쓸 수 없습니다", target.getName()));
                }
                outFile = target;
                Log.i("OPAirDrop", "updater| download complete: " + target.getName()
                        + " (" + target.length() + " B)");
            } catch (Exception failed) {
                Log.w("OPAirDrop", "updater| download failed", failed);
                error = failed.getMessage() != null
                        ? failed.getMessage()
                        : failed.getClass().getSimpleName();
            } finally {
                downloading.set(false);
            }

            final File readyApk = outFile;
            final String failMsg = error;
            final boolean wasBg = bgNotify.getAndSet(false);
            host.runOnUiThread(() -> {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
                Activity targetHost = activeHostRef.get();
                if (targetHost == null || targetHost.isFinishing() || targetHost.isDestroyed()) {
                    targetHost = host;
                }
                if (readyApk == null) {
                    if (wasBg) {
                        postFailedNotification(app, release.tag, failMsg);
                    }
                    say(targetHost, chrome, L10n.fmt("下载失败：%s", "下載失敗：%s", "Download failed: %s", "ダウンロード失敗：%s", "다운로드 실패: %s", failMsg));
                    return;
                }
                if (targetHost.isFinishing() || targetHost.isDestroyed()) {
                    pendingInstallApk = readyApk;
                    postCompleteNotification(app, release.tag, readyApk);
                    return;
                }
                if (wasBg) {
                    cancelUpdateNotification(app);
                }
                installOrRequestPermission(targetHost, chrome, readyApk);
            });
        }, "opairdrop-apk-download").start();
    }

    private static void say(Activity host, Chrome chrome, String message) {
        if (host instanceof MainActivity) {
            chrome.say(message);
        } else if (host != null && !host.isFinishing() && !host.isDestroyed()) {
            Toast.makeText(host, message, Toast.LENGTH_SHORT).show();
        }
    }

    private static NotificationManager updateNotificationManager(Context app) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) {
            return null;
        }
        if (nm.getNotificationChannel(UPDATE_CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                    UPDATE_CHANNEL_ID,
                    L10n.tr("应用更新", "應用程式更新", "App Updates", "アプリ更新", "앱 업데이트"),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(L10n.tr(
                    "后台下载应用更新时的进度与完成通知",
                    "背景下載應用程式更新時的進度與完成通知",
                    "Progress and completion alerts for background app updates",
                    "バックグラウンドでのアプリ更新の進捗と完了通知",
                    "백그라운드 앱 업데이트 진행률 및 완료 알림"));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        return nm;
    }

    private static void postProgressNotification(Context app, String tag, long done, long total) {
        NotificationManager nm = updateNotificationManager(app);
        if (nm == null) {
            return;
        }
        boolean determinate = total > 0;
        int pct = determinate ? (int) Math.min(100, (done * 100L) / total) : 0;
        String text = determinate
                ? L10n.fmt("已下载 %d%% · %s / %s", "已下載 %d%% · %s / %s", "Downloaded %d%% · %s / %s", "%d%% 完了 · %s / %s", "%d%% 다운로드됨 · %s / %s", pct, formatBytes(done), formatBytes(total))
                : L10n.fmt("正在下载… %s", "正在下載… %s", "Downloading… %s", "ダウンロード中… %s", "다운로드 중… %s", formatBytes(done));
        Notification n = new Notification.Builder(app, UPDATE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(L10n.fmt("正在下载 OPAirDrop %s", "正在下載 OPAirDrop %s", "Downloading OPAirDrop %s", "OPAirDrop %s をダウンロード中", "OPAirDrop %s 다운로드 중", tag))
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, pct, !determinate)
                .build();
        try {
            nm.notify(UPDATE_NOTIFY_ID, n);
        } catch (SecurityException ignored) {
            // 未授通知权限时静默忽略
        }
    }

    private static void postCompleteNotification(Context app, String tag, File apkFile) {
        NotificationManager nm = updateNotificationManager(app);
        if (nm == null) {
            return;
        }
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(ApkProvider.uriFor(app, apkFile),
                "application/vnd.android.package-archive");
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(app, 0, install,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(app, UPDATE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(L10n.fmt("OPAirDrop %s 下载完成", "OPAirDrop %s 下載完成", "OPAirDrop %s downloaded", "OPAirDrop %s のダウンロード完了", "OPAirDrop %s 다운로드 완료", tag))
                .setContentText(L10n.tr("点击安装新版本", "點選安裝新版本", "Tap to install the update", "タップして新バージョンをインストール", "탭하여 새 버전 설치"))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOngoing(false)
                .build();
        try {
            nm.notify(UPDATE_NOTIFY_ID, n);
        } catch (SecurityException ignored) {
            // ignore
        }
    }

    private static void postFailedNotification(Context app, String tag, String why) {
        NotificationManager nm = updateNotificationManager(app);
        if (nm == null) {
            return;
        }
        Notification n = new Notification.Builder(app, UPDATE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(L10n.fmt("OPAirDrop %s 下载失败", "OPAirDrop %s 下載失敗", "OPAirDrop %s download failed", "OPAirDrop %s のダウンロードに失敗", "OPAirDrop %s 다운로드 실패", tag))
                .setContentText(why == null ? L10n.tr("请稍后重试", "請稍後再試", "Please try again later", "後でもう一度お試しください", "잠시 후 다시 시도하세요") : why)
                .setAutoCancel(true)
                .setOngoing(false)
                .build();
        try {
            nm.notify(UPDATE_NOTIFY_ID, n);
        } catch (SecurityException ignored) {
            // ignore
        }
    }

    private static void cancelUpdateNotification(Context app) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(UPDATE_NOTIFY_ID);
        }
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
                        throw new IOException(L10n.tr("重定向缺少目标地址", "重新導向缺少目標網址", "Redirect missing Location header", "リダイレクト先 URL がありません", "리디렉션 대상 주소가 없습니다"));
                    }
                    URL resolved = new URL(new URL(currentUrl), next);
                    if (!"https".equalsIgnoreCase(resolved.getProtocol())) {
                        throw new IOException(L10n.tr("下载被重定向到非 HTTPS 地址，已中止", "下載被重新導向至非 HTTPS 網址，已中止", "Download redirected to non-HTTPS URL; aborted", "非 HTTPS URL へのリダイレクトのため中止しました", "비-HTTPS 주소로 리디렉션되어 중단되었습니다"));
                    }
                    currentUrl = resolved.toString();
                    continue;
                }
                if (code != 200) {
                    throw new IOException(L10n.fmt("下载返回 HTTP %d", "下載回傳 HTTP %d", "Download returned HTTP %d", "ダウンロードエラー HTTP %d", "다운로드 오류 HTTP %d", code));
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
                    if (total > 0 && done != total) {
                        throw new IOException(L10n.fmt(
                                "下载不完整（%d / %d 字节）", "下載不完整（%d / %d 位元組）",
                                "Incomplete download (%d / %d bytes)", "ダウンロードが不完全です（%d / %d バイト）",
                                "다운로드가 불완전합니다(%d / %d 바이트)", done, total));
                    }
                }
                return;
            }
            throw new IOException(L10n.tr("重定向次数过多", "重新導向次數過多", "Too many redirects", "リダイレクト回数が多すぎます", "리디렉션 횟수가 너무 많습니다"));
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
        int titleColor = GlassDialog.titleColor(S);
        int subColor = GlassDialog.subColor(S);

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));
        content.addView(chrome.text(L10n.tr(
                "需要授权安装未知应用", "需要授權安裝未知應用程式", "Permission Required to Install Apps",
                "不明なアプリのインストール許可が必要です", "알 수 없는 앱 설치 권한 필요"), 17, true, titleColor));

        TextView intro = chrome.text(
                L10n.tr(
                        "新版本安装包已下载完成，请授予 OPAirDrop「安装未知应用」权限，授权返回后将自动启动安装。",
                        "新版本安裝檔已下載完成，請授予 OPAirDrop「安裝未知應用程式」權限，授權返回後將自動開始安裝。",
                        "The update APK is ready. Please allow OPAirDrop to install unknown apps; installation will start automatically when you return.",
                        "新しい APK のダウンロードが完了しました。OPAirDrop に「不明なアプリのインストール」を許可すると、戻った際に自動でインストールを開始します。",
                        "새 버전 설치 파일이 다운로드되었습니다. OPAirDrop에 '알 수 없는 앱 설치' 권한을 허용하면 돌아왔을 때 자동으로 설치가 시작됩니다."),
                13.5f, false, subColor);
        intro.setLineSpacing(0f, 1.3f);
        content.addView(intro, chrome.margins(10, 0));

        final Dialog[] ref = new Dialog[1];
        LinearLayout actions = chrome.row();
        TextView cancel = chrome.ghostButton(L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소"), v -> {
            pendingInstallApk = null;
            if (ref[0] != null) {
                ref[0].dismiss();
            }
        });
        GlassDialog.styleDialogSecondary(chrome, S, cancel);

        TextView grant = chrome.mainButton(L10n.tr("前往授权", "前往授權", "Grant Permission", "許可へ進む", "권한 허용"), v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + host.getPackageName()));
                host.startActivity(intent);
            } catch (ActivityNotFoundException ignored) {
                chrome.say(L10n.tr(
                        "无法打开安装权限设置页，请手动在系统设置中开启",
                        "無法開啟安裝權限設定頁，請手動於系統設定中開啟",
                        "Cannot open install permission settings; please enable manually in Settings",
                        "インストール許可設定を開けません。システム設定から手動で有効にしてください",
                        "설치 권한 설정을 열 수 없습니다. 시스템 설정에서 직접 허용해 주세요"));
            }
        });
        GlassDialog.styleDialogPrimary(chrome, S, grant);

        int btnH = chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams leftLp = chrome.mm(0, btnH, 1f);
        leftLp.rightMargin = chrome.dp(GlassDialog.DIALOG_BUTTON_GAP_DP);
        actions.addView(cancel, leftLp);
        actions.addView(grant, chrome.mm(0, btnH, 1f));
        content.addView(actions, chrome.margins(18, 0));

        Dialog dialog = GlassDialog.create(host, chrome, content, false, 0.86f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ref[0] = dialog;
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
