package com.dianxing.phonebridge.util;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * 把图片字节保存到系统相册（Pictures/PhoneBridge）：
 * - Android 10+ 走 MediaStore（无需存储权限，直接出现在相册）；
 * - Android 6~9 写入公共 Pictures/PhoneBridge 目录后触发媒体扫描，需要 WRITE_EXTERNAL_STORAGE。
 */
public final class GallerySaver {
    private GallerySaver() {
    }

    public static String saveJpeg(Context ctx, byte[] jpeg, String displayName) throws IOException {
        if (jpeg == null || jpeg.length == 0) {
            throw new IOException("图片数据为空");
        }
        if (Build.VERSION.SDK_INT >= 29) {
            return saveViaMediaStore(ctx, jpeg, displayName);
        }
        return saveLegacy(ctx, jpeg, displayName);
    }

    private static String saveViaMediaStore(Context ctx, byte[] jpeg, String displayName) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PhoneBridge");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            throw new IOException("无法在相册创建图片条目");
        }
        OutputStream os = null;
        try {
            os = cr.openOutputStream(uri);
            if (os == null) {
                throw new IOException("无法打开相册输出流");
            }
            os.write(jpeg);
            os.flush();
        } catch (IOException e) {
            try {
                cr.delete(uri, null, null);
            } catch (Throwable ignore) {
                // 回滚失败不影响抛出原始错误
            }
            throw e;
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Images.Media.IS_PENDING, 0);
        cr.update(uri, done, null, null);
        return uri.toString();
    }

    private static String saveLegacy(Context ctx, byte[] jpeg, String displayName) throws IOException {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "PhoneBridge");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建目录 " + dir.getAbsolutePath());
        }
        File file = new File(dir, displayName);
        FileOutputStream fos = new FileOutputStream(file);
        try {
            fos.write(jpeg);
            fos.flush();
        } finally {
            try {
                fos.close();
            } catch (Throwable ignore) {
                // ignore
            }
        }
        try {
            MediaScannerConnection.scanFile(ctx, new String[]{ file.getAbsolutePath() },
                    new String[]{ "image/jpeg" }, null);
        } catch (Throwable ignore) {
            // 扫描失败时文件仍在，系统下次扫描会收录
        }
        return file.getAbsolutePath();
    }
}
