package com.skyofyao.huiji;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioRouting;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Owns microphone capture independently of every Activity and camera lifecycle. */
public final class RecordingService extends Service {
    public static final String ACTION_CHANGED = "com.skyofyao.huiji.RECORDING_CHANGED";
    private static final String ACTION_START = "com.skyofyao.huiji.RECORDING_START";
    private static final String ACTION_PAUSE = "com.skyofyao.huiji.RECORDING_PAUSE";
    private static final String ACTION_RESUME = "com.skyofyao.huiji.RECORDING_RESUME";
    private static final String ACTION_STOP = "com.skyofyao.huiji.RECORDING_STOP";
    private static final String CHANNEL = "huiji_recording";
    private static final int NOTIFICATION_ID = 101;
    private static final int RATE = AudioTimeline.SAMPLE_RATE;
    private static final long MAX_DATA_BYTES = (0xffffffffL - 36L) & ~1L;

    public static final class Snapshot {
        public final boolean active;
        public final String state, id, meetingId, talkId, error;
        public final long elapsedMs, persistedMs;
        public final boolean hardwareTimestamp;
        Snapshot(boolean active, String state, String id, String meetingId, String talkId,
                 long elapsedMs, long persistedMs, String error, boolean hardwareTimestamp) {
            this.active = active; this.state = state; this.id = id;
            this.meetingId = meetingId; this.talkId = talkId;
            this.elapsedMs = elapsedMs; this.persistedMs = persistedMs;
            this.error = error; this.hardwareTimestamp = hardwareTimestamp;
        }
    }

