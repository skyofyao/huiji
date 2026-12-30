package com.skyofyao.huiji;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.List;
import java.util.regex.Pattern;

/** Serves only completed meeting ZIPs through per-URI, temporary, read-only grants. */
public final class ShareExportProvider extends ContentProvider {
    public static final String AUTHORITY = "com.skyofyao.huiji.exports";
    static final String DIRECTORY = "shared-exports";
    private static final Pattern NAME = Pattern.compile("huiji-[0-9]{8}-[0-9]{6}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.zip");

    @Override public void attachInfo(Context context, ProviderInfo info) {
        if (info.exported || !info.grantUriPermissions || !AUTHORITY.equals(info.authority))
            throw new SecurityException("会议共享服务必须私有且仅允许逐文件临时授权");
        super.attachInfo(context, info);
    }

    @Override public boolean onCreate() { return true; }

    /** Root and final target must remain direct, canonical children; no symlink escapes. */
    static File exportDirectory(File filesDir) throws IOException {
        File root = new File(filesDir.getCanonicalFile(), DIRECTORY);
        File canonical = root.getCanonicalFile();
        if (!root.equals(canonical)) throw new IOException("共享导出目录无效");
        return canonical;
    }

    static File resolveExport(File filesDir, String name, boolean requireExisting) throws IOException {
        if (name == null || !NAME.matcher(name).matches()) throw new IOException("不支持的共享文件名");
        File root = exportDirectory(filesDir), file = new File(root, name), canonical = file.getCanonicalFile();
        if (!file.equals(canonical) || !root.equals(canonical.getParentFile())) throw new IOException("共享文件超出导出目录");
        if (requireExisting) {
            if (!canonical.isFile() || canonical.length() < 22) throw new FileNotFoundException("会议 ZIP 不存在或未完成");
            // Our exporter writes ordinary ZIPs without a comment. Do not expose arbitrary
            // private bytes merely because a file has been given an allowed .zip name.
            try (RandomAccessFile archive = new RandomAccessFile(canonical, "r")) {
                int header = archive.readInt();
                if (header != 0x504b0304 && header != 0x504b0506) throw new IOException("共享文件不是 ZIP");
                archive.seek(archive.length() - 22);
                if (archive.readInt() != 0x504b0506) throw new IOException("共享 ZIP 尚未完整保存");
            }
        }
        return canonical;
    }

    public static Uri uriForFile(Context context, File file) throws IOException {
        File resolved = resolveExport(context.getFilesDir(), file.getName(), true);
        if (!resolved.equals(file.getCanonicalFile())) throw new IOException("只能分享会记生成的会议 ZIP");
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(resolved.getName()).build();
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        try {
            if (uri == null || !"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority())
                    || uri.getQuery() != null || uri.getFragment() != null) throw new IOException("不支持的共享 URI");
            List<String> parts = uri.getPathSegments();
            if (parts.size() != 1 || !uri.getEncodedPath().equals("/" + parts.get(0))) throw new IOException("不支持的共享路径");
            Context context = getContext();
            if (context == null) throw new IOException("共享服务不可用");
            return resolveExport(context.getFilesDir(), parts.get(0), true);
        } catch (IOException | RuntimeException e) {
            FileNotFoundException failure = new FileNotFoundException("无法读取此会议 ZIP");
            failure.initCause(e); throw failure;
        }
    }

    @Override public String getType(Uri uri) {
        try { resolve(uri); return "application/zip"; }
        catch (FileNotFoundException e) { throw new IllegalArgumentException("无效的会议 ZIP", e); }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try { file = resolve(uri); }
        catch (FileNotFoundException e) { throw new IllegalArgumentException("无效的会议 ZIP", e); }
        String[] requested = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        java.util.ArrayList<String> columns = new java.util.ArrayList<>();
        java.util.ArrayList<Object> values = new java.util.ArrayList<>();
        for (String column : requested) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) { columns.add(column); values.add(file.getName()); }
            else if (OpenableColumns.SIZE.equals(column)) { columns.add(column); values.add(file.length()); }
        }
        MatrixCursor cursor = new MatrixCursor(columns.toArray(new String[0]), 1);
        cursor.addRow(values.toArray(new Object[0]));
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("会议 ZIP 仅允许只读访问");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("共享 ZIP 为只读"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("共享 ZIP 为只读"); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("请在会记中清理本地导出文件"); }
}
