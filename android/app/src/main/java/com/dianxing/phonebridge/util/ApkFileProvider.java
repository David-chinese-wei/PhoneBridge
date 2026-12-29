package com.dianxing.phonebridge.util;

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

/**
 * 轻量只读 ContentProvider（项目不使用 AndroidX FileProvider），仅向系统安装器暴露
 * 应用私有目录 filesDir/updates/ 下已下载好的 .apk 文件，URI 格式：
 * content://<applicationId>.apks/<filename.apk>
 */
public class ApkFileProvider extends ContentProvider {
    public static final String DIR_NAME = "updates";
    private static final String MIME_APK = "application/vnd.android.package-archive";

    public static Uri uriFor(Context context, File apkFile) {
        return new Uri.Builder()
                .scheme("content")
                .authority(context.getPackageName() + ".apks")
                .appendPath(apkFile.getName())
                .build();
    }

    public static File updateDir(Context context) {
        return new File(context.getFilesDir(), DIR_NAME);
    }

    private File resolveSafe(Uri uri) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null) throw new FileNotFoundException("provider not attached");
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\")
                || name.contains("..") || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
            throw new FileNotFoundException("invalid apk name");
        }
        try {
            File dir = updateDir(ctx).getCanonicalFile();
            File f = new File(dir, name).getCanonicalFile();
            if (!dir.equals(f.getParentFile()) || !f.isFile()) {
                throw new FileNotFoundException("apk not found: " + name);
            }
            return f;
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new FileNotFoundException(String.valueOf(e.getMessage()));
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && mode.contains("w")) {
            throw new FileNotFoundException("read-only provider");
        }
        File f = resolveSafe(uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return MIME_APK;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolveSafe(uri);
            String[] cols = projection != null ? projection
                    : new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String col : cols) {
                if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                    row.add(f.getName());
                } else if (OpenableColumns.SIZE.equals(col)) {
                    row.add(f.length());
                } else {
                    row.add(null);
                }
            }
            return cursor;
        } catch (FileNotFoundException e) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