    private static volatile Snapshot latest = new Snapshot(false, "idle", "", "", "", 0, 0, "", false);
    private static volatile AudioTimeline latestTimeline;
    private static volatile JSONObject latestTiming;
    public static Snapshot snapshot() { return latest; }
    /** Fresh process-local evidence for imports while recording; null after a process restart. */
    public static JSONObject snapshotTiming() {
        JSONObject timing = latestTiming;
        try { return timing == null ? null : new JSONObject(timing.toString()); }
        catch (Exception ignored) { return null; }
    }
    /** Parameter must use elapsedRealtimeNanos; Camera2 UNKNOWN timestamps are not compatible. */
    public static long offsetForCapture(long bootTimeNs) {
        AudioTimeline t = latestTimeline;
        return t == null ? -1 : t.offsetForCapture(bootTimeNs);
    }
    public static void start(Context context, String meetingId, String talkId) {
        startRequest(context, meetingId, talkId, null);
    }
    /** Video may stop only the exact recording it requested, including startup cancellation. */
    public static String startOwned(Context context, String meetingId, String talkId) {
        String requestedId = "rec_" + UUID.randomUUID().toString().replace("-", "");
        startRequest(context, meetingId, talkId, requestedId);
        return requestedId;
    }
    private static void startRequest(Context context, String meetingId, String talkId, String requestedId) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("请先允许麦克风权限");
        Intent i = intent(context, ACTION_START).putExtra("meetingId", meetingId).putExtra("talkId", talkId);
        if (requestedId != null) i.putExtra("targetRecordingId", requestedId);
        context.startForegroundService(i); // Caller must be the visible Activity after permission grant.
    }
    public static void pause(Context context) { send(context, ACTION_PAUSE); }
    public static void resume(Context context) { send(context, ACTION_RESUME); }
    public static void stop(Context context) { send(context, ACTION_STOP); }
    public static void stopIfId(Context context, String expectedId) {
        if (expectedId != null && expectedId.matches("rec_[0-9a-f]{32}"))
            context.startService(intent(context, ACTION_STOP).putExtra("targetRecordingId", expectedId));
    }
    private static void send(Context c, String action) {
        if (latest.active) c.startService(intent(c, action));
    }
    private static Intent intent(Context c, String action) {
        return new Intent(c, RecordingService.class).setAction(action);
    }

    private static final class Command {
        final String action, meetingId, talkId, reason;
        final String targetRecordingId;
        final int startId;
        Command(String action, String meetingId, String talkId, String reason) {
            this(action, meetingId, talkId, reason, null, 0);
        }
        Command(String action, String meetingId, String talkId, String reason, String targetId, int startId) {
            this.action = action; this.meetingId = meetingId; this.talkId = talkId; this.reason = reason;
            this.targetRecordingId = targetId; this.startId = startId;
        }
    }
    private final LinkedBlockingQueue<Command> commands = new LinkedBlockingQueue<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;
    private volatile boolean captureSilenced;
    private Thread worker;
    private NativeStore store;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private PowerManager.WakeLock wakeLock;
    private volatile AudioRecord recorder;
    private RandomAccessFile wav;
    private File wavFile;
    private AudioTimeline timeline;
    private String id, meetingId, talkId, state = "idle", error = "", startedAt;
    private String storeActivityKey;
    private volatile boolean active;
    private volatile int recordingGeneration, latestStartRequestId;
    private int lastHandledStartId;
    private int routedDeviceId = -1;
    private long persistedFrames, lastCheckpointNs, lastPublishNs, lastModeCheckNs, lastReadNs;
    private final JSONArray events = new JSONArray();
    private final byte[] buffer = new byte[3200];
    private final AudioTimestamp timestamp = new AudioTimestamp();

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change < 0) interruptCapture("其他音频或来电取得音频焦点，录音已暂停；请确认后继续");
    };
    private final AudioRouting.OnRoutingChangedListener routeListener = routing ->
            commands.offer(new Command("route", null, null, null));
    private final AudioManager.AudioRecordingCallback recordingCallback = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            AudioRecord r = recorder;
            if (r == null || Build.VERSION.SDK_INT < 29) return;
            for (AudioRecordingConfiguration c : configs) {
                if (c.getClientAudioSessionId() == r.getAudioSessionId() && c.isClientSilenced()) {
                    captureSilenced = true;
                    interruptCapture("麦克风被系统静音或其他应用占用，录音已暂停；请确认后继续");
                    break;
                }
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "持续会议录音", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("锁屏或切换应用时显示录音状态，可暂停、继续和结束");
        channel.setSound(null, null);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":meeting_audio");
        wakeLock.setReferenceCounted(false);
        worker = new Thread(this::runWorker, "HuijiAudioCapture");
        worker.start();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        String action = intent.getAction();
        if (ACTION_START.equals(action)) {
            latestStartRequestId = startId;
            try {
                Notification n = notification(new Snapshot(true, "starting", "", "", "", 0, 0, "", false));
                if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                else startForeground(NOTIFICATION_ID, n);
            } catch (RuntimeException e) {
                latest = new Snapshot(false, "interrupted", "", "", "", 0, 0, friendly(e), false);
                sendBroadcast(new Intent(ACTION_CHANGED).setPackage(getPackageName()));
                stopSelf();
                return START_NOT_STICKY;
            }
        } else if (!latest.active && !(ACTION_STOP.equals(action) && intent.hasExtra("targetRecordingId"))) {
            stopSelf();
            return START_NOT_STICKY;
        }
        commands.offer(new Command(action, intent.getStringExtra("meetingId"), intent.getStringExtra("talkId"), null,
                intent.getStringExtra("targetRecordingId"), startId));
        // Deliberately never restart a microphone after a process kill, boot or task-manager stop.
        return START_NOT_STICKY;
    }

    private void runWorker() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        while (true) {
            try {
                Command c = commands.poll(recorder == null ? 250 : 10, TimeUnit.MILLISECONDS);
                if (c != null) {
                    if ("destroy".equals(c.action)) {
                        if (active) finish(false, "系统结束了录音服务；已保留最近写入的音频");
                        return;
                    }
                    handle(c);
                }
                if (recorder != null && "recording".equals(state)) readAudio();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (active) finish(false, "录音线程被中断；已保留最近写入的音频");
                return;
            } catch (Exception e) {
                if (active || id != null) finish(false, friendly(e));
                else {
                    latest = new Snapshot(false, "interrupted", "", "", "", 0, 0, friendly(e), false);
                    main.post(() -> {
                        sendBroadcast(new Intent(ACTION_CHANGED).setPackage(getPackageName()));
                        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
                    });
                }
            }
        }
    }

    private void handle(Command c) throws Exception {
        if (c.startId > 0) lastHandledStartId = c.startId;
        if (ACTION_START.equals(c.action)) {
            if (active) { publish(true); return; }
            recordingGeneration++;
            if (c.meetingId == null || c.talkId == null || c.meetingId.isEmpty() || c.talkId.isEmpty())
                throw new IllegalArgumentException("请先选择会议和报告");
            store = NativeStore.get(this);
            if (c.targetRecordingId != null && !c.targetRecordingId.matches("rec_[0-9a-f]{32}"))
                throw new IllegalArgumentException("录音请求 ID 无效");
            id = c.targetRecordingId != null ? c.targetRecordingId : "rec_" + UUID.randomUUID().toString().replace("-", "");
            if (store.get("recordings", id) != null) throw new IllegalArgumentException("录音请求已处理，请重新开始");
            String activityKey = "recording:" + id;
            store.beginActivity(activityKey); storeActivityKey = activityKey;
            JSONObject owner = store.get("talks", c.talkId);
            if (owner == null || !c.meetingId.equals(owner.optString("meetingId")))
                throw new IllegalArgumentException("这场报告已被删除，请重新选择报告");
            meetingId = c.meetingId; talkId = c.talkId; startedAt = isoNow();
            state = "paused"; error = ""; persistedFrames = 0; active = true;
            timeline = new AudioTimeline(); latestTimeline = timeline;
            JSONObject record = fields();
            record.put("name", "会议录音 " + new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date()));
            record.put("startedAt", startedAt).put("endedAt", JSONObject.NULL);
            record.put("createdAt", startedAt).put("mime", "audio/wav");
            record.put("sampleRate", RATE).put("channels", 1).put("bitsPerSample", 16);
            record.put("audioFile", id + ".wav").put("chunkCount", 0);
            store.createRecording(record);
            wavFile = store.audioFile(id);
            File parent = wavFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("无法创建录音目录");
            if (parent != null && parent.getUsableSpace() < 1024 * 1024) throw new IOException("手机可用空间不足，请先释放空间");
            wav = new RandomAccessFile(wavFile, "rw");
            wav.setLength(44); writeHeader(0); wav.getFD().sync();
            resumeCapture();
        } else if (ACTION_PAUSE.equals(c.action)) {
            if (active) pauseCapture("paused", "用户暂停录音");
        } else if (ACTION_RESUME.equals(c.action)) {
            if (active && recorder == null) resumeCapture();
        } else if (ACTION_STOP.equals(c.action)) {
            if (active && (c.targetRecordingId == null || c.targetRecordingId.equals(id))) finish(true, "");
            else if (!active && c.startId > 0) main.post(() -> { if (!latest.active) stopSelf(c.startId); });
        } else if ("interrupt".equals(c.action)) {
            if (active && recorder != null) pauseCapture("interrupted", c.reason);
        } else if ("route".equals(c.action) && recorder != null) {
            AudioDeviceInfo device = recorder.getRoutedDevice();
            if (device != null) {
                if (routedDeviceId != -1 && routedDeviceId != device.getId())
                    pauseCapture("interrupted", "录音输入设备发生变化，录音已暂停；请检查麦克风后继续");
                else routedDeviceId = device.getId();
            }
        }
    }

    private void resumeCapture() throws Exception {
        if (wav == null) throw new IOException("录音文件尚未准备好");
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            state = "interrupted"; error = "麦克风权限已被关闭，请在系统设置中重新允许";
            checkpoint(); publish(true); return;
        }
        if (isCallMode()) {
            state = "interrupted"; error = "检测到通话或语音通信，结束后请手动继续录音";
            addEvent("interrupted", error); checkpoint(); publish(true); return;
        }
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(focusListener, main).setWillPauseWhenDucked(true).build();
        if (audioManager.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioManager.abandonAudioFocusRequest(focusRequest); focusRequest = null;
            state = "interrupted"; error = "当前无法取得音频焦点，请结束其他音频或通话后重试";
            addEvent("interrupted", error); checkpoint(); publish(true); return;
        }
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) throw new IOException("本机不支持 16 kHz 单声道录音");
        AudioRecord r = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(min * 4, RATE)).build();
        recorder = r;
        if (r.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("麦克风初始化失败");
        captureSilenced = false; routedDeviceId = -1;
        if (Build.VERSION.SDK_INT >= 29) r.registerAudioRecordingCallback(command -> main.post(command), recordingCallback);
        r.addOnRoutingChangedListener(routeListener, main);
        wakeLock.acquire();
        r.startRecording();
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("麦克风未能开始录音");
        long now = SystemClock.elapsedRealtimeNanos();
        timeline.begin(now, System.currentTimeMillis()); lastReadNs = now; lastModeCheckNs = now;
        state = "recording"; error = "";
        addEvent("recording", "开始或继续录音");
        checkpoint(); publish(true);
    }

    private void readAudio() throws Exception {
        if (captureSilenced) { pauseCapture("interrupted", "麦克风被系统静音，录音已暂停；请检查后继续"); return; }
        long now = SystemClock.elapsedRealtimeNanos();
        if (now - lastModeCheckNs > 500_000_000L) {
            lastModeCheckNs = now;
            if (isCallMode()) { pauseCapture("interrupted", "检测到通话或语音通信，录音已暂停；结束后请手动继续"); return; }
            if (Build.VERSION.SDK_INT >= 29) {
                AudioRecordingConfiguration config = recorder.getActiveRecordingConfiguration();
                if (config != null && config.isClientSilenced()) {
                    captureSilenced = true;
                    pauseCapture("interrupted", "麦克风被系统静音或其他应用占用，录音已暂停；请确认后继续"); return;
                }
            }
        }
        int count = recorder.read(buffer, 0, buffer.length, AudioRecord.READ_NON_BLOCKING);
        if (count < 0) throw new IOException("麦克风读取失败（" + count + "），已保留之前的录音");
        if (count > 0 && !captureSilenced) {
            int aligned = count & ~1;
            long bytes = timeline.totalFrames() * 2;
            if (bytes + aligned > MAX_DATA_BYTES) throw new IOException("单段 WAV 已达到文件上限，请开始新录音");
            wav.seek(44 + bytes); wav.write(buffer, 0, aligned);
            timeline.appendFrames(aligned / 2L); lastReadNs = now;
            sampleTimestamp();
        } else if (now - lastReadNs > 5_000_000_000L) {
            pauseCapture("interrupted", "麦克风超过 5 秒未返回音频，录音已暂停；请检查后继续"); return;
        }
        if (now - lastCheckpointNs > 2_000_000_000L) {
            if (wavFile.getUsableSpace() < 262144) throw new IOException("手机存储空间不足，已保留之前的录音");
            checkpoint();
        }
        if (now - lastPublishNs > 500_000_000L) publish(false);
    }

    private void sampleTimestamp() {
        AudioRecord r = recorder;
        if (r != null && r.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS)
            timeline.anchor(timestamp.framePosition, timestamp.nanoTime);
    }

    private void pauseCapture(String nextState, String reason) throws Exception {
        String captureError = releaseCapture(!captureSilenced && "paused".equals(nextState));
        if (captureError != null) { nextState = "interrupted"; reason = captureError; }
        state = nextState; error = "paused".equals(nextState) ? "" : reason;
        addEvent(nextState, reason); checkpoint(); publish(true);
    }

    /** Stops/release microphone; only worker calls this, so file and frame counts stay ordered. */
    private String releaseCapture(boolean drain) {
        String failure = null;
        AudioRecord r = recorder;
        if (r != null) {
            try {
                if (drain && timeline != null && wav != null) {
                    for (int i = 0; i < 16; i++) {
                        int count = r.read(buffer, 0, buffer.length, AudioRecord.READ_NON_BLOCKING);
                        if (count <= 0) break;
                        int aligned = count & ~1;
                        long bytes = timeline.totalFrames() * 2;
                        if (bytes + aligned > MAX_DATA_BYTES) break;
                        wav.seek(44 + bytes); wav.write(buffer, 0, aligned);
                        timeline.appendFrames(aligned / 2L);
                    }
                    sampleTimestamp();
                }
            } catch (Exception e) { failure = friendly(e); }
            try { r.stop(); } catch (RuntimeException ignored) { }
            if (timeline != null) timeline.end(SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis());
            try { r.removeOnRoutingChangedListener(routeListener); } catch (RuntimeException ignored) { }
            if (Build.VERSION.SDK_INT >= 29) try { r.unregisterAudioRecordingCallback(recordingCallback); } catch (RuntimeException ignored) { }
            try { r.release(); } catch (RuntimeException ignored) { }
            recorder = null;
        }
        if (focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest); focusRequest = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        return failure;
    }

    private void finish(boolean complete, String reason) {
        if (!active && id == null) return;
        try {
            state = "saving"; publish(true);
            String captureError = releaseCapture(complete && !captureSilenced);
            if (captureError != null) { complete = false; reason = captureError; }
            state = complete ? "complete" : "interrupted";
            error = reason == null ? "" : reason;
            addEvent(state, error);
            checkpoint();
            if (store != null && id != null) store.updateRecording(id,
                    new JSONObject().put("endedAt", isoNow()).put("error", error));
        } catch (Exception e) {
            state = "interrupted"; error = friendly(e);
            // Repair as much as possible even when metadata or storage fails.
            try { if (wav != null) { writeHeader(timeline.totalFrames() * 2); wav.getFD().sync(); } } catch (Exception ignored) { }
            try { if (store != null && id != null) store.updateRecording(id,
                    fields().put("endedAt", isoNow()).put("error", error)); } catch (Exception ignored) { }
        } finally {
            active = false;
            try { if (wav != null) wav.close(); } catch (IOException ignored) { }
            wav = null;
            if (store != null && storeActivityKey != null) {
                store.endActivity(storeActivityKey); storeActivityKey = null;
            }
            publish(true);
            final int completedGeneration = recordingGeneration, completedCommandStartId = lastHandledStartId;
            main.post(() -> {
                // A newer START may already have entered onStartCommand while its
                // worker command is still queued. Do not remove its foreground status.
                if (!active && recordingGeneration == completedGeneration
                        && latestStartRequestId <= completedCommandStartId) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    if (completedCommandStartId > 0) stopSelf(completedCommandStartId); else stopSelf();
                }
            });
        }
    }

    private void checkpoint() throws Exception {
        if (timeline != null) timeline.sampleClock(SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis());
        if (wav != null && timeline != null) {
            writeHeader(timeline.totalFrames() * 2);
            wav.getFD().sync();
            persistedFrames = timeline.totalFrames();
        }
        if (store != null && id != null) store.updateRecording(id, fields());
        lastCheckpointNs = SystemClock.elapsedRealtimeNanos();
    }

    private JSONObject fields() throws Exception {
        long frames = timeline == null ? 0 : timeline.totalFrames();
        JSONObject f = new JSONObject();
        f.put("id", id).put("meetingId", meetingId).put("talkId", talkId);
        f.put("state", state).put("status", "saving".equals(state) ? "recording" : state);
        f.put("elapsedMs", AudioTimeline.framesToMs(frames)).put("durationMs", AudioTimeline.framesToMs(frames));
        f.put("persistedMs", AudioTimeline.framesToMs(persistedFrames)).put("frames", frames);
        f.put("chunkCount", frames > 0 ? 1 : 0).put("error", error).put("updatedAt", isoNow());
        f.put("segments", timeline == null ? new JSONArray() : new JSONArray(timeline.segments()));
        f.put("timingVersion", 2);
        f.put("timingClock", "utc_boottime_frames");
        f.put("events", events);
        return f;
    }

    private void writeHeader(long dataBytes) throws IOException {
        wav.seek(0);
        wav.writeBytes("RIFF"); little32(36 + dataBytes); wav.writeBytes("WAVE");
        wav.writeBytes("fmt "); little32(16); little16(1); little16(1);
        little32(RATE); little32(RATE * 2L); little16(2); little16(16);
        wav.writeBytes("data"); little32(dataBytes);
        wav.seek(44 + dataBytes);
    }
    private void little16(int n) throws IOException { wav.write(n & 255); wav.write((n >>> 8) & 255); }
    private void little32(long n) throws IOException {
        wav.write((int) (n & 255)); wav.write((int) ((n >>> 8) & 255));
        wav.write((int) ((n >>> 16) & 255)); wav.write((int) ((n >>> 24) & 255));
    }

    private void publish(boolean force) {
        if (timeline == null && id == null) return;
        if (timeline != null) timeline.sampleClock(SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis());
        try { latestTiming = new JSONObject(fields().toString()); } catch (Exception ignored) { }
        Snapshot s = new Snapshot(active, state, value(id), value(meetingId), value(talkId),
                timeline == null ? 0 : timeline.elapsedMs(), AudioTimeline.framesToMs(persistedFrames),
                value(error), timeline != null && timeline.hasHardwareTimestamp());
        latest = s; lastPublishNs = SystemClock.elapsedRealtimeNanos();
        main.post(() -> {
            if (!destroyed && s.active) getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(s));
            sendBroadcast(new Intent(ACTION_CHANGED).setPackage(getPackageName()));
        });
    }

    private Notification notification(Snapshot s) {
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (open == null) open = new Intent();
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String title = "recording".equals(s.state) ? "会记 · 正在录音" :
                "paused".equals(s.state) ? "会记 · 录音已暂停" :
                "interrupted".equals(s.state) ? "会记 · 录音中断，请检查" : "会记 · 正在保存录音";
        String text = formatDuration(s.elapsedMs) + " · " + (s.error.isEmpty() ? "录音服务运行中；可锁屏或切换应用" : s.error);
        Notification.Builder b = new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(content).setCategory(Notification.CATEGORY_SERVICE).setOngoing(true)
                .setOnlyAlertOnce(true).setShowWhen(false).setVisibility(Notification.VISIBILITY_PUBLIC);
        boolean recording = "recording".equals(s.state);
        if (!"starting".equals(s.state) && !"saving".equals(s.state)) {
            b.addAction(new Notification.Action.Builder(null, recording ? "暂停" : "继续录音",
                    serviceAction(recording ? ACTION_PAUSE : ACTION_RESUME, 1)).build());
            b.addAction(new Notification.Action.Builder(null, "结束并保存", serviceAction(ACTION_STOP, 2)).build());
        }
        return b.build();
    }
    private PendingIntent serviceAction(String action, int code) {
        return PendingIntent.getService(this, code, intent(this, action), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    private void interruptCapture(String reason) {
        if (!destroyed) commands.offer(new Command("interrupt", null, null, reason));
    }
    private boolean isCallMode() {
        int mode = audioManager.getMode();
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
    }
    private void addEvent(String type, String reason) {
        try { events.put(new JSONObject().put("type", type).put("reason", value(reason)).put("at", isoNow())
                .put("bootTimeNs", SystemClock.elapsedRealtimeNanos()).put("offsetMs", timeline == null ? 0 : timeline.elapsedMs())); }
        catch (Exception ignored) { }
    }
    private static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC")); return f.format(new Date());
    }
    private static String formatDuration(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }
    private static String value(String s) { return s == null ? "" : s; }
    private static String friendly(Exception e) {
        if (e instanceof SecurityException) return "麦克风权限或前台录音资格不可用，请回到应用重新开始";
        String message = e.getMessage(); return message == null || message.isEmpty() ? "录音发生错误，已保留之前写入的数据" : message;
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onTaskRemoved(Intent rootIntent) {
        // Swiping away the Activity must not stop a user-started foreground recording.
        super.onTaskRemoved(rootIntent);
    }
    @Override public void onDestroy() {
        destroyed = true;
        commands.offer(new Command("destroy", null, null, null));
        super.onDestroy();
    }
}
