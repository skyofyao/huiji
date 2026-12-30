package com.skyofyao.huiji;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.*;
import android.util.Size;
import android.util.Range;
import android.util.Log;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Camera-only hardware; RecordingService retains independent microphone ownership. */
public final class CameraActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final long FOCUS_TIMEOUT_MS = 1800;
    private TextureView preview;
    private FocusOverlay focusOverlay;
    private TextView hint, status, zoomLabel;
    private Button shutter, done;
    private SeekBar zoomBar;
    private LinearLayout body, controls, buttons;
    private FrameLayout viewfinder;
    private ScaleGestureDetector scaleDetector;
    private DisplayManager displayManager;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private final Handler main = new Handler(Looper.getMainLooper());
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Surface previewSurface;
    private CaptureRequest.Builder repeating;
    private CameraCharacteristics characteristics;
    private Size previewSize;
    private String meetingId, talkId;
    private NativeStore store;
    private SharedPreferences cameraPreferences;
    private static final String LAST_ZOOM = "last_zoom";
    private volatile boolean resumed, capturing, opening;
    private volatile Shot shot;
    private volatile int generation;
    private final ConcurrentHashMap<ImageReader, Shot> pendingShots = new ConcurrentHashMap<>();
    private int saved, cameraRetries;
    private Rect sensorArea;
    private volatile Rect reportedCrop;
    private volatile float maxZoom = 1f, currentZoom = 1f;
    private boolean zoomRatioSupported;
    private boolean rotateAndCropSupported;
    private boolean autoFramingSupported;
    private int distortionCorrectionMode = -1;
    private final CameraPreviewState previewState = new CameraPreviewState();
    private PreviewMapping previewMapping;
    private boolean realtimeTimestamp, frontFacing;
    private int sensorOrientation = 90, defaultAfMode, tapAfMode, maxAfRegions, maxAeRegions;
    // AF state is owned by cameraHandler; generation fences all delayed callbacks.
    private volatile FocusAttempt focusAttempt;
    private volatile ZoomAttempt zoomAttempt;
    private volatile int focusSequence;
    private boolean captureAfterFocus;
    private long focusLockedAt;
    private boolean suppressTap;
    private float downX, downY;
    private long downAt;
    private int displayRotation;

    private final Runnable saveZoomPreference = () -> {
        if (cameraPreferences != null)
            cameraPreferences.edit().putFloat(LAST_ZOOM, currentZoom).apply();
    };

    /** The exact geometry last applied to TextureView; taps must not race a rotation. */
    private static final class PreviewMapping {
        final int width, height, rotation;
        PreviewMapping(int width, int height, int rotation) {
            this.width = width; this.height = height; this.rotation = rotation;
        }
    }

    private final Runnable refreshPreview = new Runnable() {
        @Override public void run() {
            if (!resumed || preview == null || !preview.isAvailable()) return;
            configureTransform(preview.getWidth(), preview.getHeight());
            if (capturing) { main.postDelayed(this, 150); return; }
            if (camera != null && !previewState.isReady(generation)) {
                // Rebind the Surface after a display/size change. The microphone service
                // is independent; restarting camera output never restarts the recording.
                hint.setText("正在适配取景方向…");
                restartCamera(80);
            } else if (camera == null && !opening) {
                ensureCameraThread(); openCamera();
            }
        }
    };

    private static final class FocusAttempt {
        final int sequence;
        long triggerFrame = -1;
        FocusAttempt(int sequence) { this.sequence = sequence; }
    }

    private static final class ZoomAttempt {
        final float zoom;
        final long at = SystemClock.elapsedRealtime();
        ZoomAttempt(float zoom) { this.zoom = zoom; }
    }

    private static final class Shot {
        final String id, meetingId, talkId, recordingId, at;
        final long shutterNs;
        final boolean audioHardware, realtimeTimestamp;
        Shot(String mid, String tid, boolean realtime) {
            RecordingService.Snapshot recording = RecordingService.snapshot();
            id = NativeStore.newId(); meetingId = mid; talkId = tid; at = Ui.iso();
            shutterNs = SystemClock.elapsedRealtimeNanos();
            recordingId = recording.active && "recording".equals(recording.state)
                    && tid.equals(recording.talkId) ? recording.id : null;
            audioHardware = recording.hardwareTimestamp;
            realtimeTimestamp = realtime;
        }
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            RecordingService.Snapshot recording = RecordingService.snapshot();
            String text = recording.active
                    ? ("recording".equals(recording.state) ? "● 录音 " : "Ⅱ 暂停 / 中断 ") + Ui.clock(recording.elapsedMs)
                    : "○ 当前未录音";
            if (recording.active && !talkId.equals(recording.talkId)) text += " · 其他报告";
            status.setText(text);
            main.postDelayed(this, 500);
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) {}
        @Override public void onDisplayChanged(int id) {
            if (!resumed) return;
            int rotation = getWindowManager().getDefaultDisplay().getRotation();
            if (rotation != displayRotation) {
                displayRotation = rotation;
                configureTransform(preview.getWidth(), preview.getHeight());
                schedulePreviewRefresh();
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        cameraPreferences = getSharedPreferences("camera_preferences", MODE_PRIVATE);
        try {
            // The camera's supported upper bound is known only after selection.
            currentZoom = CameraGeometry.clampZoom(cameraPreferences.getFloat(LAST_ZOOM, 1f), Float.MAX_VALUE);
        } catch (ClassCastException invalidPreference) {
            currentZoom = 1f;
        }
        meetingId = getIntent().getStringExtra("meetingId");
        talkId = getIntent().getStringExtra("talkId");
        store = NativeStore.get(this);
        if (talkId == null || store.get("talks", talkId) == null) { finish(); return; }
        buildLayout();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        displayManager = getSystemService(DisplayManager.class);
        displayRotation = getWindowManager().getDefaultDisplay().getRotation();
    }

    private void buildLayout() {
        body = Ui.column(this);
        body.setBackgroundColor(Color.rgb(10, 19, 16));
        Ui.insets(this, body);
        setContentView(body);
        viewfinder = new FrameLayout(this);
        // Keep both fingers in the same gesture stream even over the status overlay.
        viewfinder.setMotionEventSplittingEnabled(false);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        preview.setContentDescription("PPT 取景画面，点击对焦，双指缩放");
        viewfinder.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        focusOverlay = new FocusOverlay(this);
        focusOverlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        viewfinder.addView(focusOverlay, new FrameLayout.LayoutParams(-1, -1));
        status = Ui.text(this, "正在准备相机…", 12, Color.WHITE);
        status.setSingleLine(true);
        status.setPadding(dp(9), dp(5), dp(9), dp(5));
        status.setBackground(Ui.bg(0xB5101D18, 12, this));
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        statusParams.setMargins(dp(10), dp(10), dp(10), 0);
        viewfinder.addView(status, statusParams);
        body.addView(viewfinder);
        controls = Ui.column(this);
        controls.setGravity(Gravity.CENTER);
        controls.setBackgroundColor(Color.rgb(20, 38, 30));
        controls.setPadding(dp(10), dp(8), dp(10), dp(8));
        hint = Ui.text(this, "点击对焦 · 双指缩放 · 音量键拍照", 12, Color.rgb(210, 225, 210));
        controls.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        zoomBar = new SeekBar(this);
        zoomBar.setMax(1000);
        zoomBar.setContentDescription("相机放大倍数");
        zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                if (user) setZoom(1f + (maxZoom - 1f) * progress / 1000f);
            }
        });
        controls.addView(zoomBar, new LinearLayout.LayoutParams(-1, dp(34)));
        buttons = Ui.row(this);
        buttons.setGravity(Gravity.CENTER);
        done = Ui.button(this, "完成", false, this::finishSafely);
        zoomLabel = Ui.text(this, "1.0×", 16, Color.WHITE);
        zoomLabel.setGravity(Gravity.CENTER);
        shutter = Ui.button(this, "拍下这一页", true, this::capture);
        shutter.setEnabled(false);
        buttons.addView(done); buttons.addView(zoomLabel); buttons.addView(shutter);
        controls.addView(buttons, new LinearLayout.LayoutParams(-1, -2));
        body.addView(controls);
        applyLayout(getResources().getConfiguration());
        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                suppressTap = true;
                return !capturing && maxZoom > 1f;
            }
            @Override public boolean onScale(ScaleGestureDetector detector) {
                setZoom(CameraGeometry.pinchZoom(currentZoom, detector.getScaleFactor(), maxZoom));
                return true;
            }
        });
        preview.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                view.getParent().requestDisallowInterceptTouchEvent(true);
                downX = event.getX(); downY = event.getY();
                downAt = event.getEventTime(); suppressTap = false;
            } else if (event.getPointerCount() > 1) suppressTap = true;
            scaleDetector.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                int slop = ViewConfiguration.get(this).getScaledTouchSlop();
                if (!suppressTap && event.getEventTime() - downAt < 450
                        && Math.hypot(event.getX() - downX, event.getY() - downY) < slop) {
                    view.performClick(); tapFocus(event.getX(), event.getY());
                }
            } else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) suppressTap = true;
            return true;
        });
    }

    private void applyLayout(Configuration configuration) {
        boolean landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE;
        body.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        viewfinder.setLayoutParams(landscape ? new LinearLayout.LayoutParams(0, -1, 1)
                : new LinearLayout.LayoutParams(-1, 0, 1));
        controls.setLayoutParams(landscape ? new LinearLayout.LayoutParams(dp(136), -1)
                : new LinearLayout.LayoutParams(-1, -2));
        buttons.setOrientation(landscape ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        done.setLayoutParams(landscape ? new LinearLayout.LayoutParams(-1, dp(46))
                : new LinearLayout.LayoutParams(dp(66), dp(48)));
        zoomLabel.setLayoutParams(landscape ? new LinearLayout.LayoutParams(-1, dp(34))
                : new LinearLayout.LayoutParams(0, dp(48), 1));
        shutter.setLayoutParams(landscape ? new LinearLayout.LayoutParams(-1, dp(66))
                : new LinearLayout.LayoutParams(dp(146), dp(52)));
        hint.setMaxLines(landscape ? 3 : 2);
        focusOverlay.clear();
        preview.post(() -> configureTransform(preview.getWidth(), preview.getHeight()));
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        // Keep the view, then rebind camera output after its new geometry settles.
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        if (rotation != displayRotation) {
            displayRotation = rotation;
        }
        applyLayout(configuration);
        schedulePreviewRefresh();
    }

    private void schedulePreviewRefresh() {
        main.removeCallbacks(refreshPreview);
        main.postDelayed(refreshPreview, 180);
    }

    private void ensureCameraThread() {
        if (cameraHandler != null) return;
        cameraThread = new HandlerThread("PPT-camera"); cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    @Override protected void onResume() {
        super.onResume();
        if (preview == null) return;
        generation++; resumed = true; cameraRetries = 0;
        ensureCameraThread();
        displayManager.registerDisplayListener(displayListener, main);
        main.post(ticker);
        if (preview.isAvailable()) openCamera();
    }

    @Override protected void onPause() {
        resumed = false; generation++;
        main.removeCallbacks(ticker);
        main.removeCallbacks(refreshPreview);
        main.removeCallbacks(saveZoomPreference);
        saveZoomPreference.run();
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        detachAndCloseCamera();
        super.onPause();
    }

    /** Old callbacks close their own resources, never a newly resumed camera's fields. */
    private synchronized void detachAndCloseCamera() {
        if (shutter != null) shutter.setEnabled(false);
        Handler oldHandler = cameraHandler;
        HandlerThread oldThread = cameraThread;
        CameraCaptureSession oldSession = session;
        CameraDevice oldCamera = camera;
        ImageReader oldReader = reader;
        Surface oldSurface = previewSurface;
        session = null; camera = null; reader = null; previewSurface = null; repeating = null;
        cameraHandler = null; cameraThread = null;
        opening = false; shot = null; capturing = false;
        focusAttempt = null; captureAfterFocus = false; focusLockedAt = 0; reportedCrop = null;
        zoomAttempt = null;
        previewState.detached();
        previewMapping = null;
        Runnable close = () -> {
            if (oldSession != null) oldSession.close();
            if (oldCamera != null) oldCamera.close();
            if (oldReader != null) { pendingShots.remove(oldReader); oldReader.close(); }
            if (oldSurface != null) oldSurface.release();
            if (oldThread != null) oldThread.quitSafely();
        };
        if (oldHandler != null) oldHandler.post(close); else close.run();
    }

    private synchronized void openCamera() {
        if (opening || camera != null || !resumed || cameraHandler == null) return;
        previewState.observe(preview.getSurfaceTexture(), preview.getWidth(), preview.getHeight(),
                getWindowManager().getDefaultDisplay().getRotation());
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            showError(generation, "相机权限未开启，请返回后允许权限"); return;
        }
        opening = true;
        final int token = generation;
        final Handler handler = cameraHandler;
        try {
            CameraManager manager = getSystemService(CameraManager.class);
            String chosen = null;
            int bestScore = Integer.MIN_VALUE;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics candidate = manager.getCameraCharacteristics(id);
                Integer facing = candidate.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    int score = cameraScore(candidate);
                    if (score > bestScore) { chosen = id; characteristics = candidate; bestScore = score; }
                }
            }
            if (chosen == null) {
                if (manager.getCameraIdList().length == 0) throw new IOException("此设备没有可用相机");
                chosen = manager.getCameraIdList()[0];
                characteristics = manager.getCameraCharacteristics(chosen);
            }
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) throw new IOException("相机没有可用拍摄配置");
            Size jpeg = chooseJpeg(map.getOutputSizes(ImageFormat.JPEG));
            previewSize = choosePreview(map.getOutputSizes(SurfaceTexture.class), jpeg);
            Integer source = characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            realtimeTimestamp = source != null && source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
            distortionCorrectionMode = -1;
            if (Build.VERSION.SDK_INT >= 28) {
                int[] correction = characteristics.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES);
                if (contains(correction, CaptureRequest.DISTORTION_CORRECTION_MODE_FAST))
                    distortionCorrectionMode = CaptureRequest.DISTORTION_CORRECTION_MODE_FAST;
                else if (contains(correction, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY))
                    distortionCorrectionMode = CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY;
                else if (contains(correction, CaptureRequest.DISTORTION_CORRECTION_MODE_OFF))
                    distortionCorrectionMode = CaptureRequest.DISTORTION_CORRECTION_MODE_OFF;
            }
            sensorArea = distortionCorrectionMode == CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
                    ? characteristics.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
                    : characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (sensorArea == null) sensorArea = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (sensorArea == null) throw new IOException("相机未报告传感器范围");
            Float availableZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoom = availableZoom == null ? 1f : Math.max(1f, Math.min(6f, availableZoom));
            zoomRatioSupported = false;
            if (Build.VERSION.SDK_INT >= 30) {
                Range<Float> range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                zoomRatioSupported = range != null && range.contains(1f)
                        && characteristics.getAvailableCaptureRequestKeys().contains(CaptureRequest.CONTROL_ZOOM_RATIO);
                if (zoomRatioSupported) maxZoom = Math.max(1f, Math.min(6f, range.getUpper()));
            }
            rotateAndCropSupported = Build.VERSION.SDK_INT >= 31
                    && contains(characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES),
                            CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
            autoFramingSupported = Build.VERSION.SDK_INT >= 34
                    && Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.CONTROL_AUTOFRAMING_AVAILABLE));
            currentZoom = CameraGeometry.clampZoom(currentZoom, maxZoom);
            saveZoomPreference.run();
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 90 : orientation;
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            frontFacing = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            defaultAfMode = chooseAfMode(modes, true); tapAfMode = chooseAfMode(modes, false);
            Integer afRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            Integer aeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            maxAfRegions = afRegions == null ? 0 : afRegions;
            maxAeRegions = aeRegions == null ? 0 : aeRegions;
            final ImageReader openedReader = ImageReader.newInstance(jpeg.getWidth(), jpeg.getHeight(), ImageFormat.JPEG, 2);
            reader = openedReader;
            openedReader.setOnImageAvailableListener(this::saveImage, handler);
            manager.openCamera(chosen, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice opened) {
                    synchronized (CameraActivity.this) {
                        if (!valid(token) || cameraHandler != handler || reader != openedReader) { opened.close(); return; }
                        opening = false; camera = opened;
                        handler.post(() -> createSession(opened, openedReader, handler, token));
                    }
                }
                @Override public void onDisconnected(CameraDevice disconnected) {
                    disconnected.close();
                    synchronized (CameraActivity.this) {
                        if (!valid(token)) return;
                        opening = false;
                        if (camera == disconnected) camera = null;
                        showError(token, "相机连接中断，录音继续；请返回后重试");
                    }
                }
                @Override public void onError(CameraDevice failed, int error) {
                    failed.close();
                    synchronized (CameraActivity.this) {
                        if (!valid(token)) return;
                        opening = false;
                        if (camera == failed) camera = null;
                        if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) retryCamera(token);
                        else showError(token, "相机暂时不可用（" + error + "），请返回重试");
                    }
                }
            }, main);
            updateZoomLabel();
        } catch (Exception error) {
            opening = false;
            if (error instanceof CameraAccessException && (((CameraAccessException) error).getReason() == CameraAccessException.CAMERA_IN_USE
                    || ((CameraAccessException) error).getReason() == CameraAccessException.MAX_CAMERAS_IN_USE)) retryCamera(token);
            else showError(token, error.getMessage());
        }
    }

    private static int chooseAfMode(int[] supported, boolean continuous) {
        int[] preference = continuous
                ? new int[] {CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE, CaptureRequest.CONTROL_AF_MODE_AUTO,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO, CaptureRequest.CONTROL_AF_MODE_MACRO,
                    CaptureRequest.CONTROL_AF_MODE_EDOF, CaptureRequest.CONTROL_AF_MODE_OFF}
                : new int[] {CaptureRequest.CONTROL_AF_MODE_AUTO, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO, CaptureRequest.CONTROL_AF_MODE_MACRO,
                    CaptureRequest.CONTROL_AF_MODE_EDOF, CaptureRequest.CONTROL_AF_MODE_OFF};
        for (int wanted : preference) if (supported != null) for (int mode : supported) if (mode == wanted) return wanted;
        return CaptureRequest.CONTROL_AF_MODE_OFF;
    }

    private static boolean contains(int[] values, int wanted) {
        if (values != null) for (int value : values) if (value == wanted) return true;
        return false;
    }

    /** Do not assume camera ID ordering identifies the autofocus-capable main camera. */
    private int cameraScore(CameraCharacteristics candidate) {
        int[] af = candidate.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        int score = contains(af, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ? 10000
                : contains(af, CaptureRequest.CONTROL_AF_MODE_AUTO) ? 9000 : 0;
        if (Build.VERSION.SDK_INT >= 28 && contains(candidate.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) score += 1000;
        if (Build.VERSION.SDK_INT >= 30 && candidate.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) score += 100;
        return score;
    }

    private void retryCamera(int token) {
        main.post(() -> {
            if (!valid(token)) return;
            if (cameraRetries++ >= 4) { showError(token, "相机仍被占用，请稍后重试；录音继续运行"); return; }
            hint.setText("正在等待相机释放…"); restartCamera(500);
        });
    }

    private void restartCamera(long delayMs) {
        if (!resumed) return;
        generation++; detachAndCloseCamera();
        cameraThread = new HandlerThread("PPT-camera"); cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        int token = generation;
        main.postDelayed(() -> { if (valid(token) && preview.isAvailable()) openCamera(); }, delayMs);
    }

    private Size chooseJpeg(Size[] sizes) {
        if (sizes == null || sizes.length == 0) throw new IllegalStateException("没有 JPEG 拍摄模式");
        Size chosen = sizes[0]; long best = 0;
        for (Size size : sizes) {
            long area = (long) size.getWidth() * size.getHeight();
            if (area <= 16000000L && area > best) { best = area; chosen = size; }
        }
        return chosen;
    }

    private Size choosePreview(Size[] sizes, Size jpeg) {
        if (sizes == null || sizes.length == 0) throw new IllegalStateException("没有预览模式");
        Size chosen = sizes[0];
        double ratio = (double) jpeg.getWidth() / jpeg.getHeight(), bestDifference = Double.MAX_VALUE;
        long bestArea = 0;
        for (Size size : sizes) {
            if (size.getWidth() > 1920 || size.getHeight() > 1440) continue;
            double difference = Math.abs((double) size.getWidth() / size.getHeight() - ratio);
            long area = (long) size.getWidth() * size.getHeight();
            if (difference < bestDifference - .001 || (Math.abs(difference - bestDifference) < .001 && area > bestArea)) {
                chosen = size; bestDifference = difference; bestArea = area;
            }
        }
        return chosen;
    }

    private synchronized void createSession(CameraDevice device, ImageReader imageReader, Handler handler, int token) {
        if (!valid(token) || camera != device || reader != imageReader) return;
        try {
            final CameraPreviewState.Ticket ticket = previewState.request(token);
            if (ticket == null) { main.post(this::schedulePreviewRefresh); return; }
            SurfaceTexture texture = (SurfaceTexture) ticket.surface;
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            final Surface surface = new Surface(texture); previewSurface = surface;
            final CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(surface);
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_MODE, defaultAfMode);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            applyCameraGeometry(builder);
            repeating = builder;
            device.createCaptureSession(Arrays.asList(surface, imageReader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    synchronized (CameraActivity.this) {
                        if (!valid(token) || camera != device || reader != imageReader || repeating != builder) { configured.close(); return; }
                        if (!previewState.markReady(ticket, token)) {
                            configured.close(); main.post(CameraActivity.this::schedulePreviewRefresh); return;
                        }
                        session = configured; cameraRetries = 0;
                        try {
                            configured.setRepeatingRequest(builder.build(), captureCallback(token), handler);
                            main.post(() -> {
                                if (!valid(token)) return;
                                configureTransform(preview.getWidth(), preview.getHeight());
                                shutter.setEnabled(previewState.isReady(token));
                                if (!previewState.isReady(token)) schedulePreviewRefresh();
                                updateZoomLabel();
                                hint.setText("点击对焦 · 双指缩放 · 音量键拍照");
                            });
                        } catch (Exception error) {
                            previewState.detached();
                            Log.w("HuijiCamera", "Starting preview failed", error);
                            showError(token, "取景启动失败，请返回相机重试");
                        }
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    failed.close();
                    if (valid(token)) showError(token, "相机预览未准备好，请返回重试");
                }
            }, handler);
        } catch (Exception error) { showError(token, error.getMessage()); }
    }

    private CameraCaptureSession.CaptureCallback captureCallback(final int token) {
        return new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureStarted(CameraCaptureSession callbackSession, CaptureRequest request, long timestamp, long frameNumber) {
                synchronized (CameraActivity.this) {
                    if (!valid(token) || callbackSession != session) return;
                    FocusAttempt attempt = focusAttempt;
                    Integer trigger = request.get(CaptureRequest.CONTROL_AF_TRIGGER);
                    if (attempt != null && request.getTag() == attempt && trigger != null
                            && trigger == CaptureRequest.CONTROL_AF_TRIGGER_START) attempt.triggerFrame = frameNumber;
                }
            }
            @Override public void onCaptureCompleted(CameraCaptureSession callbackSession, CaptureRequest request, TotalCaptureResult result) {
                synchronized (CameraActivity.this) {
                    if (!valid(token) || callbackSession != session || repeating == null) return;
                    Rect requestedCrop = request.get(CaptureRequest.SCALER_CROP_REGION);
                    Rect currentCrop = repeating.get(CaptureRequest.SCALER_CROP_REGION);
                    Rect actualCrop = result.get(CaptureResult.SCALER_CROP_REGION);
                    if (actualCrop != null && requestedCrop != null && requestedCrop.equals(currentCrop)) reportedCrop = new Rect(actualCrop);
                    ZoomAttempt zoom = zoomAttempt;
                    if (zoom != null && request.getTag() == zoom) {
                        boolean applied;
                        if (Build.VERSION.SDK_INT >= 30 && zoomRatioSupported) {
                            Float actual = result.get(CaptureResult.CONTROL_ZOOM_RATIO);
                            applied = actual != null && Math.abs(actual - zoom.zoom) <= Math.max(.02f, zoom.zoom * .02f);
                        } else applied = actualCrop != null && requestedCrop != null
                                && Math.abs(actualCrop.width() - requestedCrop.width()) <= Math.max(4, requestedCrop.width() / 50);
                        if (applied) zoomAttempt = null;
                        else if (SystemClock.elapsedRealtime() - zoom.at > 1200) {
                            zoomAttempt = null;
                            showError(token, "镜头未确认缩放，请返回相机重试");
                        }
                    }
                    FocusAttempt attempt = focusAttempt;
                    if (attempt == null || request.getTag() != attempt || attempt.triggerFrame < 0
                            || result.getFrameNumber() < attempt.triggerFrame) return;
                    Integer state = result.get(CaptureResult.CONTROL_AF_STATE);
                    if (state != null && state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)
                        finishFocus(token, attempt, true, "已对焦");
                    else if (state != null && state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
                        finishFocus(token, attempt, false, "未能锁定焦点，请点文字边缘重试");
                }
            }
            @Override public void onCaptureFailed(CameraCaptureSession callbackSession, CaptureRequest request, CaptureFailure failure) {
                synchronized (CameraActivity.this) {
                    if (!valid(token) || callbackSession != session) return;
                    FocusAttempt attempt = focusAttempt;
                    if (attempt != null && request.getTag() == attempt) finishFocus(token, attempt, false, "对焦请求未完成");
                    ZoomAttempt zoom = zoomAttempt;
                    if (zoom != null && request.getTag() == zoom) {
                        zoomAttempt = null;
                        Log.w("HuijiCamera", "Zoom capture failed, reason=" + failure.getReason());
                        showError(token, "缩放请求未完成，请返回相机重试");
                    }
                }
            }
        };
    }

    private Rect requestCrop() {
        // With zoomRatio the region coordinates describe the *post-zoom* full
        // active array. Applying a second digital crop would zoom twice and AF
        // regions in the old physical crop would point at the wrong text.
        int[] crop = CameraGeometry.requestCrop(sensorArea.left, sensorArea.top, sensorArea.width(),
                sensorArea.height(), currentZoom, maxZoom, zoomRatioSupported);
        return new Rect(crop[0], crop[1], crop[2], crop[3]);
    }

    private void applyCameraGeometry(CaptureRequest.Builder builder) {
        builder.set(CaptureRequest.SCALER_CROP_REGION, requestCrop());
        if (Build.VERSION.SDK_INT >= 30 && zoomRatioSupported)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom);
        if (Build.VERSION.SDK_INT >= 31 && rotateAndCropSupported)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
        if (Build.VERSION.SDK_INT >= 34 && autoFramingSupported)
            builder.set(CaptureRequest.CONTROL_AUTOFRAMING, CaptureRequest.CONTROL_AUTOFRAMING_OFF);
        if (Build.VERSION.SDK_INT >= 28 && distortionCorrectionMode >= 0)
            builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, distortionCorrectionMode);
    }

    private boolean valid(int token) { return resumed && generation == token; }

    private int relativeRotation() {
        int degrees = getWindowManager().getDefaultDisplay().getRotation() * 90;
        return (sensorOrientation + (frontFacing ? degrees : -degrees) + 360) % 360;
    }

    private void tapFocus(float x, float y) {
        if (capturing || session == null || previewSize == null || cameraHandler == null || !previewState.isReady(generation)) return;
        PreviewMapping mapping = previewMapping;
        if (mapping == null || mapping.width != preview.getWidth() || mapping.height != preview.getHeight()) return;
        Rect crop = reportedCrop;
        if (crop == null) crop = requestCrop();
        float[] point = CameraGeometry.viewToSensor(x, y, mapping.width, mapping.height,
                previewSize.getWidth(), previewSize.getHeight(), mapping.rotation, frontFacing,
                new int[] {crop.left, crop.top, crop.right, crop.bottom});
        if (point == null) return; // Letterbox areas have no corresponding sensor pixel.
        focusOverlay.show(x, y, Color.YELLOW);
        int token = generation;
        cameraHandler.post(() -> { if (valid(token) && !capturing) startFocus(token, point[0], point[1], false); });
    }

    private boolean supportsAfTrigger() {
        return tapAfMode == CaptureRequest.CONTROL_AF_MODE_AUTO
                || tapAfMode == CaptureRequest.CONTROL_AF_MODE_MACRO
                || tapAfMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                || tapAfMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO;
    }

    private synchronized void startFocus(int token, float x, float y, boolean takePhoto) {
        if (!valid(token) || repeating == null || session == null || cameraHandler == null) return;
        captureAfterFocus = takePhoto; focusLockedAt = 0;
        zoomAttempt = null;
        final FocusAttempt attempt = new FocusAttempt(++focusSequence);
        focusAttempt = attempt;
        try {
            repeating.setTag(null);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(repeating.build(), null, cameraHandler);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            repeating.set(CaptureRequest.CONTROL_AF_MODE, tapAfMode);
            Rect crop = repeating.get(CaptureRequest.SCALER_CROP_REGION);
            if (crop == null) crop = sensorArea;
            int[] box = CameraGeometry.meteringBox(x, y, new int[] {crop.left, crop.top, crop.right, crop.bottom});
            MeteringRectangle[] region = {new MeteringRectangle(new Rect(box[0], box[1], box[2], box[3]), MeteringRectangle.METERING_WEIGHT_MAX)};
            if (maxAfRegions > 0) repeating.set(CaptureRequest.CONTROL_AF_REGIONS, region);
            if (maxAeRegions > 0) repeating.set(CaptureRequest.CONTROL_AE_REGIONS, region);
            repeating.setTag(attempt);
            session.setRepeatingRequest(repeating.build(), captureCallback(token), cameraHandler);
            if (!supportsAfTrigger()) {
                finishFocus(token, attempt, false, "此镜头采用固定 / 自动景深，不支持点选对焦"); return;
            }
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(repeating.build(), captureCallback(token), cameraHandler);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            main.post(() -> {
                if (valid(token) && focusAttempt == attempt)
                    hint.setText(maxAfRegions > 0 ? "正在对焦…" : "镜头不支持点选区域，正在自动对焦…");
            });
            cameraHandler.postDelayed(() -> {
                if (valid(token) && focusAttempt == attempt) finishFocus(token, attempt, false, "对焦等待超时，请检查照片清晰度");
            }, FOCUS_TIMEOUT_MS);
        } catch (Exception error) {
            Log.w("HuijiCamera", "Focus request failed", error);
            finishFocus(token, attempt, false, "对焦暂不可用，请返回相机重试");
        }
    }

    private synchronized void finishFocus(int token, FocusAttempt attempt, boolean focused, String message) {
        if (!valid(token) || focusAttempt != attempt) return;
        focusAttempt = null;
        focusLockedAt = focused ? SystemClock.elapsedRealtime() : 0;
        final boolean takePhoto = captureAfterFocus;
        captureAfterFocus = false;
        main.post(() -> {
            if (!valid(token) || focusSequence != attempt.sequence) return;
            focusOverlay.result(focused ? Color.rgb(94, 230, 150) : Color.rgb(255, 184, 78));
            hint.setText(message + (takePhoto && !focused ? " · 已按当前焦点拍摄" : ""));
        });
        if (takePhoto) captureStill(token);
        else if (cameraHandler != null) cameraHandler.postDelayed(() -> {
            if (valid(token) && !capturing && focusAttempt == null && focusSequence == attempt.sequence) restoreContinuousFocus(token);
        }, 4000);
    }

    private synchronized void restoreContinuousFocus(int token) {
        if (!valid(token) || session == null || repeating == null) return;
        try {
            repeating.setTag(null);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(repeating.build(), null, cameraHandler);
            repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            repeating.set(CaptureRequest.CONTROL_AF_MODE, defaultAfMode);
            clearMeteringRegions();
            focusLockedAt = 0;
            session.setRepeatingRequest(repeating.build(), captureCallback(token), cameraHandler);
        } catch (Exception error) {
            Log.w("HuijiCamera", "Restoring autofocus failed", error);
            showError(token, "自动对焦恢复失败，请返回相机重试");
        }
    }

    private void clearMeteringRegions() {
        // A zero-weight region asks the device to choose its own area. Keep a
        // valid rectangle instead of an empty metadata array for vendor HALs.
        MeteringRectangle[] neutral = {new MeteringRectangle(sensorArea, 0)};
        if (maxAfRegions > 0) repeating.set(CaptureRequest.CONTROL_AF_REGIONS, neutral);
        if (maxAeRegions > 0) repeating.set(CaptureRequest.CONTROL_AE_REGIONS, neutral);
    }

    private void capture() {
        Handler handler = cameraHandler;
        if (capturing || camera == null || session == null || reader == null || handler == null
                || !previewState.isReady(generation)) return;
        capturing = true; shutter.setEnabled(false); zoomBar.setEnabled(false);
        final int token = generation;
        handler.post(() -> {
            if (!valid(token) || shot != null) return;
            if (focusAttempt != null) { captureAfterFocus = true; return; }
            if (focusLockedAt > 0 && SystemClock.elapsedRealtime() - focusLockedAt < 4000) captureStill(token);
            else {
                Rect crop = repeating == null ? null : repeating.get(CaptureRequest.SCALER_CROP_REGION);
                if (crop == null) crop = sensorArea;
                main.post(() -> {
                    if (valid(token)) focusOverlay.show(preview.getWidth() / 2f, preview.getHeight() / 2f, Color.YELLOW);
                });
                startFocus(token, crop.exactCenterX(), crop.exactCenterY(), true);
            }
        });
    }

    private synchronized void captureStill(final int token) {
        if (!valid(token) || camera == null || session == null || reader == null || repeating == null || shot != null) return;
        final Shot pending = new Shot(meetingId, talkId, realtimeTimestamp);
        final ImageReader captureReader = reader;
        final CameraCaptureSession captureSession = session;
        shot = pending; pendingShots.put(captureReader, pending);
        try {
            CaptureRequest.Builder still = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            still.addTarget(captureReader.getSurface());
            copySetting(repeating, still, CaptureRequest.CONTROL_AF_MODE);
            copySetting(repeating, still, CaptureRequest.CONTROL_AF_REGIONS);
            copySetting(repeating, still, CaptureRequest.CONTROL_AE_REGIONS);
            copySetting(repeating, still, CaptureRequest.SCALER_CROP_REGION);
            if (Build.VERSION.SDK_INT >= 30 && zoomRatioSupported)
                copySetting(repeating, still, CaptureRequest.CONTROL_ZOOM_RATIO);
            if (Build.VERSION.SDK_INT >= 31 && rotateAndCropSupported)
                copySetting(repeating, still, CaptureRequest.SCALER_ROTATE_AND_CROP);
            if (Build.VERSION.SDK_INT >= 34 && autoFramingSupported)
                copySetting(repeating, still, CaptureRequest.CONTROL_AUTOFRAMING);
            if (Build.VERSION.SDK_INT >= 28 && distortionCorrectionMode >= 0)
                copySetting(repeating, still, CaptureRequest.DISTORTION_CORRECTION_MODE);
            still.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            still.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            still.set(CaptureRequest.JPEG_QUALITY, (byte) 96);
            still.set(CaptureRequest.JPEG_ORIENTATION, relativeRotation());
            captureSession.capture(still.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession callbackSession, CaptureRequest request, CaptureFailure failure) {
                    synchronized (CameraActivity.this) {
                        if (!valid(token) || callbackSession != session || shot != pending) return;
                        pendingShots.remove(captureReader, pending); shot = null; capturing = false;
                        restoreContinuousFocus(token);
                        showError(token, "这页未拍摄成功，请重拍；录音继续");
                    }
                }
            }, cameraHandler);
            main.postDelayed(() -> {
                if (!valid(token) || shot != pending || !capturing) return;
                pendingShots.remove(captureReader, pending); restartCamera(300);
                showError(generation, "照片未收到，相机已重新准备，请重拍");
            }, 15000);
        } catch (Exception error) {
            pendingShots.remove(captureReader, pending);
            if (shot == pending) { shot = null; capturing = false; }
            restoreContinuousFocus(token); showError(token, error.getMessage());
        }
    }

    private static <T> void copySetting(CaptureRequest.Builder source, CaptureRequest.Builder target, CaptureRequest.Key<T> key) {
        T value = source.get(key);
        if (value != null) target.set(key, value);
    }

    private void saveImage(ImageReader source) {
        Image image = null; File temp = null; Shot pending = null;
        String activityKey = null;
        final int token = generation;
        try {
            image = source.acquireNextImage();
            if (image == null) return;
            pending = pendingShots.remove(source);
            if (pending == null) return;
            activityKey = "camera-save:" + pending.id;
            store.beginActivity(activityKey);
            JSONObject owner = store.get("talks", pending.talkId);
            if (owner == null || !pending.meetingId.equals(owner.optString("meetingId")))
                throw new IOException("这场报告已被删除，照片未写回");
            long imageNs = image.getTimestamp();
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            File finalFile = store.photoFile(pending.id);
            temp = new File(finalFile.getParentFile(), finalFile.getName() + ".pending");
            try (FileOutputStream out = new FileOutputStream(temp)) {
                byte[] bytes = new byte[Math.min(65536, buffer.remaining())];
                while (buffer.hasRemaining()) {
                    int count = Math.min(bytes.length, buffer.remaining());
                    buffer.get(bytes, 0, count); out.write(bytes, 0, count);
                }
                out.getFD().sync();
            }
            if (!temp.renameTo(finalFile)) throw new IOException("无法保存照片，请重拍");
            long captureNs = pending.realtimeTimestamp && imageNs > 0 ? imageNs : pending.shutterNs;
            RecordingService.Snapshot current = RecordingService.snapshot();
            long offset = pending.recordingId != null && pending.recordingId.equals(current.id)
                    ? RecordingService.offsetForCapture(captureNs) : -1;
            boolean linked = pending.recordingId != null && offset >= 0;
            long order = 0; JSONArray all = store.all("slides");
            for (int index = 0; index < all.length(); index++) {
                JSONObject slide = all.optJSONObject(index);
                if (slide != null && pending.talkId.equals(slide.optString("talkId"))) order = Math.max(order, slide.optLong("order"));
            }
            JSONObject metadata = NativeStore.json("id", pending.id, "meetingId", pending.meetingId,
                    "talkId", pending.talkId, "createdAt", Ui.iso(), "capturedAt", pending.at,
                    "filename", "PPT-" + pending.id + ".jpg", "mime", "image/jpeg", "note", "",
                    "important", false, "question", false, "order", order + 1, "rotation", 0,
                    "source", "camera", "recordingId", linked ? pending.recordingId : null,
                    "audioOffsetMs", linked ? offset : null,
                    "alignmentSource", pending.realtimeTimestamp ? "sensor_timestamp" : "shutter_estimate",
                    "captureBootTimeNs", String.valueOf(captureNs),
                    "audioTimestampSource", pending.audioHardware ? "audio_hardware_boottime" : "audio_start_estimate");
            try { store.put("slides", metadata); } catch (Exception error) { finalFile.delete(); throw error; }
            // Late images may finish saving, but never change a newly opened session.
            synchronized (this) {
                if (valid(token) && source == reader && shot == pending) {
                    shot = null; capturing = false; restoreContinuousFocus(token);
                    main.post(() -> {
                        if (!valid(token) || source != reader) return;
                        saved++;
                        hint.setText("已保存 " + saved + " 页" + (linked ? " · 讲解 " + Ui.clock(offset) : " · 未关联录音"));
                        shutter.setEnabled(camera != null && session != null && previewState.isReady(token)); zoomBar.setEnabled(maxZoom > 1f);
                    });
                }
            }
        } catch (Exception error) {
            if (temp != null) temp.delete();
            synchronized (this) {
                if (valid(token) && source == reader && shot == pending) {
                    shot = null; capturing = false; restoreContinuousFocus(token);
                    showError(token, "照片未保存：" + error.getMessage());
                }
            }
        } finally {
            try { if (image != null) image.close(); }
            finally { if (activityKey != null) store.endActivity(activityKey); }
        }
    }

    private void setZoom(float requestedZoom) {
        Handler handler = cameraHandler;
        if (handler == null || sensorArea == null || capturing) return;
        float zoom = CameraGeometry.clampZoom(requestedZoom, maxZoom);
        // ScaleGestureDetector advances its previous span when onScale returns
        // true. Discarding small per-frame deltas made a slow pinch do nothing.
        if (Float.compare(currentZoom, zoom) == 0) return;
        currentZoom = zoom; updateZoomLabel(); focusOverlay.clear();
        main.removeCallbacks(saveZoomPreference);
        main.postDelayed(saveZoomPreference, 300);
        handler.removeCallbacks(applyPendingZoom);
        handler.post(applyPendingZoom);
    }

    private final Runnable applyPendingZoom = new Runnable() {
        @Override public void run() {
            final int token = generation;
            synchronized (CameraActivity.this) {
                if (cameraHandler == null || Looper.myLooper() != cameraHandler.getLooper()
                        || !valid(token) || repeating == null || session == null || capturing
                        || !previewState.isReady(token)) return;
                try {
                    boolean cancelFocus = focusAttempt != null || focusLockedAt > 0;
                    focusAttempt = null; captureAfterFocus = false; focusLockedAt = 0; focusSequence++;
                    repeating.setTag(null);
                    if (cancelFocus) {
                        repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                        session.capture(repeating.build(), null, cameraHandler);
                    }
                    repeating.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    repeating.set(CaptureRequest.CONTROL_AF_MODE, defaultAfMode);
                    clearMeteringRegions();
                    applyCameraGeometry(repeating);
                    ZoomAttempt attempt = new ZoomAttempt(currentZoom);
                    zoomAttempt = attempt; repeating.setTag(attempt);
                    session.setRepeatingRequest(repeating.build(), captureCallback(token), cameraHandler);
                } catch (Exception error) {
                    Log.w("HuijiCamera", "Applying zoom failed", error);
                    showError(token, "缩放暂不可用，请返回相机重试");
                }
            }
        }
    };

    private void updateZoomLabel() {
        zoomLabel.setText(String.format(Locale.ROOT, "%.1f×", currentZoom));
        zoomBar.setEnabled(maxZoom > 1f && !capturing);
        zoomBar.setProgress(maxZoom <= 1f ? 0 : Math.round((currentZoom - 1f) / (maxZoom - 1f) * 1000));
    }

    private void configureTransform(int width, int height) {
        boolean changed = previewState.observe(preview.getSurfaceTexture(), width, height,
                getWindowManager().getDefaultDisplay().getRotation());
        if (changed && shutter != null) shutter.setEnabled(false);
        if (previewSize == null || width <= 0 || height <= 0) return;
        int rotation = relativeRotation();
        float[] image = CameraGeometry.fitCenter(width, height, previewSize.getWidth(), previewSize.getHeight(), rotation);
        // TextureView already rotates by SENSOR_ORIENTATION. The rendering matrix and
        // touch metering use the same fit-center image rectangle and rotation.
        float[] source = new float[8], destination = new float[8];
        float[] corners = {0, 0, 1, 0, 1, 1, 0, 1};
        for (int i = 0; i < 4; i++) {
            float[] natural = CameraGeometry.rotate(corners[i * 2], corners[i * 2 + 1], sensorOrientation);
            float[] oriented = CameraGeometry.rotate(corners[i * 2], corners[i * 2 + 1], rotation);
            if (frontFacing) oriented[0] = 1f - oriented[0];
            source[i * 2] = natural[0] * width; source[i * 2 + 1] = natural[1] * height;
            destination[i * 2] = image[0] + oriented[0] * (image[2] - image[0]);
            destination[i * 2 + 1] = image[1] + oriented[1] * (image[3] - image[1]);
        }
        Matrix transform = new Matrix();
        transform.setPolyToPoly(source, 0, destination, 0, 4);
        preview.setTransform(transform);
        previewMapping = new PreviewMapping(width, height, rotation);
        focusOverlay.setImageBounds(new RectF(image[0], image[1], image[2], image[3]));
    }

    private void finishSafely() {
        if (capturing) { Toast.makeText(this, "正在对焦或保存这一页，请稍候", Toast.LENGTH_SHORT).show(); return; }
        finish();
    }
    @Override public void onBackPressed() { finishSafely(); }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_DOWN) {
            // Consume both down/up, including repeats. A press ignored while busy
            // never becomes a queued shutter when the camera later becomes ready.
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                    && !event.isCanceled() && resumed) capture();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void showError(int token, String value) {
        main.post(() -> {
            if (!valid(token) || isDestroyed()) return;
            hint.setText(value == null ? "相机暂时不可用，请返回重试" : value);
            shutter.setEnabled(session != null && camera != null && !capturing && previewState.isReady(token));
            zoomBar.setEnabled(maxZoom > 1f && !capturing);
        });
    }

    private int dp(int n) { return Ui.dp(this, n); }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        if (!resumed) return;
        previewState.observe(texture, width, height, getWindowManager().getDefaultDisplay().getRotation());
        ensureCameraThread();
        if (camera != null) schedulePreviewRefresh(); else openCamera();
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        configureTransform(width, height);
        if (session != null) schedulePreviewRefresh();
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        previewMapping = null; previewState.destroyed(texture);
        if (resumed && !capturing) {
            generation++; detachAndCloseCamera();
        }
        // If an exposure is pending, allow its separate JPEG output to finish;
        // refreshPreview rebinds after saveImage has released the shot.
        return true;
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}

    private final class FocusOverlay extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF imageBounds = new RectF();
        private float x = -1, y;
        private int color = Color.YELLOW, markerGeneration;
        FocusOverlay(Context context) { super(context); setWillNotDraw(false); }
        void setImageBounds(RectF bounds) { imageBounds.set(bounds); clear(); }
        void show(float px, float py, int markerColor) {
            markerGeneration++; x = px; y = py; color = markerColor; invalidate();
        }
        void result(int markerColor) {
            color = markerColor; invalidate();
            int marker = markerGeneration;
            main.postDelayed(() -> { if (marker == markerGeneration) clear(); }, 1600);
        }
        void clear() { markerGeneration++; x = -1; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(dp(1)); paint.setColor(0x558DA99C);
            if (!imageBounds.isEmpty()) canvas.drawRect(imageBounds, paint);
            if (x < 0) return;
            float half = dp(30), corner = dp(11);
            paint.setStrokeWidth(dp(2)); paint.setColor(color);
            float left = x - half, top = y - half, right = x + half, bottom = y + half;
            canvas.drawLine(left, top + corner, left, top, paint);
            canvas.drawLine(left, top, left + corner, top, paint);
            canvas.drawLine(right - corner, top, right, top, paint);
            canvas.drawLine(right, top, right, top + corner, paint);
            canvas.drawLine(left, bottom - corner, left, bottom, paint);
            canvas.drawLine(left, bottom, left + corner, bottom, paint);
            canvas.drawLine(right - corner, bottom, right, bottom, paint);
            canvas.drawLine(right, bottom, right, bottom - corner, paint);
        }
    }
}
