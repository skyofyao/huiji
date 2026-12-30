package com.skyofyao.huiji;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

/** Creates a persistent local archive and hands it to a user-selected upload app. */
public final class MeetingShare {
    public static final String BAIDU_PACKAGE = "com.baidu.netdisk";
    private MeetingShare() { }

    /** Run on a background thread. Completed ZIPs remain until explicitly cleaned by the user. */
    public static File prepare(Context context, NativeStore store, String meetingId) throws IOException {
        if (context == null || store == null || meetingId == null || meetingId.isEmpty()) throw new IOException("请先选择会议");
        return prepareArchive(context, store, meetingId, false);
    }

    /** Generates only the selected report; the receiving app reads the completed ZIP later. */
    public static File prepareTalk(Context context, NativeStore store, String talkId) throws IOException {
        if (context == null || store == null || talkId == null || talkId.isEmpty()) throw new IOException("请先选择一场报告");
        return prepareArchive(context, store, talkId, true);
    }

    private static File prepareArchive(Context context, NativeStore store, String id, boolean singleTalk) throws IOException {
        File root = ShareExportProvider.exportDirectory(context.getFilesDir());
        if ((!root.isDirectory() && !root.mkdirs()) || !root.isDirectory()) throw new IOException("无法创建共享导出目录");
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String name = "huiji-" + stamp + "-" + UUID.randomUUID().toString().toLowerCase(Locale.US) + ".zip";
        File completed = ShareExportProvider.resolveExport(context.getFilesDir(), name, false);
        File partial = new File(root, "." + name + ".pending");
        if (!partial.createNewFile()) throw new IOException("无法创建会议导出文件");
        boolean committed = false;
        try {
            try (FileOutputStream out = new FileOutputStream(partial)) {
                MeetingArchive archive = new MeetingArchive(store);
                if (singleTalk) archive.exportTalk(id, out);
                else archive.exportMeeting(id, out);
                out.flush(); out.getFD().sync();
            }
            if (partial.length() < 22 || completed.exists() || !partial.renameTo(completed))
                throw new IOException("无法完成会议 ZIP，请释放手机空间后重试");
            committed = true;
            return ShareExportProvider.resolveExport(context.getFilesDir(), name, true);
        } finally {
            // Never delete a completed handoff: the receiving app may read/upload asynchronously.
            if (!committed && partial.exists()) partial.delete();
        }
    }

    /** Read-only URI grants travel with ClipData and ACTION_SEND, never a file:// path. */
    static Intent shareIntent(Context context, File file) throws IOException {
        Uri uri = ShareExportProvider.uriForFile(context, file);
        Intent intent = new Intent(Intent.ACTION_SEND).setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, "会记报告资料")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("会记报告 ZIP", uri));
        return intent;
    }

    /** Launch on the UI thread. Returning from this method does not prove any cloud upload. */
    public static void open(Activity activity, File file, boolean preferBaidu) throws IOException {
        Intent send = shareIntent(activity, file);
        if (preferBaidu) {
            Intent baidu = new Intent(send).setPackage(BAIDU_PACKAGE);
            if (baidu.resolveActivity(activity.getPackageManager()) != null) {
                try { activity.startActivity(baidu); return; }
                catch (ActivityNotFoundException | SecurityException ignored) { /* Fall back to the normal chooser. */ }
            }
        }
        Intent chooser = Intent.createChooser(send, "发送报告 ZIP · 在接收应用中确认保存位置");
        chooser.setClipData(send.getClipData());
        chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        activity.startActivity(chooser);
    }
}
