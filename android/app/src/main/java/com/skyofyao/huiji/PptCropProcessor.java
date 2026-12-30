package com.skyofyao.huiji;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** Bounded image decoding and perspective correction. Original files are never rewritten. */
public final class PptCropProcessor {
    private PptCropProcessor() {}

    public static File processedFile(NativeStore store, String slideId) {
        // Same deterministic name used by NativeStore.processedPhotoFile and archive interchange.
        return new File(store.photoFile(slideId).getParentFile(), NativeStore.hexId(slideId) + ".ppt.jpg");
    }

    /** EXIF (including mirrored images) and the user's rotation are baked into the decoded pixels. */
    public static Bitmap readUpright(File file, int manualRotation, int maximumEdge) throws IOException {
        if (manualRotation % 90 != 0) throw new IOException("页面旋转角度无效，请先恢复为 90° 的倍数");
        int max = Math.max(320, Math.min(2400, maximumEdge));
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 50000 || bounds.outHeight > 50000)
            throw new IOException("无法读取原始照片");
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / sample > max * 2) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options(); options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap source = null, output = null;
        try {
            source = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            if (source == null) throw new IOException("无法解码原始照片");
            if (Math.max(source.getWidth(), source.getHeight()) > max) {
                double scale = max / (double) Math.max(source.getWidth(), source.getHeight());
                Bitmap smaller = Bitmap.createScaledBitmap(source, Math.max(1, (int) Math.round(source.getWidth() * scale)),
                        Math.max(1, (int) Math.round(source.getHeight() * scale)), true);
                if (smaller != source) source.recycle(); source = smaller;
            }
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try { orientation = new ExifInterface(file.getAbsolutePath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL); }
            catch (IOException ignored) { /* PNG/WebP without EXIF still has a known, unrotated pixel basis. */ }
            int rotation = ((manualRotation % 360) + 360) % 360;
            if ((orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) && rotation == 0) return source;
            boolean swap = orientation >= 5 && orientation <= 8;
            if (rotation % 180 != 0) swap = !swap;
            int width = swap ? source.getHeight() : source.getWidth(), height = swap ? source.getWidth() : source.getHeight();
            float[] from = {0, 0, source.getWidth(), 0, 0, source.getHeight()};
            float[] to = new float[6];
            for (int i = 0; i < 3; i++) {
                double[] p = orient(i == 1 ? 1 : 0, i == 2 ? 1 : 0, orientation);
                p = rotate(p[0], p[1], rotation);
                to[i * 2] = (float) (p[0] * width); to[i * 2 + 1] = (float) (p[1] * height);
            }
            Matrix transform = new Matrix();
            if (!transform.setPolyToPoly(from, 0, to, 0, 3)) throw new IOException("无法校正照片方向");
            output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(output); canvas.drawColor(Color.WHITE);
            canvas.drawBitmap(source, transform, new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG));
            source.recycle(); return output;
        } catch (OutOfMemoryError failure) {
            if (source != null && !source.isRecycled()) source.recycle();
            if (output != null && !output.isRecycled()) output.recycle();
            throw new IOException("照片较大，当前内存不足，请关闭其他应用后再试", failure);
        } catch (IOException | RuntimeException failure) {
            if (source != null && !source.isRecycled()) source.recycle();
            if (output != null && !output.isRecycled()) output.recycle();
            throw failure;
        }
    }

    public static PptPageDetector.Result detect(Bitmap source) {
        Bitmap small = source;
        if (Math.max(source.getWidth(), source.getHeight()) > 640) {
            double scale = 640.0 / Math.max(source.getWidth(), source.getHeight());
            small = Bitmap.createScaledBitmap(source, Math.max(1, (int) Math.round(source.getWidth() * scale)),
                    Math.max(1, (int) Math.round(source.getHeight() * scale)), true);
        }
        try {
            int[] pixels = new int[small.getWidth() * small.getHeight()];
            small.getPixels(pixels, 0, small.getWidth(), 0, 0, small.getWidth(), small.getHeight());
            return PptPageDetector.detect(pixels, small.getWidth(), small.getHeight());
        } finally { if (small != source) small.recycle(); }
    }

    public static Bitmap crop(Bitmap source, double[] points) throws IOException {
        if (source == null || source.isRecycled() || !PptPageDetector.validQuadrilateral(points, .01)) throw new IOException("四角无效，请重新框选页面");
        float[] from = new float[8];
        for (int i = 0; i < 4; i++) { from[i * 2] = (float) (points[i * 2] * source.getWidth()); from[i * 2 + 1] = (float) (points[i * 2 + 1] * source.getHeight()); }
        double width = Math.max(distance(from, 0, 1), distance(from, 3, 2));
        double height = Math.max(distance(from, 0, 3), distance(from, 1, 2));
        double scale = Math.min(1, 2400 / Math.max(width, height));
        int w = Math.max(32, (int) Math.round(width * scale)), h = Math.max(32, (int) Math.round(height * scale));
        Matrix transform = new Matrix(); float[] to = {0, 0, w, 0, w, h, 0, h};
        if (!transform.setPolyToPoly(from, 0, to, 0, 4)) throw new IOException("无法校正透视，请重新调整四角");
        Bitmap output;
        try { output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); }
        catch (OutOfMemoryError failure) { throw new IOException("内存不足，暂时无法生成裁剪图", failure); }
        Canvas canvas = new Canvas(output); canvas.drawColor(Color.WHITE);
        canvas.drawBitmap(source, transform, new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));
        return output;
    }

    /** JPEG is committed before metadata; a failed metadata commit restores the previous derived image. */
    public static void save(NativeStore store, String slideId, int baseRotation, double[] points, boolean detected) throws IOException {
        if (!PptPageDetector.validQuadrilateral(points, .01)) throw new IOException("页面四角无效");
        String activityKey = "ppt-save:" + UUID.randomUUID();
        store.beginActivity(activityKey);
        File pending = null;
        Bitmap source = null, result = null;
        try {
            JSONObject existing = store.get("slides", slideId);
            if (existing == null || store.get("talks", existing.optString("talkId")) == null)
                throw new IOException("这页 PPT 或所属报告已被删除");
            File target = processedFile(store, slideId);
            pending = new File(target.getParentFile(), target.getName() + ".pending-" + UUID.randomUUID());
            File previous = new File(target.getParentFile(), target.getName() + ".previous-" + UUID.randomUUID());
            source = readUpright(store.photoFile(slideId), baseRotation, 2400); result = crop(source, points);
            try (FileOutputStream out = new FileOutputStream(pending)) {
                if (!result.compress(Bitmap.CompressFormat.JPEG, 92, out)) throw new IOException("无法保存裁剪图片");
                out.flush(); out.getFD().sync();
            }
            JSONArray values = new JSONArray(); for (double p : points) values.put((Object) p);
            JSONObject metadata = NativeStore.json("version", 1, "points", values, "baseRotation", baseRotation,
                    "detected", detected, "updatedAt", Ui.iso());
            synchronized (store) {
                JSONObject slide = store.get("slides", slideId);
                if (slide == null) throw new IOException("这页 PPT 已被删除");
                if (slide.optInt("rotation") != baseRotation) throw new IOException("照片方向已发生变化，请重新打开裁剪");
                boolean hadPrevious = target.exists();
                if (hadPrevious) Files.move(target.toPath(), previous.toPath(), StandardCopyOption.ATOMIC_MOVE);
                boolean installed = false;
                try {
                    Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE); installed = true;
                    store.patch("slides", slideId, NativeStore.json("pptCrop", metadata));
                } catch (IOException | RuntimeException failure) {
                    if (installed) target.delete();
                    if (hadPrevious) {
                        try { Files.move(previous.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE); }
                        catch (IOException restoreError) { failure.addSuppressed(restoreError); }
                    }
                    throw failure;
                }
                previous.delete();
            }
        } catch (RuntimeException failure) { throw new IOException("保存裁剪失败：" + failure.getMessage(), failure); }
        finally {
            if (source != null && !source.isRecycled()) source.recycle();
            if (result != null && !result.isRecycled()) result.recycle();
            if (pending != null) pending.delete();
            store.endActivity(activityKey);
        }
    }

    public static void restore(NativeStore store, String slideId) throws IOException {
        synchronized (store) {
            JSONObject slide = store.get("slides", slideId);
            if (slide == null) throw new IOException("这页 PPT 已被删除");
            slide.remove("pptCrop"); store.put("slides", slide);
        }
        // Retain the derived cache until normal media cleanup; restoring never touches the original.
    }

    public static double[] points(JSONObject metadata) {
        if (metadata == null || metadata.optInt("version") != 1) return null;
        JSONArray a = metadata.optJSONArray("points");
        if (a == null || a.length() != 8) return null;
        double[] out = new double[8]; for (int i = 0; i < 8; i++) out[i] = a.optDouble(i, Double.NaN);
        return PptPageDetector.validQuadrilateral(out, .01) ? out : null;
    }
    private static double distance(float[] p, int a, int b) { return Math.hypot(p[a * 2] - p[b * 2], p[a * 2 + 1] - p[b * 2 + 1]); }
    private static double[] rotate(double x, double y, int degrees) {
        return degrees == 90 ? new double[]{1 - y, x} : degrees == 180 ? new double[]{1 - x, 1 - y}
                : degrees == 270 ? new double[]{y, 1 - x} : new double[]{x, y};
    }
    private static double[] orient(double x, double y, int orientation) {
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: return new double[]{1 - x, y};
            case ExifInterface.ORIENTATION_ROTATE_180: return new double[]{1 - x, 1 - y};
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: return new double[]{x, 1 - y};
            case ExifInterface.ORIENTATION_TRANSPOSE: return new double[]{y, x};
            case ExifInterface.ORIENTATION_ROTATE_90: return new double[]{1 - y, x};
            case ExifInterface.ORIENTATION_TRANSVERSE: return new double[]{1 - y, 1 - x};
            case ExifInterface.ORIENTATION_ROTATE_270: return new double[]{y, 1 - x};
            default: return new double[]{x, y};
        }
    }
}
