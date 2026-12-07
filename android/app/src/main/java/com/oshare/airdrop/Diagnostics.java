package com.oshare.airdrop;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 诊断日志落盘、自动清理（保留最近 7 天）、查看与导出。
 *
 * <p>默认存放在应用私有目录 {@code /data/user/0/<pkg>/files/logs/airdrop-YYYY-MM-DD.log}，
 * 避免常驻写入公共存储产生冗余文件与 MediaStore 开销；用户需要排查或分享日志时，在设置页点
 * 「导出日志」即可复制一份到 {@code /sdcard/Documents/AirDrop}。
 */
public final class Diagnostics {

    /** 导出到公共存储的相对路径。 */
    public static final String FOLDER = Environment.DIRECTORY_DOCUMENTS + "/AirDrop";

    /** 导出目录的直观路径显示。 */
    public static final String PATH = "/sdcard/" + FOLDER;

    /** 私有日志子目录名。 */
    private static final String LOG_DIR = "logs";

    /** 日志保留天数（超出自动清理）。 */
    private static final int RETENTION_DAYS = 7;

    /** 查看日志时的最大读取字节数（保留最新 256 KiB，防止超大文件撑爆界面）。 */
    private static final int VIEW_MAX_BYTES = 256 * 1024;

    private static final int FLUSH_LINES = 48;
    private static final long FLUSH_DELAY_MS = 1000;
    private static final Object LOCK = new Object();
    private static final Runnable FLUSH = Diagnostics::flush;

    private static final List<String> pending = new ArrayList<>();

    private static Context context;
    private static Handler worker;
    private static String lastCleanupDay;

    private Diagnostics() {}

    /** 接上进程并在后台清理超过 7 天的旧日志。 */
    public static void install(Context app) {
        if (app == null) {
            return;
        }
        context = app.getApplicationContext();
        HandlerThread thread = new HandlerThread("opairdrop-log");
        thread.setDaemon(true);
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(Diagnostics::pruneOldLogs);
    }

