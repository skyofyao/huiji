package com.skyofyao.huiji;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.os.*;
import android.util.Range;
import android.util.Size;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;
import java.io.*;
import java.util.*;

/** Video owns only camera/encoder. RecordingService remains the sole microphone owner. */
public final class VideoCaptureActivity extends Activity implements TextureView.SurfaceTextureListener {
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler worker;
    private TextureView preview;
    private FocusOverlay focusOverlay;
    private FrameLayout viewfinder;
    private LinearLayout body, controls, buttons;
    private TextView status, hint, zoomLabel;
    private Button toggle, done;
    private SeekBar zoomBar;
    private ScaleGestureDetector scaleDetector;
    private NativeStore store;
    private SharedPreferences preferences;
    private String meetingId, talkId;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder repeating;
    private MediaRecorder recorder;
    private Surface previewSurface, encoderSurface;
    private Size videoSize, previewSize;
    private Rect sensorArea;
    private volatile Rect reportedCrop;
    private volatile float zoom = 1, maxZoom = 1;
    private boolean zoomRatio, rotateAndCrop, autoFraming;
    private int distortionMode = -1, sensorOrientation = 90, defaultAf, tapAf, maxAfRegions, maxAeRegions;
    private volatile boolean resumed, opening, ready, starting, recording, stopping, finishRequested;
    private volatile boolean cameraFault;
    private volatile int generation, focusSequence;
    private int requestedBeforeRecording = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private int displayRotation;
    private volatile Clip clip;
    private boolean suppressTap;
    private float downX, downY;
    private long downAt;
    // Start/stop ownership is scoped to an exact RecordingService recording ID.
    private volatile String ownedAudioId;
    private volatile long audioWaitStart;
    private volatile int audioStartAttempt;
    private volatile int mappingWidth, mappingHeight, mappingRotation;
    private FocusAttempt focus;

    private static final class FocusAttempt {
        final int sequence;
        long frame = -1;
        FocusAttempt(int value) { sequence = value; }
    }

    private static final class Clip {
        final String id, recordingId, createdAt;
        final File file;
        final boolean autoAudio;
        long startNs, endNs, audioOffsetMs;
        String startedAt, endedAt;
        int orientation, width, height;
        Clip(String id, String rid, File file, boolean autoAudio) {
            this.id = id; this.recordingId = rid; this.file = file; this.autoAudio = autoAudio;
            createdAt = Ui.iso();
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        meetingId = getIntent().getStringExtra("meetingId");
        talkId = getIntent().getStringExtra("talkId");
        store = NativeStore.get(this);
        JSONObject talk = talkId == null ? null : store.get("talks", talkId);
        if (talk == null || !talk.optString("meetingId").equals(meetingId)) { finish(); return; }
        preferences = getSharedPreferences("camera_preferences", MODE_PRIVATE);
        try { zoom = CameraGeometry.clampZoom(preferences.getFloat("last_zoom", 1), Float.MAX_VALUE); }
        catch (ClassCastException ignored) { zoom = 1; }
        thread = new HandlerThread("Huiji-video-camera"); thread.start();
        worker = new Handler(thread.getLooper());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildLayout();
    }

