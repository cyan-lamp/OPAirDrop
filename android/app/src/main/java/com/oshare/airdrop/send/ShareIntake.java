package com.oshare.airdrop.send;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.Log;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 把一次「分享」变成一个能发出的文件清单。
 *
 * <p># 零拷贝优先 + 虚拟流 1 MiB 拷贝兜底
 *
 * <p>不管文件大小，优先通过 {@link ParcelFileDescriptor} + {@code /proc/self/fd/<fd>} 检查底层
 * 真实本地文件是否可由本进程直接只读打开，且文件名与展示名一致；可读则直接引用原文件（0 拷贝、
 * 0 额外空间占用、10 GB 视频也能秒开）。网络协议和日志均只使用纯文件名，不暴露本地目录结构。
 *
 * <p>仅当 URI 为纯虚拟流、无直读权限或底层为无扩展名哈希缓存文件时，才回退到独立会话子目录
 * （{@code cacheDir/outgoing/<session>/}）以 1 MiB 缓冲区流式拷贝，并支持取消与进度回调。
 */
public final class ShareIntake {

    private static final String TAG = "OPAirDrop";

    /** 兜底复制出来的文件放这里，按会话分子目录隔离，随用随清。 */
    private static final String DIRECTORY = "outgoing";

    /** 兜底流式拷贝缓冲区：1 MiB，比旧 8 KiB 减少 128 倍系统调用。 */
    private static final int COPY_BUFFER_BYTES = 1024 * 1024;

    /** 进度回调最小间隔，避免主线程高频刷 UI。 */
    private static final long PROGRESS_INTERVAL_MS = 180L;

    /** 兜底拷贝进度回调。 */
    public interface Progress {
        void onProgress(long copiedBytes, long totalBytes);
    }

    /** 待发送的一条文件项：本地真实路径、SAF fd 零拷贝、或兜底临时副本。 */
    public static final class Item {
        public final File file;
        public final ParcelFileDescriptor pfd;
        public final String displayName;
        public final long length;

        private Item(File file, ParcelFileDescriptor pfd, String displayName, long length) {
            this.file = file;
            this.pfd = pfd;
            this.displayName = displayName;
            this.length = length;
        }

        public static Item ofFile(File file) {
            return new Item(file, null, file.getName(), file.length());
        }

        public static Item ofFd(ParcelFileDescriptor pfd, String displayName, long length) {
            return new Item(null, pfd, displayName, length);
        }

        public boolean isFd() {
            return pfd != null;
        }

        public void closeQuietly() {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 一次分享的结果：文件，或者为什么一个都没有。 */
    public static final class Batch {
        public final List<Item> items = new ArrayList<>();
        public int zeroCopyCount;
        public int fdZeroCopyCount;
        public int copiedCount;
        public boolean cancelled;
        public String problem;

        public void closeQuietly() {
            for (Item item : items) {
                item.closeQuietly();
            }
            items.clear();
        }
    }

    private ShareIntake() {}

    /**
     * 解析一条 {@code SEND}/{@code SEND_MULTIPLE} 意图。不要在主线程调用。
     */
    public static Batch resolve(Context context, Intent intent) {
        return resolve(context, intent, null, null);
    }

    /**
     * 解析一条 {@code SEND}/{@code SEND_MULTIPLE} 意图：优先零拷贝直读原文件，不可直读时
     * 以 1 MiB 缓冲区流式拷贝到独立会话缓存目录，支持取消与进度上报。不要在主线程调用。
     */
    public static Batch resolve(Context context, Intent intent,
                                AtomicBoolean cancelled, Progress progress) {
        Batch batch = new Batch();
        if (intent == null) {
            batch.problem = L10n.tr("没有可发送的内容", "沒有可傳送的內容", "Nothing to send", "送信できる内容がありません", "전송할 내용이 없습니다");
            return batch;
        }
        List<Uri> uris = new ArrayList<>();

        // EXTRA_STREAM 与 ClipData 是同一件事的两种说法，新版系统两个都填。合并时按 URI
        // 去重：同一张图被列两次，对面会收到两个同名文件，而第二个是「photo (1).jpg」。
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int index = 0; index < clip.getItemCount(); index++) {
                add(uris, clip.getItemAt(index).getUri());
            }
        }
        Uri single = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        add(uris, single);
        ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
        if (many != null) {
            for (Uri uri : many) {
                add(uris, uri);
            }
        }

        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (uris.isEmpty() && (text == null || text.length() == 0)) {
            batch.problem = L10n.tr("这条分享里没有文件", "此分享不包含檔案", "No files in this share", "共有にファイルが含まれていません", "공유된 항목에 파일이 없습니다");
            return batch;
        }