    /** 私有日志目录：/data/user/0/<pkg>/files/logs。 */
    public static File logDir(Context ctx) {
        Context base = ctx != null ? ctx.getApplicationContext() : context;
        File dir = new File(base.getFilesDir(), LOG_DIR);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /** 记一行诊断日志。 */
    public static void write(String level, String tag, String message) {
        if (context == null || worker == null) {
            return;
        }
        String line = stamp() + " " + letter(level) + "/" + tag + ": " + message + "\n";
        boolean flushNow;
        synchronized (LOCK) {
            pending.add(line);
            flushNow = pending.size() >= FLUSH_LINES;
        }
        if (flushNow) {
            worker.post(FLUSH);
        } else {
            worker.removeCallbacks(FLUSH);
            worker.postDelayed(FLUSH, FLUSH_DELAY_MS);
        }
    }

    /** 把缓冲行写入当天私有日志文件。 */
    public static void flush() {
        List<String> batch;
        synchronized (LOCK) {
            if (pending.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(pending);
            pending.clear();
        }
        if (context == null) {
            return;
        }
        String day = today();
        if (!day.equals(lastCleanupDay)) {
            lastCleanupDay = day;
            pruneOldLogs();
        }
        File target = new File(logDir(context), "airdrop-" + day + ".log");
        StringBuilder text = new StringBuilder();
        for (String line : batch) {
            text.append(line);
        }
        try (FileOutputStream out = new FileOutputStream(target, true)) {
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException failed) {
            android.util.Log.w("OPAirDrop", "diagnostics not written: " + failed);
        }
    }

    /** 自动清理 7 天前的旧日志文件。 */
    public static void pruneOldLogs() {
        if (context == null) {
            return;
        }
        File dir = logDir(context);
        File[] files = dir.listFiles((d, name) -> name.startsWith("airdrop-") && name.endsWith(".log"));
        if (files == null || files.length == 0) {
            return;
        }
        long cutoff = System.currentTimeMillis() - RETENTION_DAYS * 86_400_000L;
        for (File f : files) {
            long ts = parseLogDateMs(f.getName(), f.lastModified());
            if (ts < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /**
     * 读取当前私有目录中最新的日志内容（先 flush，再按时间顺序拼接最新至多 256 KiB）。
     * 建议在后台线程调用。
     */
    public static String readRecentLogs(Context ctx) {
        flush();
        File[] files = listLogFiles(ctx);
        if (files.length == 0) {
            return "";
        }
        // 从最新文件往回读，确保始终看到最近日志。
        List<File> chosen = new ArrayList<>();
        long total = 0;
        for (int i = files.length - 1; i >= 0; i--) {
            chosen.add(0, files[i]);
            total += files[i].length();
            if (total >= VIEW_MAX_BYTES) {
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        boolean truncated = false;
        for (int i = 0; i < chosen.size(); i++) {
            File f = chosen.get(i);
            if (chosen.size() > 1) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append("===== ").append(f.getName()).append(" =====\n");
            }
            byte[] data = readTail(f, VIEW_MAX_BYTES);
            if (f.length() > VIEW_MAX_BYTES) {
                truncated = true;
            }
            sb.append(new String(data, StandardCharsets.UTF_8));
        }
        if (truncated) {
            sb.insert(0, "（日志较长，仅展示最新 256 KB；完整内容请点击「导出日志」）\n\n");
        }
        return sb.toString();
    }

    /**
     * 将私有目录中的所有留存日志复制到 {@code /sdcard/Documents/AirDrop}。
     *
     * @return 成功导出的文件数量
     */
    public static int exportToDocuments(Context ctx) throws IOException {
        flush();
        File[] files = listLogFiles(ctx);
        if (files.length == 0) {
            return 0;
        }
        ContentResolver resolver = ctx.getApplicationContext().getContentResolver();
        int exported = 0;
        for (File file : files) {
            byte[] bytes = readAll(file);
            if (bytes.length == 0) {
                continue;
            }
            writeToMediaStore(resolver, file.getName(), bytes);
            exported++;
        }
        return exported;
    }

    private static File[] listLogFiles(Context ctx) {
        File dir = logDir(ctx);
        File[] files = dir.listFiles((d, name) -> name.startsWith("airdrop-") && name.endsWith(".log"));
        if (files == null || files.length == 0) {
            return new File[0];
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        return files;
    }

    private static void writeToMediaStore(ContentResolver resolver, String name, byte[] bytes)
            throws IOException {
        Uri existing = findExistingExport(resolver, name);
        if (existing != null) {
            try (OutputStream out = resolver.openOutputStream(existing, "wt")) {
                if (out != null) {
                    out.write(bytes);
                    return;
                }
            } catch (IOException | RuntimeException ignored) {
                // 旧记录失效则重建。
            }
        }
        ContentValues row = new ContentValues();
        row.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        row.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        row.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER + "/");
        row.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = resolver.insert(collection, row);
        if (uri == null) {
            throw new IOException("MediaStore.insert returned null for " + name);
        }
        try (OutputStream out = resolver.openOutputStream(uri, "w")) {
            if (out == null) {
                throw new IOException("no stream for " + uri);
            }
            out.write(bytes);
        } catch (IOException | RuntimeException failed) {
            try {
                resolver.delete(uri, null, null);
            } catch (RuntimeException ignored) {
                // ignore
            }
            throw failed;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        resolver.update(uri, done, null, null);
    }

    private static Uri findExistingExport(ContentResolver resolver, String name) {
        Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] columns = {MediaStore.MediaColumns._ID};
        String where = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                + MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        String[] args = {FOLDER + "/", name};
        try (Cursor cursor = resolver.query(collection, columns, where, args, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return ContentUris.withAppendedId(collection, cursor.getLong(0));
            }
        } catch (RuntimeException ignored) {
            // ignore
        }
        return null;
    }

    private static byte[] readAll(File file) throws IOException {
        long len = file.length();
        if (len <= 0) {
            return new byte[0];
        }
        byte[] out = new byte[(int) Math.min(len, 16L * 1024 * 1024)];
        try (FileInputStream in = new FileInputStream(file)) {
            int offset = 0;
            while (offset < out.length) {
                int n = in.read(out, offset, out.length - offset);
                if (n < 0) {
                    break;
                }
                offset += n;
            }
            return offset == out.length ? out : Arrays.copyOf(out, offset);
        }
    }

    private static byte[] readTail(File file, int maxBytes) {
        try (FileInputStream in = new FileInputStream(file)) {
            long len = file.length();
            if (len <= 0) {
                return new byte[0];
            }
            long skip = Math.max(0, len - maxBytes);
            if (skip > 0) {
                long skipped = in.skip(skip);
                while (skipped < skip) {
                    long step = in.skip(skip - skipped);
                    if (step <= 0) {
                        break;
                    }
                    skipped += step;
                }
            }
            int toRead = (int) Math.min(len, maxBytes);
            byte[] buf = new byte[toRead];
            int offset = 0;
            while (offset < toRead) {
                int n = in.read(buf, offset, toRead - offset);
                if (n < 0) {
                    break;
                }
                offset += n;
            }
            // 若从中间截断，对齐到下一行开头避免半个 UTF-8 字符。
            int start = 0;
            if (skip > 0) {
                while (start < offset && buf[start] != '\n') {
                    start++;
                }
                if (start < offset) {
                    start++;
                }
            }
            return Arrays.copyOfRange(buf, start, offset);
        } catch (IOException ignored) {
            return new byte[0];
        }
    }

    private static long parseLogDateMs(String fileName, long fallback) {
        try {
            // airdrop-yyyy-MM-dd.log
            String datePart = fileName.substring("airdrop-".length(), fileName.length() - ".log".length());
            Date parsed = new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(datePart);
            return parsed != null ? parsed.getTime() : fallback;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String stamp() {
        return new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private static char letter(String level) {
        if (level == null || level.isEmpty()) {
            return 'I';
        }
        return Character.toUpperCase(level.charAt(0));
    }
}