    private void buildLayout() {
        body = Ui.column(this); body.setBackgroundColor(Color.rgb(10, 19, 16));
        Ui.insets(this, body); setContentView(body);
        viewfinder = new FrameLayout(this); viewfinder.setMotionEventSplittingEnabled(false);
        preview = new TextureView(this); preview.setSurfaceTextureListener(this);
        preview.setContentDescription("报告视频取景，点击对焦，双指缩放");
        viewfinder.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        focusOverlay = new FocusOverlay(this);
        focusOverlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        viewfinder.addView(focusOverlay, new FrameLayout.LayoutParams(-1, -1));
        status = Ui.text(this, "正在准备录像…", 12, Color.WHITE);
        status.setPadding(dp(10), dp(6), dp(10), dp(6)); status.setSingleLine(true);
        status.setBackground(Ui.bg(0xB5101D18, 12, this));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        sp.setMargins(dp(10), dp(10), dp(10), 0); viewfinder.addView(status, sp);
        body.addView(viewfinder);
        controls = Ui.column(this); controls.setGravity(Gravity.CENTER);
        controls.setPadding(dp(10), dp(8), dp(10), dp(8)); controls.setBackgroundColor(Color.rgb(20, 38, 30));
        hint = Ui.text(this, "短视频 · 单段最多 10 分钟 · 音量键开始 / 停止", 12, Color.rgb(210, 225, 210));
        controls.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        zoomBar = new SeekBar(this); zoomBar.setMax(1000); zoomBar.setContentDescription("录像放大倍数");
        zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                if (user) setZoom(1f + (maxZoom - 1f) * progress / 1000f);
            }
        });
        controls.addView(zoomBar, new LinearLayout.LayoutParams(-1, dp(34)));
        buttons = Ui.row(this); buttons.setGravity(Gravity.CENTER);
        done = Ui.button(this, "完成", false, this::finishSafely);
        zoomLabel = Ui.text(this, "1.0×", 16, Color.WHITE); zoomLabel.setGravity(Gravity.CENTER);
        toggle = Ui.button(this, "开始录像", true, this::toggleRecording); toggle.setEnabled(false);
        buttons.addView(done); buttons.addView(zoomLabel); buttons.addView(toggle);
        controls.addView(buttons, new LinearLayout.LayoutParams(-1, -2)); body.addView(controls);
        applyLayout();
        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { suppressTap = true; return ready && !starting && !stopping; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                setZoom(CameraGeometry.pinchZoom(zoom, d.getScaleFactor(), maxZoom)); return true;
            }
        });
        preview.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
                downX = e.getX(); downY = e.getY(); downAt = e.getEventTime(); suppressTap = false;
            } else if (e.getPointerCount() > 1) suppressTap = true;
            scaleDetector.onTouchEvent(e);
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                if (!suppressTap && e.getEventTime() - downAt < 450
                        && Math.hypot(e.getX() - downX, e.getY() - downY) < ViewConfiguration.get(this).getScaledTouchSlop()) {
                    v.performClick(); tapFocus(e.getX(), e.getY());
                }
            } else if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) suppressTap = true;
            return true;
        });
    }

    private void applyLayout() {
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        body.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        viewfinder.setLayoutParams(landscape ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, 0, 1));
        controls.setLayoutParams(landscape ? new LinearLayout.LayoutParams(dp(148), -1) : new LinearLayout.LayoutParams(-1, -2));
        buttons.setOrientation(landscape ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        done.setLayoutParams(landscape ? new LinearLayout.LayoutParams(-1, dp(46)) : new LinearLayout.LayoutParams(dp(66), dp(48)));
        zoomLabel.setLayoutParams(landscape ? new LinearLayout.LayoutParams(-1, dp(34)) : new LinearLayout.LayoutParams(0, dp(48), 1));
        toggle.setLayoutParams(landscape ? new LinearLayout.LayoutParams(-1, dp(66)) : new LinearLayout.LayoutParams(dp(146), dp(52)));
        hint.setMaxLines(landscape ? 5 : 3);
        preview.post(() -> configureTransform(preview.getWidth(), preview.getHeight()));
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c); applyLayout();
        // No capture is allowed to survive an unlocked preview surface change.
        if (!recording && !starting && !stopping) rebindPreview();
    }

    @Override protected void onResume() {
        super.onResume(); if (preview == null) return;
        resumed = true; generation++; displayRotation = getWindowManager().getDefaultDisplay().getRotation();
        main.post(ticker);
        if (preview.isAvailable()) openCamera();
    }

    @Override protected void onPause() {
        resumed = false; generation++; audioStartAttempt++;
        main.removeCallbacks(ticker); saveZoom();
        // Finish the MP4 when leaving or locking. The independent meeting recording continues.
        worker.post(() -> { stopVideo("已离开录像页面，视频已保存", false); closeCamera(); stopOwnedAudio(); });
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (worker != null) worker.post(() -> { closeCamera(); if (thread != null) thread.quitSafely(); });
        super.onDestroy();
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            RecordingService.Snapshot s = RecordingService.snapshot();
            Clip c = clip;
            if (recording && c != null) {
                status.setText("● 视频 " + Ui.clock((SystemClock.elapsedRealtimeNanos() - c.startNs) / 1000000L)
                        + (s.active && "recording".equals(s.state) && c.recordingId.equals(s.id) ? " · 讲解录音中" : " · 录音中断"));
                if (!s.active || !"recording".equals(s.state) || !c.recordingId.equals(s.id)) requestStop("讲解录音已中断，视频已停止保存", false);
            } else status.setText(starting ? "正在准备讲解录音与视频…" : "○ 视频待机 · 录制时保持此页面前台");
            int rotation = getWindowManager().getDefaultDisplay().getRotation();
            if (rotation != displayRotation) {
                displayRotation = rotation;
                if (recording || starting) requestStop("屏幕方向改变，当前视频已保存", false);
                else { configureTransform(preview.getWidth(), preview.getHeight()); rebindPreview(); }
            }
            main.postDelayed(this, 500);
        }
    };

    private void openCamera() {
        if (!resumed || opening || camera != null || worker == null || !preview.isAvailable()) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { message("相机权限未开启，请返回后允许权限"); return; }
        opening = true; ready = false; cameraFault = false; updateControls();
        final int token = generation;
        final SurfaceTexture texture = preview.getSurfaceTexture();
        worker.post(() -> {
            if (!valid(token) || texture != preview.getSurfaceTexture()) { opening = false; return; }
            try {
                CameraManager manager = getSystemService(CameraManager.class);
                String chosen = null; CameraCharacteristics cc = null; int best = Integer.MIN_VALUE;
                for (String id : manager.getCameraIdList()) {
                    CameraCharacteristics c = manager.getCameraCharacteristics(id);
                    Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                    StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK || map == null
                            || map.getOutputSizes(MediaRecorder.class) == null) continue;
                    int[] modes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                    int score = contains(modes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ? 10000
                            : contains(modes, CaptureRequest.CONTROL_AF_MODE_AUTO) ? 9000 : 0;
                    if (Build.VERSION.SDK_INT >= 28 && contains(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) score += 1000;
                    if (score > best) { chosen = id; cc = c; best = score; }
                }
                if (chosen == null || cc == null) throw new IOException("没有可用的后置录像镜头");
                configureCharacteristics(cc);
                manager.openCamera(chosen, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (!valid(token) || texture != preview.getSurfaceTexture()) { device.close(); return; }
                        worker.post(() -> {
                            if (!valid(token) || texture != preview.getSurfaceTexture()) { device.close(); return; }
                            camera = device; opening = false; createSession(token, texture, null);
                        });
                    }
                    @Override public void onDisconnected(CameraDevice device) { cameraFailure(device, token, "镜头连接中断，已保存当前视频"); }
                    @Override public void onError(CameraDevice device, int error) { cameraFailure(device, token, "录像相机暂不可用（" + error + "），请返回后重试"); }
                }, main);
            } catch (Exception e) { opening = false; message("无法打开录像相机：" + safeMessage(e)); }
        });
    }

    private void configureCharacteristics(CameraCharacteristics c) throws IOException {
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map.getOutputSizes(MediaRecorder.class);
        int[] widths = new int[sizes.length], heights = new int[sizes.length];
        for (int i = 0; i < sizes.length; i++) { widths[i] = sizes[i].getWidth(); heights[i] = sizes[i].getHeight(); }
        videoSize = sizes[VideoCaptureConfig.chooseSize(widths, heights)];
        Size[] previews = map.getOutputSizes(SurfaceTexture.class);
        if (previews == null || previews.length == 0) throw new IOException("没有可用录像预览尺寸");
        previewSize = previews[0]; double best = Double.MAX_VALUE;
        for (Size s : previews) {
            if (s.getWidth() > 1920 || s.getHeight() > 1080) continue;
            double score = Math.abs((double) s.getWidth() / s.getHeight() - (double) videoSize.getWidth() / videoSize.getHeight()) * 1000000
                    + Math.abs((long) s.getWidth() * s.getHeight() - (long) videoSize.getWidth() * videoSize.getHeight());
            if (score < best) { best = score; previewSize = s; }
        }
        Integer orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION); sensorOrientation = orientation == null ? 90 : orientation;
        distortionMode = -1;
        if (Build.VERSION.SDK_INT >= 28) {
            int[] modes = c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES);
            if (contains(modes, CaptureRequest.DISTORTION_CORRECTION_MODE_FAST)) distortionMode = CaptureRequest.DISTORTION_CORRECTION_MODE_FAST;
            else if (contains(modes, CaptureRequest.DISTORTION_CORRECTION_MODE_OFF)) distortionMode = CaptureRequest.DISTORTION_CORRECTION_MODE_OFF;
        }
        sensorArea = distortionMode == CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
                ? c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE) : c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensorArea == null) sensorArea = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensorArea == null) throw new IOException("镜头没有传感器范围");
        Float maximum = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        maxZoom = maximum == null ? 1 : Math.max(1, Math.min(6, maximum));
        zoomRatio = false;
        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> range = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            zoomRatio = range != null && range.contains(1f) && c.getAvailableCaptureRequestKeys().contains(CaptureRequest.CONTROL_ZOOM_RATIO);
            if (zoomRatio) maxZoom = Math.max(1, Math.min(6, range.getUpper()));
        }
        rotateAndCrop = Build.VERSION.SDK_INT >= 31 && contains(c.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES), CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
        autoFraming = Build.VERSION.SDK_INT >= 34 && Boolean.TRUE.equals(c.get(CameraCharacteristics.CONTROL_AUTOFRAMING_AVAILABLE));
        zoom = CameraGeometry.clampZoom(zoom, maxZoom);
        int[] modes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        defaultAf = chooseAf(modes, true); tapAf = chooseAf(modes, false);
        Integer af = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF), ae = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        maxAfRegions = af == null ? 0 : af; maxAeRegions = ae == null ? 0 : ae;
        main.post(() -> { saveZoom(); updateZoom(); configureTransform(preview.getWidth(), preview.getHeight()); });
    }

    private void cameraFailure(CameraDevice device, int token, String text) {
        device.close();
        if (worker != null) worker.post(() -> {
            if (!valid(token) || (camera != null && camera != device)) return;
            opening = false; ready = false; cameraFault = true;
            stopVideo(text, false); closeCamera(); message(text);
        });
    }

    private void rebindPreview() {
        if (!resumed || recording || starting || stopping || worker == null) return;
        ready = false; generation++; final int token = generation;
        updateControls();
        worker.post(() -> {
            if (!valid(token)) return;
            if (camera == null) { main.post(this::openCamera); return; }
            closeSession(); createSession(token, preview.getSurfaceTexture(), null);
        });
    }

    private void createSession(int token, SurfaceTexture texture, Clip pending) {
        if (!valid(token) || camera == null || texture == null || texture != preview.getSurfaceTexture()) { cancelPending(pending); return; }
        try {
            closeSession();
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            final Surface surface = new Surface(texture); previewSurface = surface;
            final CameraDevice device = camera;
            final CaptureRequest.Builder builder = device.createCaptureRequest(pending == null ? CameraDevice.TEMPLATE_PREVIEW : CameraDevice.TEMPLATE_RECORD);
            builder.addTarget(surface);
            List<Surface> outputs = new ArrayList<>(); outputs.add(surface);
            if (pending != null) { encoderSurface = recorder.getSurface(); builder.addTarget(encoderSurface); outputs.add(encoderSurface); }
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_MODE, defaultAf);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            applyGeometry(builder); repeating = builder;
            device.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (!valid(token) || camera != device || previewSurface != surface || repeating != builder
                            || (pending != null && (!starting || clip != pending))) { configured.close(); cancelPending(pending); return; }
                    session = configured;
                    try {
                        configured.setRepeatingRequest(builder.build(), captureCallback(token), worker);
                        if (pending != null) {
                            RecordingService.Snapshot s = RecordingService.snapshot();
                            if (!s.active || !"recording".equals(s.state) || !pending.recordingId.equals(s.id)) throw new IOException("讲解录音未就绪，视频未开始");
                            pending.orientation = relativeRotation();
                            pending.startNs = SystemClock.elapsedRealtimeNanos();
                            pending.startedAt = Ui.iso();
                            pending.audioOffsetMs = RecordingService.offsetForCapture(pending.startNs);
                            if (pending.audioOffsetMs < 0) throw new IOException("录音时间轴尚未就绪，请稍后重试");
                            recorder.start(); recording = true; starting = false;
                            store.put("videos", videoMetadata(pending, 0, "recording", "pending", ""));
                        }
                        ready = true;
                        main.post(() -> { if (valid(token)) { configureTransform(preview.getWidth(), preview.getHeight()); updateControls(); } });
                    } catch (Exception e) {
                        if (recording) stopVideo("视频保存中发生问题：" + safeMessage(e), false);
                        else if (pending != null) cancelPending(pending);
                        else { cameraFault = true; closeCamera(); }
                        message("录像准备失败：" + safeMessage(e));
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession configured) {
                    configured.close();
                    if (!valid(token) || camera != device || previewSurface != surface) { cancelPending(pending); return; }
                    cameraFault = true;
                    if (pending != null) cancelPending(pending); else closeCamera();
                    message("录像取景未准备好，请点击重试相机");
                }
            }, worker);
        } catch (Exception e) {
            cameraFault = true;
            if (pending != null) cancelPending(pending); else closeCamera();
            message("录像准备失败：" + safeMessage(e));
        }
    }

    private void toggleRecording() {
        if (recording) { requestStop("视频已保存", false); return; }
        if (resumed && !ready && !opening && !starting && !stopping && camera == null) { openCamera(); return; }
        if (!resumed || !ready || starting || stopping) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            message("请返回后允许相机与麦克风权限"); return;
        }
        RecordingService.Snapshot s = RecordingService.snapshot();
        if (s.active && (!talkId.equals(s.talkId) || !meetingId.equals(s.meetingId))) { message("其他报告正在录音，请返回结束后再录制本报告视频"); return; }
        if (s.active && !"recording".equals(s.state)) { message("讲解录音处于暂停或中断状态，请返回处理后再开始视频"); return; }
        starting = true; ready = false; finishRequested = false;
        requestedBeforeRecording = getRequestedOrientation();
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LOCKED);
        updateControls();
        final int attempt = ++audioStartAttempt;
        audioWaitStart = SystemClock.elapsedRealtime();
        ownedAudioId = null;
        try {
            // The service accepts this exact ID, so cancellation never guesses which
            // recording appeared later, even if another Activity starts one concurrently.
            if (!s.active) ownedAudioId = RecordingService.startOwned(this, meetingId, talkId);
            waitForAudio(attempt);
        } catch (Exception e) { cancelAudioStart("无法启动讲解录音：" + safeMessage(e)); }
    }

    private void waitForAudio(int attempt) {
        // A delayed callback from a cancelled attempt must never stop a later clip's audio.
        if (attempt != audioStartAttempt) return;
        if (!resumed || !starting) { stopOwnedAudio(); return; }
        RecordingService.Snapshot s = RecordingService.snapshot();
        if (s.active && ownedAudioId != null && !ownedAudioId.equals(s.id)) {
            cancelAudioStart("另一个录音已开始，请返回处理后再录制视频"); return;
        }
        if (s.active && (!talkId.equals(s.talkId) || !meetingId.equals(s.meetingId))) { cancelAudioStart("其他报告已开始录音，请返回处理"); return; }
        if (s.active && "recording".equals(s.state) && RecordingService.offsetForCapture(SystemClock.elapsedRealtimeNanos()) >= 0) {
            final String rid = s.id; final int token = generation;
            final boolean autoAudio = rid.equals(ownedAudioId);
            worker.post(() -> prepareVideo(token, rid, autoAudio)); return;
        }
        if (s.active && ("paused".equals(s.state) || "interrupted".equals(s.state))) { cancelAudioStart("讲解录音暂停或被占用，请返回处理"); return; }
        if (SystemClock.elapsedRealtime() - audioWaitStart > 8000) { cancelAudioStart("讲解录音未能就绪，请返回检查麦克风权限"); return; }
        main.postDelayed(() -> waitForAudio(attempt), 100);
    }

    private void cancelAudioStart(String text) {
        starting = false; audioStartAttempt++;
        worker.post(this::stopOwnedAudio); unlockOrientation(); message(text);
        if (resumed) rebindPreview();
    }

    private void prepareVideo(int token, String rid, boolean autoAudio) {
        if (!valid(token) || !starting || camera == null) { stopOwnedAudio(); return; }
        Clip pending = null;
        String activityKey = null;
        boolean registered = false;
        try {
            String id = NativeStore.newId();
            activityKey = "video:" + id;
            store.beginActivity(activityKey); registered = true;
            JSONObject owner = store.get("talks", talkId);
            if (owner == null || !meetingId.equals(owner.optString("meetingId")))
                throw new IOException("这场报告已被删除，视频未写回");
            pending = new Clip(id, rid, store.mediaFile("videos", id, "video/mp4"), autoAudio);
            clip = pending;
            pending.width = videoSize.getWidth(); pending.height = videoSize.getHeight();
            File dir = pending.file.getParentFile();
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建视频保存目录");
            if (dir.getUsableSpace() < 64L * 1024 * 1024) throw new IOException("存储空间不足，请至少保留 64 MB");
            // Intentionally no setAudioSource/audio encoder/audio focus: never compete with AudioRecord.
            recorder = new MediaRecorder();
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(pending.file.getAbsolutePath());
            recorder.setVideoEncodingBitRate(VideoCaptureConfig.bitrate(videoSize.getWidth(), videoSize.getHeight()));
            recorder.setVideoFrameRate(VideoCaptureConfig.FRAME_RATE);
            recorder.setVideoSize(videoSize.getWidth(), videoSize.getHeight());
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setOrientationHint(relativeRotation());
            recorder.setMaxDuration(VideoCaptureConfig.MAX_DURATION_MS);
            recorder.setMaxFileSize(VideoCaptureConfig.MAX_BYTES);
            final Clip expected = pending;
            recorder.setOnInfoListener((r, what, extra) -> {
                if (clip == expected && (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                        || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED))
                    requestStop("已达到单段时长或大小上限，视频已保存", false);
            });
            recorder.setOnErrorListener((r, what, extra) -> {
                if (clip == expected) requestStop("录像编码出现问题，已尝试保存；讲解录音仍保留", false);
            });
            recorder.prepare();
            createSession(token, preview.getSurfaceTexture(), pending);
        } catch (Exception e) {
            if (pending != null) cancelPending(pending);
            else {
                if (registered) store.endActivity(activityKey);
                starting = false; stopOwnedAudio();
                main.post(() -> { unlockOrientation(); updateControls(); if (resumed) rebindPreview(); });
            }
            message("无法开始视频：" + safeMessage(e));
        }
    }

    private void cancelPending(Clip pending) {
        if (pending == null || clip != pending || recording) return;
        try {
            cameraFault = true; closeCamera(); releaseRecorder(); clip = null; starting = false; ready = false;
            if (pending.file.length() == 0) pending.file.delete();
            stopOwnedAudio();
            main.post(() -> { unlockOrientation(); updateControls(); });
        } finally { store.endActivity("video:" + pending.id); }
    }

    private void requestStop(String reason, boolean finish) {
        if (finish) finishRequested = true;
        if (stopping) return;
        stopping = true; ready = false; audioStartAttempt++;
        updateControls();
        worker.post(() -> stopVideo(reason, finish));
    }

    private void stopVideo(String reason, boolean finish) {
        final Clip saved = clip;
        boolean finishingAudio = false;
        try {
        boolean validVideo = false;
        String failure = null;
        try {
            if (saved != null && recording && recorder != null) {
                saved.endNs = SystemClock.elapsedRealtimeNanos();
                saved.endedAt = Ui.iso();
                try { if (session != null) { session.stopRepeating(); session.abortCaptures(); } } catch (Exception ignored) {}
                recorder.stop();
                try (RandomAccessFile file = new RandomAccessFile(saved.file, "rw")) { file.getFD().sync(); }
                validVideo = saved.file.length() > 0;
            }
        } catch (Exception e) { failure = safeMessage(e); }
        finally {
            recording = false; starting = false; ready = false;
            closeSession(); releaseRecorder(); clip = null;
            stopOwnedAudio();
        }
        if (saved != null && validVideo) {
            try {
                long duration = Math.max(1, (saved.endNs - saved.startNs) / 1000000L);
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(saved.file.getAbsolutePath());
                    String actual = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (actual != null) duration = Math.max(1, Long.parseLong(actual));
                } catch (Exception ignored) { /* The completed MP4 is still retained with a monotonic duration estimate. */ }
                finally { retriever.release(); }
                JSONObject metadata = videoMetadata(saved, duration, "saving", "pending", "正在合入讲解录音");
                store.put("videos", metadata);
                // Muxing is independent of Activity/camera lifecycle and preserves silent MP4 on failure.
                new Thread(() -> finishAudio(saved.id), "Huiji-video-audio").start();
                finishingAudio = true;
            } catch (Exception e) {
                failure = "视频文件已保留，写入列表失败：" + safeMessage(e);
                try { store.patch("videos", saved.id, NativeStore.json("status", "complete", "muxStatus", "failed",
                        "hasAudio", false, "endedAt", saved.endedAt, "videoEndBootTimeNs", String.valueOf(saved.endNs),
                        "durationMs", Math.max(1, (saved.endNs - saved.startNs) / 1000000L), "error", failure)); }
                catch (Exception ignored) {}
            }
        } else if (saved != null) {
            if (saved.file.length() == 0) saved.file.delete();
            failure = "视频过短或未能完成保存，请重新录制；讲解录音保留" + (failure == null ? "" : "（" + failure + "）");
            try { store.put("videos", videoMetadata(saved, Math.max(0, (saved.endNs - saved.startNs) / 1000000L), "interrupted", "silent", failure)); }
            catch (Exception ignored) {}
        }
        stopping = false;
        final String result = failure == null ? reason : failure;
        main.post(() -> {
            unlockOrientation();
            if (!isDestroyed()) {
                updateControls(); message(result);
                if (finish || finishRequested) finish();
                else if (resumed && !cameraFault && preview.isAvailable()) { if (camera == null) openCamera(); else rebindPreview(); }
            }
        });
        } finally {
            if (saved != null && !finishingAudio) store.endActivity("video:" + saved.id);
        }
    }

    private JSONObject videoMetadata(Clip c, long duration, String state, String mux, String error) {
        return NativeStore.json("id", c.id, "meetingId", meetingId, "talkId", talkId,
                "filename", "视频-" + c.id + ".mp4", "mime", "video/mp4", "createdAt", c.createdAt,
                "startedAt", c.startedAt, "endedAt", c.endedAt, "durationMs", duration,
                "width", c.width, "height", c.height, "rotation", c.orientation,
                "status", state, "hasAudio", false, "recordingId", c.recordingId, "audioOffsetMs", c.audioOffsetMs,
                "videoStartBootTimeNs", String.valueOf(c.startNs), "videoEndBootTimeNs", c.endNs > 0 ? String.valueOf(c.endNs) : null,
                "alignmentSource", "start_estimate", "muxStatus", mux, "error", error, "note", "",
                "videoAutoStartedAudio", c.autoAudio, "size", c.file.length());
    }

    private void finishAudio(String id) {
        File pending = null;
        try {
            // The final WAV header/checkpoint is published asynchronously after stopping an owned recording.
            JSONObject video = store.get("videos", id);
            String rid = video == null ? "" : video.optString("recordingId");
            if (video == null) return;
            for (int i = 0; i < 80; i++) {
                RecordingService.Snapshot s = RecordingService.snapshot();
                if (!s.active || !rid.equals(s.id)) break;
                if (!video.optBoolean("videoAutoStartedAudio")) break;
                Thread.sleep(100);
            }
            if (!video.optBoolean("videoAutoStartedAudio")) Thread.sleep(700);
            JSONObject timing = store.get("recordings", rid);
            RecordingService.Snapshot active = RecordingService.snapshot();
            if (active.active && rid.equals(active.id)) {
                JSONObject live = RecordingService.snapshotTiming();
                if (live != null) {
                    if (timing == null) timing = live;
                    else {
                        Iterator<String> names = live.keys();
                        while (names.hasNext()) { String key = names.next(); timing.put(key, live.get(key)); }
                    }
                }
            }
            if (timing == null) throw new IOException("未找到对应的讲解录音");
            File source = store.mediaFile("videos", id, "video/mp4");
            pending = new File(source.getParentFile(), source.getName() + ".audio-" + NativeStore.newId() + ".pending");
            VideoAudioMuxer.Result result = VideoAudioMuxer.finish(source, store.audioFile(rid), timing,
                    Long.parseLong(video.optString("videoStartBootTimeNs")), Long.parseLong(video.optString("videoEndBootTimeNs")), pending);
            if (result.hasAudio) {
                if (!pending.isFile() || pending.length() == 0) throw new IOException("有声视频没有完成写入");
                try (RandomAccessFile file = new RandomAccessFile(pending, "rw")) { file.getFD().sync(); }
                // Files share one app-private filesystem; replace the original only after a complete encode.
                if (!pending.renameTo(source)) throw new IOException("无法替换为有声视频，原画面仍保留");
            }
            store.patch("videos", id, NativeStore.json("hasAudio", result.hasAudio, "audioHasGaps", result.hasGaps,
                    "durationMs", result.durationMs, "size", source.length(), "status", "complete",
                    "muxStatus", result.hasAudio ? "embedded" : "silent", "error", result.warning));
        } catch (Exception e) {
            try { store.patch("videos", id, NativeStore.json("hasAudio", false, "status", "complete", "muxStatus", "failed", "error", "画面与原始讲解录音已保留：" + safeMessage(e))); }
            catch (Exception ignored) {}
        } finally {
            try { if (pending != null && pending.exists()) pending.delete(); }
            finally { store.endActivity("video:" + id); }
        }
    }

    private void stopOwnedAudio() {
        String expectedId = ownedAudioId;
        ownedAudioId = null;
        if (expectedId != null) RecordingService.stopIfId(getApplicationContext(), expectedId);
    }

    private void unlockOrientation() {
        if (recording || starting || stopping || isDestroyed()) return;
        setRequestedOrientation(requestedBeforeRecording);
    }

    private void closeSession() {
        ready = false; focus = null; reportedCrop = null; repeating = null;
        if (session != null) { session.close(); session = null; }
        if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
        if (encoderSurface != null) { encoderSurface.release(); encoderSurface = null; }
    }

    private void closeCamera() {
        closeSession(); if (camera != null) { camera.close(); camera = null; } opening = false;
    }

    private void releaseRecorder() {
        MediaRecorder old = recorder; recorder = null;
        if (old != null) { try { old.reset(); } catch (Exception ignored) {} old.release(); }
    }

    private Rect requestCrop() {
        int[] r = CameraGeometry.requestCrop(sensorArea.left, sensorArea.top, sensorArea.width(), sensorArea.height(), zoom, maxZoom, zoomRatio);
        return new Rect(r[0], r[1], r[2], r[3]);
    }

    private void applyGeometry(CaptureRequest.Builder b) {
        b.set(CaptureRequest.SCALER_CROP_REGION, requestCrop());
        if (Build.VERSION.SDK_INT >= 30 && zoomRatio) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        if (Build.VERSION.SDK_INT >= 31 && rotateAndCrop) b.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
        if (Build.VERSION.SDK_INT >= 34 && autoFraming) b.set(CaptureRequest.CONTROL_AUTOFRAMING, CaptureRequest.CONTROL_AUTOFRAMING_OFF);
        if (Build.VERSION.SDK_INT >= 28 && distortionMode >= 0) b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, distortionMode);
    }

    private void setZoom(float value) {
        if (!ready || starting || stopping) return;
        zoom = CameraGeometry.clampZoom(value, maxZoom); saveZoom(); updateZoom();
        final int token = generation;
        worker.post(() -> {
            if (!valid(token) || repeating == null || session == null) return;
            try {
                focus = null; applyGeometry(repeating);
                repeating.setTag(null); repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                repeating.set(CaptureRequest.CONTROL_AF_MODE, defaultAf); neutralMetering();
                session.setRepeatingRequest(repeating.build(), captureCallback(token), worker);
            } catch (Exception e) { message("缩放未完成，请停止后重新进入录像"); }
        });
    }

    private void tapFocus(float x, float y) {
        if (!ready || starting || stopping || sensorArea == null || previewSize == null) return;
        Rect r = reportedCrop == null ? requestCrop() : reportedCrop;
        float[] point = CameraGeometry.viewToSensor(x, y, mappingWidth, mappingHeight, previewSize.getWidth(), previewSize.getHeight(), mappingRotation,
                false, new int[] {r.left, r.top, r.right, r.bottom});
        if (point == null) return;
        focusOverlay.show(x, y, Color.YELLOW); final int token = generation;
        worker.post(() -> {
            if (!valid(token) || repeating == null || session == null) return;
            FocusAttempt attempt = new FocusAttempt(++focusSequence); focus = attempt;
            try {
                repeating.setTag(null); repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(repeating.build(), null, worker);
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                repeating.set(CaptureRequest.CONTROL_AF_MODE, tapAf);
                Rect crop = requestCrop(); int[] box = CameraGeometry.meteringBox(point[0], point[1], new int[] {crop.left, crop.top, crop.right, crop.bottom});
                MeteringRectangle[] regions = {new MeteringRectangle(new Rect(box[0], box[1], box[2], box[3]), MeteringRectangle.METERING_WEIGHT_MAX)};
                if (maxAfRegions > 0) repeating.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
                if (maxAeRegions > 0) repeating.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
                repeating.setTag(attempt); session.setRepeatingRequest(repeating.build(), captureCallback(token), worker);
                if (tapAf == CaptureRequest.CONTROL_AF_MODE_OFF || tapAf == CaptureRequest.CONTROL_AF_MODE_EDOF) {
                    finishFocus(token, attempt, false, "此镜头不支持点选对焦"); return;
                }
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                session.capture(repeating.build(), captureCallback(token), worker);
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                worker.postDelayed(() -> { if (focus == attempt) finishFocus(token, attempt, false, "对焦超时，请点文字边缘重试"); }, 1800);
            } catch (Exception e) { finishFocus(token, attempt, false, "对焦未完成，请重试"); }
        });
    }

    private CameraCaptureSession.CaptureCallback captureCallback(int token) {
        return new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest request, long time, long frame) {
                if (!valid(token) || session != s) return;
                FocusAttempt f = focus; Integer trigger = request.get(CaptureRequest.CONTROL_AF_TRIGGER);
                if (f != null && request.getTag() == f && trigger != null && trigger == CaptureRequest.CONTROL_AF_TRIGGER_START) f.frame = frame;
            }
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
                if (!valid(token) || session != s || repeating == null) return;
                Rect crop = result.get(CaptureResult.SCALER_CROP_REGION), asked = request.get(CaptureRequest.SCALER_CROP_REGION);
                if (crop != null && asked != null && asked.equals(repeating.get(CaptureRequest.SCALER_CROP_REGION))) reportedCrop = crop;
                FocusAttempt f = focus;
                if (f == null || request.getTag() != f || f.frame < 0 || result.getFrameNumber() < f.frame) return;
                Integer state = result.get(CaptureResult.CONTROL_AF_STATE);
                if (state != null && state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) finishFocus(token, f, true, "已对焦");
                else if (state != null && state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) finishFocus(token, f, false, "未锁定焦点，请点文字边缘重试");
            }
        };
    }

    private void finishFocus(int token, FocusAttempt attempt, boolean ok, String text) {
        if (!valid(token) || focus != attempt) return;
        focus = null; main.post(() -> { if (valid(token)) { focusOverlay.result(ok); hint.setText(text); } });
        worker.postDelayed(() -> {
            if (!valid(token) || focus != null || session == null || repeating == null || focusSequence != attempt.sequence) return;
            try {
                repeating.setTag(null); repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(repeating.build(), null, worker);
                repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                repeating.set(CaptureRequest.CONTROL_AF_MODE, defaultAf); neutralMetering();
                session.setRepeatingRequest(repeating.build(), captureCallback(token), worker);
            } catch (Exception ignored) {}
        }, 4000);
    }

    private void neutralMetering() {
        MeteringRectangle[] neutral = {new MeteringRectangle(sensorArea, 0)};
        if (maxAfRegions > 0) repeating.set(CaptureRequest.CONTROL_AF_REGIONS, neutral);
        if (maxAeRegions > 0) repeating.set(CaptureRequest.CONTROL_AE_REGIONS, neutral);
    }

    private int relativeRotation() { return (sensorOrientation - getWindowManager().getDefaultDisplay().getRotation() * 90 + 360) % 360; }

    private void configureTransform(int width, int height) {
        if (previewSize == null || width <= 0 || height <= 0) return;
        int rotation = relativeRotation();
        float[] image = CameraGeometry.fitCenter(width, height, previewSize.getWidth(), previewSize.getHeight(), rotation);
        float[] source = new float[8], dest = new float[8], corners = {0, 0, 1, 0, 1, 1, 0, 1};
        for (int i = 0; i < 4; i++) {
            float[] natural = CameraGeometry.rotate(corners[i * 2], corners[i * 2 + 1], sensorOrientation);
            float[] oriented = CameraGeometry.rotate(corners[i * 2], corners[i * 2 + 1], rotation);
            source[i * 2] = natural[0] * width; source[i * 2 + 1] = natural[1] * height;
            dest[i * 2] = image[0] + oriented[0] * (image[2] - image[0]); dest[i * 2 + 1] = image[1] + oriented[1] * (image[3] - image[1]);
        }
        Matrix matrix = new Matrix(); matrix.setPolyToPoly(source, 0, dest, 0, 4); preview.setTransform(matrix);
        mappingWidth = width; mappingHeight = height; mappingRotation = rotation;
    }

    private void saveZoom() { if (preferences != null) preferences.edit().putFloat("last_zoom", zoom).apply(); }
    private void updateZoom() {
        zoomLabel.setText(String.format(Locale.ROOT, "%.1f×", zoom));
        zoomBar.setProgress(maxZoom <= 1 ? 0 : Math.round((zoom - 1) / (maxZoom - 1) * 1000));
        zoomBar.setEnabled(ready && !starting && !stopping && maxZoom > 1);
    }
    private void updateControls() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(this::updateControls); return; }
        if (toggle == null) return;
        toggle.setText(stopping ? "正在保存…" : starting ? "正在准备…" : recording ? "停止录像" : !ready && !opening ? "重试相机" : "开始录像");
        toggle.setEnabled(resumed && !stopping && !starting && (ready || recording || (!opening && camera == null)));
        done.setEnabled(!stopping); updateZoom();
    }
    private void message(String text) {
        main.post(() -> { if (!isDestroyed() && hint != null && text != null) { hint.setText(text); Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); updateControls(); } });
    }
    private void finishSafely() {
        if (recording || starting || stopping) { requestStop("视频已保存", true); return; }
        finish();
    }
    @Override public void onBackPressed() { finishSafely(); }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP || event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && !event.isCanceled() && resumed) toggleRecording();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) { if (resumed) { if (camera == null) openCamera(); else rebindPreview(); } }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        configureTransform(width, height);
        if (recording || starting) requestStop("取景尺寸改变，当前视频已保存", false); else if (resumed) rebindPreview();
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        ready = false; generation++;
        if (worker != null) worker.post(() -> { stopVideo("视频已保存", false); closeCamera(); });
        return true;
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
    private boolean valid(int token) { return resumed && generation == token && !isDestroyed(); }
    private int dp(int value) { return Ui.dp(this, value); }
    private static boolean contains(int[] values, int wanted) { if (values != null) for (int v : values) if (v == wanted) return true; return false; }
    private static int chooseAf(int[] modes, boolean continuous) {
        int[] preference = continuous ? new int[] {CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO, CaptureRequest.CONTROL_AF_MODE_AUTO,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE, CaptureRequest.CONTROL_AF_MODE_OFF}
                : new int[] {CaptureRequest.CONTROL_AF_MODE_AUTO, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE, CaptureRequest.CONTROL_AF_MODE_OFF};
        for (int v : preference) if (contains(modes, v)) return v;
        return CaptureRequest.CONTROL_AF_MODE_OFF;
    }
    private static String safeMessage(Exception e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }

    private final class FocusOverlay extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float x = -1, y; int color, marker;
        FocusOverlay(Context c) { super(c); setWillNotDraw(false); }
        void show(float px, float py, int value) { marker++; x = px; y = py; color = value; invalidate(); }
        void result(boolean ok) {
            color = ok ? Color.rgb(94, 230, 150) : Color.rgb(255, 184, 78); invalidate();
            final int expected = marker; main.postDelayed(() -> { if (marker == expected) { x = -1; invalidate(); } }, 1600);
        }
        @Override protected void onDraw(Canvas canvas) {
            if (x < 0) return;
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(dp(2)); paint.setColor(color);
            canvas.drawRect(x - dp(27), y - dp(27), x + dp(27), y + dp(27), paint);
        }
    }
}