        File rootDir = new File(context.getCacheDir(), DIRECTORY);
        // 仅在无发送活跃时清理旧残留目录；新会话使用独立子目录，绝不踩踏并发中的拷贝。
        if (!SendSession.busy()) {
            pruneOldSessions(rootDir);
        }
        File sessionDir = null;

        // 延迟估算总字节数：只有真回退到流式拷贝时才查 ContentResolver，避免零拷贝路径多跑查询。
        long estimatedTotal = -1L;
        long[] copiedSoFar = new long[]{0L};
        Set<String> usedNames = new HashSet<>();

        for (Uri uri : uris) {
            if (isCancelled(cancelled)) {
                batch.cancelled = true;
                batch.closeQuietly();
                deleteQuietly(sessionDir);
                return batch;
            }
            String displayName = name(context, uri);
            File direct = !usedNames.contains(displayName.toLowerCase(Locale.ROOT))
                    ? tryDirectFile(context, uri, displayName)
                    : null;
            if (direct != null) {
                usedNames.add(direct.getName().toLowerCase(Locale.ROOT));
                batch.items.add(Item.ofFile(direct));
                batch.zeroCopyCount++;
                copiedSoFar[0] += direct.length();
                continue;
            }
            String uniqueDisplay = uniqueName(usedNames, displayName);
            Item fdItem = tryDirectFd(context, uri, uniqueDisplay);
            if (fdItem != null) {
                usedNames.add(uniqueDisplay.toLowerCase(Locale.ROOT));
                batch.items.add(fdItem);
                batch.fdZeroCopyCount++;
                copiedSoFar[0] += fdItem.length;
                continue;
            }
            if (estimatedTotal < 0L) {
                estimatedTotal = 0L;
                for (Uri u : uris) {
                    long sz = querySize(context, u);
                    if (sz > 0) {
                        estimatedTotal += sz;
                    }
                }
            }
            if (sessionDir == null) {
                sessionDir = new File(rootDir, "s-" + System.currentTimeMillis() + "-"
                        + UUID.randomUUID().toString().substring(0, 8));
                if (!sessionDir.isDirectory() && !sessionDir.mkdirs()) {
                    batch.problem = L10n.tr("无法创建临时目录", "無法建立暫存目錄", "Could not create temp directory", "一時フォルダを作成できません", "임시 폴더를 만들 수 없습니다");
                    batch.closeQuietly();
                    return batch;
                }
            }
            try {
                File copied = copy(context, uri, uniqueDisplay, sessionDir,
                        cancelled, progress, copiedSoFar, estimatedTotal);
                if (copied == null || isCancelled(cancelled)) {
                    batch.cancelled = true;
                    batch.closeQuietly();
                    deleteQuietly(sessionDir);
                    return batch;
                }
                usedNames.add(copied.getName().toLowerCase(Locale.ROOT));
                batch.items.add(Item.ofFile(copied));
                batch.copiedCount++;
            } catch (Exception failed) {
                if (isCancelled(cancelled)) {
                    batch.cancelled = true;
                    batch.closeQuietly();
                    deleteQuietly(sessionDir);
                    return batch;
                }
                Log.w(TAG, "cannot take uri: " + failed.getClass().getSimpleName()
                        + ": " + failed.getMessage());
                // 一张图坏了不该让其余九张发不出去，但也不能悄悄少发：问题记下来，页面会说。
                batch.problem = L10n.tr("有一个文件读不出来，已跳过", "有一個檔案無法讀取，已略過", "One file could not be read and was skipped", "読み込めないファイルを 1 件スキップしました", "읽을 수 없는 파일 1개를 건너뛰었습니다");
            }
        }
        if (!uris.isEmpty() && batch.items.isEmpty() && batch.problem == null) {
            batch.problem = L10n.tr("没有文件能读出来", "沒有可讀取的檔案", "No readable files found", "読み込めるファイルがありません", "읽을 수 있는 파일이 없습니다");
        }

