package com.shenshang.lvxia;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * 只读文件出口。解出来的文件要通过 content:// 交给别的 App 打开
 * （Android 7 以后不允许 file:// 出去了）。
 */
public class ExportProvider extends ContentProvider {

    public static final String AUTHORITY = "com.shenshang.lvxia.files";

    public static Uri uriFor(File f) {
        return Uri.parse("content://" + AUTHORITY + "/" + Uri.encode(f.getAbsolutePath()));
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        String path = uri.getPath();
        if (path == null || path.isEmpty()) throw new FileNotFoundException("empty path");
        File f = new File(path);
        try {
            String canon = f.getCanonicalPath();
            String root = Environment.getExternalStorageDirectory().getCanonicalPath() + File.separator;
            File ext = getContext() == null ? null : getContext().getExternalFilesDir(null);
            String appExt = ext == null ? root : ext.getCanonicalPath() + File.separator;
            if (!canon.startsWith(root) && !canon.startsWith(appExt)) {
                throw new FileNotFoundException("outside sandbox: " + canon);
            }
            return new File(canon);
        } catch (IOException e) {
            throw new FileNotFoundException(String.valueOf(e.getMessage()));
        }
    }

    @Override
    public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        if (!f.exists()) throw new FileNotFoundException(f.getAbsolutePath());
        int m = ParcelFileDescriptor.MODE_READ_ONLY;
        if (mode != null && mode.contains("w")) {
            m = ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE;
        }
        return ParcelFileDescriptor.open(f, m);
    }

    @Override
    public String getType(Uri uri) {
        String path = uri.getPath();
        return path == null ? "application/octet-stream" : Util.mimeOf(path);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
