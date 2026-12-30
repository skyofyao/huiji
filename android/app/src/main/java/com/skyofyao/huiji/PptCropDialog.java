package com.skyofyao.huiji;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Offline, reversible page correction: inspect the outline, preview the result, then explicitly apply. */
public final class PptCropDialog {
    private PptCropDialog() {}

    public static void show(Activity activity, NativeStore store, String slideId, Runnable onSaved) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        JSONObject slide = store.get("slides", slideId);
        if (slide == null) { Toast.makeText(activity, "找不到这页 PPT", Toast.LENGTH_SHORT).show(); return; }
        new Controller(activity, store, slide, onSaved).open();
    }

    private static final class Controller {
        final Activity activity;
        final NativeStore store;
        final String slideId;
        final int baseRotation;
        final JSONObject previousCrop;
        final Runnable onSaved;
        final Handler main = new Handler(Looper.getMainLooper());
        final ExecutorService work = Executors.newSingleThreadExecutor();
        Dialog dialog;
        CropView image;
        TextView status;
        Button manual, detect, preview, save, restore, cancel;
        Bitmap source, corrected;
        double[] points;
        boolean closed, busy, previewing, detected;
        Application.ActivityLifecycleCallbacks lifecycle;

        Controller(Activity activity, NativeStore store, JSONObject slide, Runnable onSaved) {
            this.activity = activity; this.store = store; this.slideId = slide.optString("id");
            this.baseRotation = slide.optInt("rotation"); this.previousCrop = slide.optJSONObject("pptCrop"); this.onSaved = onSaved;
        }

        void open() {
            dialog = new Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            LinearLayout root = Ui.column(activity); root.setPadding(dp(12), dp(12), dp(12), dp(12));
            root.setBackgroundColor(Ui.BG); root.setFitsSystemWindows(true);
            TextView title = Ui.text(activity, "校正 PPT 页面", 19, Ui.INK); root.addView(title);
            status = Ui.text(activity, "正在读取原图并识别页面边界…", 12, Ui.MUTED);
            status.setMinLines(2); root.addView(status, new LinearLayout.LayoutParams(-1, -2)); Ui.gap(root, 7);
            image = new CropView(activity, () -> {
                points = image.points.clone(); detected = false; previewing = false; releaseCorrected(); controls();
                status.setText("已手动调整四角。请预览效果，确认没有裁掉文字后应用。");
            });
            root.addView(image, new LinearLayout.LayoutParams(-1, 0, 1)); Ui.gap(root, 7);
            LinearLayout tools = Ui.row(activity);
            manual = Ui.button(activity, "手动框选", false, this::manual);
            detect = Ui.button(activity, "重新识别", false, this::detect);
            preview = Ui.button(activity, "预览效果", false, this::preview);
            Ui.equal(tools, manual); Ui.equal(tools, detect); Ui.equal(tools, preview); root.addView(tools); Ui.gap(root, 6);
            root.addView(Ui.text(activity, "原图始终保留；校正不改变本页的录音关联。", 11, Ui.MUTED)); Ui.gap(root, 6);
            LinearLayout actions = Ui.row(activity);
            cancel = Ui.button(activity, "取消", false, () -> dialog.dismiss());
            restore = Ui.button(activity, "恢复原图", false, this::restore);
            save = Ui.button(activity, "应用裁剪", true, this::save);
            Ui.equal(actions, cancel); Ui.equal(actions, restore); Ui.equal(actions, save); root.addView(actions);
            dialog.setContentView(root);
            dialog.setOnDismissListener(d -> close());
            lifecycle = new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(Activity a, Bundle b) {}
                @Override public void onActivityStarted(Activity a) {}
                @Override public void onActivityResumed(Activity a) {}
                @Override public void onActivityPaused(Activity a) {}
                @Override public void onActivityStopped(Activity a) {}
                @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                @Override public void onActivityDestroyed(Activity a) { if (a == activity && !closed) dialog.dismiss(); }
            };
            activity.getApplication().registerActivityLifecycleCallbacks(lifecycle);
            dialog.show();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
            busy = true; controls();
            work.execute(() -> {
                try {
                    Bitmap loaded = PptCropProcessor.readUpright(store.photoFile(slideId), baseRotation, 1200);
                    PptPageDetector.Result result;
                    try { result = PptCropProcessor.detect(loaded); }
                    catch (RuntimeException | OutOfMemoryError failure) { loaded.recycle(); throw failure; }
                    post(() -> {
                        if (closed) { loaded.recycle(); return; }
                        source = loaded;
                        double[] previous = PptCropProcessor.points(previousCrop);
                        if (previous != null) previous = PptPageDetector.rotatePoints(previous,
                                baseRotation - previousCrop.optInt("baseRotation"));
                        if (previous != null) {
                            points = previous; detected = previousCrop.optBoolean("detected");
                            status.setText("已载入上次裁剪。可拖动四角重新校准，预览后应用。");
                        } else applyCandidate(result);
                        image.setSource(source, points); busy = false; controls();
                    });
                } catch (Exception | OutOfMemoryError failure) { fail("读取照片失败", failure); }
            });
        }

        void applyCandidate(PptPageDetector.Result result) {
            if (result.found()) { points = result.points.clone(); detected = true; status.setText(result.reason); }
            else { points = initialPoints(); detected = false; status.setText(result.reason + "。当前框线是手动起始框。"); }
        }

        void manual() {
            if (busy || source == null) return;
            points = initialPoints(); detected = false; invalidatePreview(); image.setSource(source, points);
            status.setText("手动框选：拖动四个圆点到 PPT 页面的四角，再预览效果。"); controls();
        }

        void detect() {
            if (busy || source == null) return;
            busy = true; invalidatePreview(); image.setSource(source, points); controls(); status.setText("正在本地识别页面边界…");
            work.execute(() -> {
                try {
                    PptPageDetector.Result result = PptCropProcessor.detect(source);
                    post(() -> { if (closed) return; applyCandidate(result); image.setSource(source, points); busy = false; controls(); });
                } catch (Exception | OutOfMemoryError failure) { fail("识别失败，可以手动框选", failure); }
            });
        }

        void preview() {
            if (busy || source == null || points == null) return;
            if (previewing) {
                previewing = false; image.setSource(source, points); status.setText("可继续拖动四角，调整后重新预览。"); controls(); return;
            }
            if (!PptPageDetector.validQuadrilateral(points, .01)) { status.setText("四角不能交叉或重叠，请重新调整。"); return; }
            busy = true; controls(); status.setText("正在生成透视校正预览…");
            double[] selected = points.clone();
            work.execute(() -> {
                try {
                    Bitmap result = PptCropProcessor.crop(source, selected);
                    post(() -> {
                        if (closed) { result.recycle(); return; }
                        releaseCorrected(); corrected = result; previewing = true; busy = false;
                        image.setPreview(corrected); status.setText("请检查页面四边及文字。确认效果后点“应用裁剪”；也可返回调整四角。"); controls();
                    });
                } catch (Exception | OutOfMemoryError failure) { fail("预览失败，请重新调整四角", failure); }
            });
        }

        void save() {
            if (busy || !previewing || points == null) return;
            double[] selected = points.clone(); boolean auto = detected;
            busy = true; controls(); dialog.setCancelable(false); status.setText("正在保存校正图片，原图会保留…");
            work.execute(() -> {
                try { PptCropProcessor.save(store, slideId, baseRotation, selected, auto); post(this::saved); }
                catch (Exception | OutOfMemoryError failure) { fail("保存失败，原图和原有裁剪已保留", failure); }
            });
        }

        void restore() {
            if (busy || previousCrop == null) return;
            busy = true; controls(); dialog.setCancelable(false); status.setText("正在恢复原图显示…");
            work.execute(() -> {
                try { PptCropProcessor.restore(store, slideId); post(this::saved); }
                catch (Exception failure) { fail("恢复原图失败", failure); }
            });
        }

        void saved() {
            if (closed) return;
            dialog.dismiss(); if (!activity.isFinishing() && !activity.isDestroyed() && onSaved != null) onSaved.run();
        }

        void invalidatePreview() {
            previewing = false;
            // Detach before recycling: a cached correction must not be drawn after it is invalidated.
            if (source != null) image.setSource(source, points);
            releaseCorrected(); controls();
        }

        void releaseCorrected() { if (corrected != null && !corrected.isRecycled()) corrected.recycle(); corrected = null; }

        void controls() {
            boolean ready = source != null && points != null && !busy;
            manual.setEnabled(ready); detect.setEnabled(ready); preview.setEnabled(ready);
            preview.setText(previewing ? "调整四角" : "预览效果"); save.setEnabled(ready && previewing);
            restore.setEnabled(!busy && previousCrop != null); cancel.setEnabled(!busy || source == null);
            image.setEnabled(ready && !previewing);
        }

        void fail(String label, Throwable failure) {
            post(() -> { if (closed) return; busy = false; dialog.setCancelable(true);
                status.setText(label + (failure.getMessage() == null ? "" : "：" + failure.getMessage())); controls(); });
        }

        void post(Runnable action) { main.post(action); }

        void close() {
            if (closed) return; closed = true;
            activity.getApplication().unregisterActivityLifecycleCallbacks(lifecycle);
            image.clear(); releaseCorrected();
            // Cleanup is queued behind any decoder/preview work that may still read the source pixels.
            work.execute(() -> { if (source != null && !source.isRecycled()) source.recycle(); source = null; });
            work.shutdown();
        }
        int dp(float value) { return Ui.dp(activity, value); }
        double[] initialPoints() { return new double[]{.06, .08, .94, .08, .94, .92, .06, .92}; }
    }

    private static final class CropView extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final RectF imageRect = new RectF();
        final Runnable onChanged;
        Bitmap bitmap;
        double[] points;
        boolean preview;
        int dragging = -1;

        CropView(Activity context, Runnable onChanged) {
            super(context); this.onChanged = onChanged;
            setBackgroundColor(Color.rgb(25, 30, 28));
            setContentDescription("拖动四个圆点，分别框住 PPT 页面的四角。识别结果必须预览后才会应用。");
        }
        void setSource(Bitmap value, double[] selected) { bitmap = value; points = selected == null ? null : selected.clone(); preview = false; dragging = -1; invalidate(); }
        void setPreview(Bitmap value) { bitmap = value; preview = true; dragging = -1; invalidate(); }
        void clear() { bitmap = null; points = null; invalidate(); }
        void updateRect() {
            if (bitmap == null || bitmap.isRecycled() || getWidth() <= 0 || getHeight() <= 0) { imageRect.setEmpty(); return; }
            float padding = Ui.dp(getContext(), 16);
            float scale = Math.min(Math.max(1, getWidth() - 2 * padding) / bitmap.getWidth(), Math.max(1, getHeight() - 2 * padding) / bitmap.getHeight());
            float width = bitmap.getWidth() * scale, height = bitmap.getHeight() * scale;
            imageRect.set((getWidth() - width) / 2, (getHeight() - height) / 2, (getWidth() + width) / 2, (getHeight() + height) / 2);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas); updateRect();
            if (imageRect.isEmpty()) return;
            paint.setStyle(Paint.Style.FILL); paint.setColor(Color.WHITE); canvas.drawBitmap(bitmap, null, imageRect, paint);
            if (preview || points == null) return;
            Path outline = new Path();
            for (int i = 0; i < 4; i++) { float x = x(i), y = y(i); if (i == 0) outline.moveTo(x, y); else outline.lineTo(x, y); }
            outline.close();
            Path shade = new Path(); shade.setFillType(Path.FillType.EVEN_ODD); shade.addRect(imageRect, Path.Direction.CW); shade.addPath(outline);
            paint.setColor(0x88000000); canvas.drawPath(shade, paint);
            paint.setColor(Color.rgb(100, 237, 179)); paint.setStrokeWidth(Ui.dp(getContext(), 2)); paint.setStyle(Paint.Style.STROKE); canvas.drawPath(outline, paint);
            float radius = Ui.dp(getContext(), 12);
            for (int i = 0; i < 4; i++) {
                paint.setStyle(Paint.Style.FILL); paint.setColor(Color.WHITE); canvas.drawCircle(x(i), y(i), radius, paint);
                paint.setStyle(Paint.Style.STROKE); paint.setColor(Ui.GREEN); canvas.drawCircle(x(i), y(i), radius, paint);
                paint.setStyle(Paint.Style.FILL); paint.setTextSize(Ui.dp(getContext(), 12)); paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(String.valueOf(i + 1), x(i), y(i) - (paint.ascent() + paint.descent()) / 2, paint);
            }
        }
        float x(int corner) { return imageRect.left + (float) points[corner * 2] * imageRect.width(); }
        float y(int corner) { return imageRect.top + (float) points[corner * 2 + 1] * imageRect.height(); }
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!isEnabled() || preview || points == null || imageRect.isEmpty()) return false;
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                dragging = -1; double best = Ui.dp(getContext(), 44);
                for (int i = 0; i < 4; i++) { double distance = Math.hypot(event.getX() - x(i), event.getY() - y(i)); if (distance < best) { best = distance; dragging = i; } }
                if (dragging < 0) return false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true); return true;
            }
            if (action == MotionEvent.ACTION_MOVE && dragging >= 0 && event.getPointerCount() == 1) {
                double[] changed = points.clone();
                changed[dragging * 2] = Math.max(0, Math.min(1, (event.getX() - imageRect.left) / imageRect.width()));
                changed[dragging * 2 + 1] = Math.max(0, Math.min(1, (event.getY() - imageRect.top) / imageRect.height()));
                if (PptPageDetector.validQuadrilateral(changed, .01)) { points = changed; onChanged.run(); invalidate(); }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
                boolean handled = dragging >= 0; dragging = -1;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (action == MotionEvent.ACTION_UP && handled) performClick(); return handled;
            }
            return dragging >= 0;
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }
}