        if (text != null && text.length() > 0 && !isCancelled(cancelled)) {
            if (sessionDir == null) {
                sessionDir = new File(rootDir, "s-" + System.currentTimeMillis() + "-"
                        + UUID.randomUUID().toString().substring(0, 8));
                if (!sessionDir.isDirectory() && !sessionDir.mkdirs()) {
                    batch.problem = L10n.tr("无法创建临时目录", "無法建立暫存目錄", "Could not create temp directory", "一時フォルダを作成できません", "임시 폴더를 만들 수 없습니다");
                    batch.closeQuietly();
                    return batch;
                }
            }
            try {
                File written = write(sessionDir, uniqueName(usedNames, L10n.tr("分享的文字.txt", "分享的文字.txt", "Shared text.txt", "共有テキスト.txt", "공유된 텍스트.txt")),
                        text.toString().getBytes(StandardCharsets.UTF_8));
                usedNames.add(written.getName().toLowerCase(Locale.ROOT));
                batch.items.add(Item.ofFile(written));
                batch.copiedCount++;
            } catch (Exception failed) {
                batch.problem = L10n.fmt("文字存不下来：%s", "無法儲存文字：%s", "Could not save text: %s", "テキストを保存できません：%s", "텍스트 저장 실패: %s", failed.getMessage());
            }
        }
        return batch;
    }

    private static boolean isCancelled(AtomicBoolean cancelled) {
        return cancelled != null && cancelled.get();
    }

    /**
     * 尝试零拷贝直读：解析底层真实文件路径并验证本进程可直接只读打开，同时保证文件名与展示名一致
     * （避免把无扩展名的哈希缓存文件名发给对端）。不打印任何目录路径。
     */
    private static File tryDirectFile(Context context, Uri uri, String displayName) {
        try {
            if (ContentResolver.SCHEME_FILE.equals(uri.getScheme())) {
                String path = uri.getPath();
                if (path != null && !path.isEmpty()) {
                    return verifyDirectReadable(new File(path), displayName);
                }
                return null;
            }
            try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r")) {
                if (pfd == null) {
                    return null;
                }
                String target = Os.readlink("/proc/self/fd/" + pfd.getFd());
                if (target == null || !target.startsWith("/") || target.endsWith(" (deleted)")) {
                    return null;
                }
                // Android FUSE / MediaProvider 下 /mnt/pass_through/... 或 /storage/emulated/... 均可尝试直读
                return verifyDirectReadable(new File(target), displayName);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static File verifyDirectReadable(File candidate, String displayName) {
        if (!candidate.isFile() || !candidate.canRead()) {
            return null;
        }
        String realName = candidate.getName();
        if (realName.isEmpty()) {
            return null;
        }
        // 若系统报了明确的展示名，要求与底层文件名一致（或展示名本身是缺省名“文件”），
        // 避免把第三方应用无扩展名的随机缓存文件名发给对端。
        if (displayName != null && !displayName.equals("文件")
                && !realName.equalsIgnoreCase(displayName)) {
            return null;
        }
        // 实测能以 FileInputStream 直接打开（排除 FUSE/SELinux 假 canRead）。
        try (FileInputStream ignored = new FileInputStream(candidate)) {
            return candidate;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 第二档零拷贝：对 Android 分区存储 / SAF {@code content://} URI 直接持有只读
     * {@link ParcelFileDescriptor}，验证其底层为可 seek 的常规文件（{@code S_ISREG}），
     * 发送时通过 {@code fd:<num>:<displayName>} 直接交给 Rust 打包层流式读取，0 拷贝、0 磁盘占用。
     */
    private static Item tryDirectFd(Context context, Uri uri, String displayName) {
        if (ContentResolver.SCHEME_FILE.equals(uri.getScheme())) {
            return null;
        }
        ParcelFileDescriptor pfd = null;
        try {
            pfd = context.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) {
                return null;
            }
            StructStat st = Os.fstat(pfd.getFileDescriptor());
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size < 0) {
                pfd.close();
                return null;
            }
            // 确认支持随机定位到开头（重试或同面板发给第二台设备时需要 rewind）
            Os.lseek(pfd.getFileDescriptor(), 0L, OsConstants.SEEK_SET);
            return Item.ofFd(pfd, displayName, st.st_size);
        } catch (Throwable ignored) {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored2) {
                }
            }
            return null;
        }
    }

    private static String uniqueName(Set<String> usedNames, String name) {
        if (!usedNames.contains(name.toLowerCase(Locale.ROOT))) {
            return name;
        }
        String stem = name;
        String extension = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            stem = name.substring(0, dot);
            extension = name.substring(dot);
        }
        for (int index = 2; index < 1000; index++) {
            String candidate = stem + " (" + index + ")" + extension;
            if (!usedNames.contains(candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
        }
        return System.currentTimeMillis() + "-" + name;
    }

    private static void add(List<Uri> uris, Uri uri) {
        if (uri != null && !uris.contains(uri)) {
            uris.add(uri);
        }
    }

    /** 兜底：以 1 MiB 缓冲区流式复制一个 URI 到临时目录，支持取消与进度上报。 */
    private static File copy(Context context, Uri uri, String name, File directory,
                             AtomicBoolean cancelled, Progress progress,
                             long[] copiedSoFar, long estimatedTotal) throws Exception {
        File target = unique(directory, name);
        ContentResolver resolver = context.getContentResolver();
        long lastReport = 0L;
        try (InputStream in = resolver.openInputStream(uri);
             OutputStream out = new FileOutputStream(target)) {
            if (in == null) {
                throw new IllegalStateException("打开后没有内容");
            }
            byte[] chunk = new byte[COPY_BUFFER_BYTES];
            int read;
            while ((read = in.read(chunk)) > 0) {
                if (isCancelled(cancelled)) {
                    out.close();
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    return null;
                }
                out.write(chunk, 0, read);
                copiedSoFar[0] += read;
                if (progress != null) {
                    long now = System.currentTimeMillis();
                    if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                        lastReport = now;
                        progress.onProgress(copiedSoFar[0], estimatedTotal);
                    }
                }
            }
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            throw e;
        }
        if (progress != null && !isCancelled(cancelled)) {
            progress.onProgress(copiedSoFar[0], estimatedTotal);
        }
        return target;
    }

    private static long querySize(Context context, Uri uri) {
        try (android.database.Cursor cursor = context.getContentResolver().query(
                uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getLong(0);
            }
        } catch (Exception ignored) {
        }
        return -1L;
    }

    private static File write(File directory, String name, byte[] content) throws Exception {
        File target = unique(directory, name);
        try (OutputStream out = new FileOutputStream(target)) {
            out.write(content);
        }
        return target;
    }

    /** 系统给的名字，拿不到就用 URI 的最后一段，再拿不到就叫「文件」。 */
    private static String name(Context context, Uri uri) {
        try (android.database.Cursor cursor = context.getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String shown = cursor.getString(0);
                if (shown != null && !shown.isBlank()) {
                    return clean(shown);
                }
            }
        } catch (Exception ignored) {
            // 有的 provider 不支持 query；名字只是好看，不值得为它失败。
        }
        String last = uri.getLastPathSegment();
        return clean(last == null || last.isBlank() ? "文件" : last);
    }

