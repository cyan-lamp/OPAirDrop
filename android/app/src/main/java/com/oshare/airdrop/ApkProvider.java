package com.oshare.airdrop;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * 仅向系统安装器提供应用缓存目录 {@code cache/updates/} 下已下载 APK 的只读内容 URI。
 * 不依赖 AndroidX FileProvider，严格限制目录防止路径穿越。
 */
public final class ApkProvider extends ContentProvider {

    public static final String UPDATES_DIR = "updates";
    private static final String MIME_APK = "application/vnd.android.package-archive";

    public static String authority(Context context) {
        return context.getPackageName() + ".apkprovider";
    }

    public static Uri uriFor(Context context, File apkFile) {
        return new Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(apkFile.getName())
                .build();
    }

    public static File updatesDir(Context context) {
        File dir = new File(context.getCacheDir(), UPDATES_DIR);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return MIME_APK;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        File file = resolve(uri);
        if (file == null || !file.isFile()) {
            return null;
        }
        String[] cols = projection != null && projection.length > 0
                ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = file.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        if (file == null || !file.isFile()) {
            throw new FileNotFoundException("APK not found: " + uri);
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    private File resolve(Uri uri) {
        Context ctx = getContext();
        if (ctx == null || uri == null) {
            return null;
        }
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || !name.endsWith(".apk")
                || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }
        try {
            File base = updatesDir(ctx).getCanonicalFile();
            File target = new File(base, name).getCanonicalFile();
            if (!target.getPath().startsWith(base.getPath() + File.separator)) {
                return null;
            }
            return target;
        } catch (IOException ignored) {
            return null;
        }
    }
}