    /**
     * 去掉名字里的路径分隔符与控制字符。
     *
     * <p>名字是别人给的：一个 {@code ../../} 开头或者带 NUL 的名字，落到文件名上就是一次目录
     * 穿越。cpio 那一侧还会再挡一次（{@code safe_name}），这里挡是因为本地也不该建出那种文件。
     */
    private static String clean(String name) {
        String cleaned = name.replace('/', '_').replace('\\', '_').replace('\0', '_').trim();
        return cleaned.isEmpty() ? "文件" : cleaned;
    }

    /** 同名的第二个文件加序号，而不是覆盖第一个。 */
    private static File unique(File directory, String name) {
        File candidate = new File(directory, name);
        if (!candidate.exists()) {
            return candidate;
        }
        String stem = name;
        String extension = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            stem = name.substring(0, dot);
            extension = name.substring(dot);
        }
        for (int index = 2; index < 1000; index++) {
            candidate = new File(directory, stem + " (" + index + ")" + extension);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(directory, System.currentTimeMillis() + "-" + name);
    }

    /**
     * 清掉上一次残留的临时副本（保留最近 30 秒内仍在写入的会话目录，避免并发重开面板互踩）。
     */
    private static void pruneOldSessions(File root) {
        File[] entries = root.listFiles();
        if (entries == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (File entry : entries) {
            if (entry.isDirectory() && now - entry.lastModified() < 30_000L) {
                continue;
            }
            deleteQuietly(entry);
        }
    }

    private static void deleteQuietly(File target) {
        if (target == null || !target.exists()) {
            return;
        }
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteQuietly(child);
                }
            }
        }
        if (!target.delete()) {
            Log.w(TAG, "stale copy kept: " + target.getName());
        }
    }
}
