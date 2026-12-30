package com.skyofyao.huiji;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Activity-owned, read-only audio playback and saved-offset PPT preview.
 * Put getView() outside the page ScrollView to keep transport controls visible.
 * Every player operation and callback runs on the main thread. No microphone or
 * media file is modified; leaving the Activity always releases playback.
 */
public final class ReviewPlaybackPanel {
    private static final int PROGRESS_MAX = 10000;
    private final Activity activity;
    private final NativeStore store;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private final LinearLayout root;
    private final TextView title, time, pictureLabel;
    private final Button toggleButton, stopButton;
    private final SeekBar seekBar;
    private final ImageView picture;
    private final AudioManager audioManager;
    private final AudioFocusRequest focusRequest;
    private MediaPlayer player;
    private String meetingId = "", talkId = "", recordingId;
    private boolean enhanced, ready, preparing, playWhenReady, dragging, resumed;
    private boolean disposed, receiverRegistered, focusHeld;
    private long positionMs, durationMs, requestedSeekMs = -1, queuedSeekMs = -1;
    private boolean seeking;
    private String message = "选择录音，或点 PPT 的“回听”";
    private JSONArray timelineSlides = new JSONArray();
    private String shownSlideId, shownImageKey;
    private volatile long pictureGeneration;
    private Bitmap shownBitmap;

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) pausePlayback("耳机已断开 · 已暂停");
        }
    };
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (disposed || !resumed || player == null) return;
            if (RecordingService.snapshot().active) {
                pausePlayback("正在录音 · 回放已暂停");
                closePlayer(true);
                render();
                return;
            }
            readPosition();
            render();
            if (player != null && (preparing || playWhenReady || seeking || dragging)) main.postDelayed(this, 200);
        }
    };

    public ReviewPlaybackPanel(Activity activity, NativeStore store) {
        this.activity = activity;
        this.store = store;
        audioManager = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) pausePlayback("音频被其他应用占用 · 已暂停");
                }, main).build();

        boolean landscape = activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        root = Ui.row(activity);
        root.setGravity(Gravity.CENTER_VERTICAL);
        int pad = Ui.dp(activity, landscape ? 7 : 9);
        root.setPadding(pad, Ui.dp(activity, 5), pad, Ui.dp(activity, 5));
        root.setBackground(Ui.bg(Color.rgb(235,241,231), 8, activity));
        root.setElevation(Ui.dp(activity, 3));
        LinearLayout controls = Ui.column(activity);
        root.addView(controls, new LinearLayout.LayoutParams(0, -2, 1));
        title = Ui.text(activity, message, 12, Ui.INK);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        controls.addView(title);
        LinearLayout actions = Ui.row(activity);
        toggleButton = compactButton("播放", this::toggle);
        stopButton = compactButton("停止", this::stop);
        actions.addView(toggleButton, new LinearLayout.LayoutParams(Ui.dp(activity, 64), Ui.dp(activity, 36)));
        LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(Ui.dp(activity, 58), Ui.dp(activity, 36));
        stopParams.leftMargin = Ui.dp(activity, 5);
        actions.addView(stopButton, stopParams);
        time = Ui.text(activity, "00:00 / 00:00", 11, Ui.INK);
        time.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        time.setMaxLines(1);
        actions.addView(time, new LinearLayout.LayoutParams(0, -1, 1));
        controls.addView(actions);
        seekBar = new SeekBar(activity);
        seekBar.setMax(PROGRESS_MAX);
        seekBar.setContentDescription("录音回放进度，拖动可定位时间并查看对应 PPT");
        controls.addView(seekBar, new LinearLayout.LayoutParams(-1, Ui.dp(activity, 28)));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || recordingId == null || durationMs <= 0) return;
                positionMs = fromProgress(progress);
                render();
                // Keyboard and accessibility adjustments have no touch-start/end pair.
                if (!dragging) requestSeek(positionMs);
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (!dragging) return;
                dragging = false;
                positionMs = fromProgress(bar.getProgress());
                requestSeek(positionMs);
            }
        });

        LinearLayout preview = Ui.column(activity);
        preview.setGravity(Gravity.CENTER);
        int width = Ui.dp(activity, landscape ? 112 : 94);
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(width, -2);
        previewParams.leftMargin = Ui.dp(activity, 8);
        root.addView(preview, previewParams);
        picture = new ImageView(activity);
        picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
        picture.setBackgroundColor(Color.rgb(223,231,216));
        picture.setContentDescription("当前讲解的 PPT，点击全屏查看");
        preview.addView(picture, new LinearLayout.LayoutParams(-1, Ui.dp(activity, landscape ? 45 : 57)));
        pictureLabel = Ui.text(activity, "按录音时间匹配 PPT", 10, Ui.MUTED);
        pictureLabel.setGravity(Gravity.CENTER);
        pictureLabel.setMaxLines(2);
        pictureLabel.setEllipsize(TextUtils.TruncateAt.END);
        preview.addView(pictureLabel);
        View.OnClickListener open = view -> {
            if (shownSlideId != null && store.get("slides", shownSlideId) != null) PhotoViewerActivity.open(activity, shownSlideId);
        };
        picture.setOnClickListener(open);
        pictureLabel.setOnClickListener(open);
        render();
    }

    private Button compactButton(String label, Runnable action) {
        Button button = Ui.button(activity, label, false, action);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(Ui.dp(activity, 3), 0, Ui.dp(activity, 3), 0);
        button.setTextSize(12);
        return button;
    }

    public View getView() { return root; }

    /** Same context refreshes edited photo associations without resetting playback. */
    public void setContext(String meeting, String talk) {
        if (disposed) return;
        String nextMeeting = meeting == null ? "" : meeting, nextTalk = talk == null ? "" : talk;
        if (!Objects.equals(meetingId, nextMeeting) || !Objects.equals(talkId, nextTalk)) {
            closePlayer(false);
            recordingId = null;
            enhanced = false;
            positionMs = durationMs = 0;
            message = "选择录音，或点 PPT 的“回听”";
            clearPicture();
        }
        meetingId = nextMeeting;
        talkId = nextTalk;
        timelineSlides = store.all("slides");
        render();
    }

    /** Explicit positioning; callers choose any desired pre-roll. */
    public void play(String id, long offsetMs, boolean useEnhanced) {
        open(id, Math.max(0, offsetMs), useEnhanced, true);
    }

    /** Original/enhanced share the same timeline and retain its current position. */
    public void playPreservingPosition(String id, boolean useEnhanced) {
        readPosition();
        long offset = Objects.equals(recordingId, id) ? positionMs : 0;
        open(id, offset, useEnhanced, true);
    }

    private void open(String id, long offset, boolean useEnhanced, boolean shouldPlay) {
        if (disposed) return;
        if (RecordingService.snapshot().active) { toast("请先结束录音，再回听，避免回放声音被录入"); return; }
        JSONObject recording = store.get("recordings", id);
        if (recording == null || !Objects.equals(meetingId, recording.optString("meetingId"))
                || !Objects.equals(talkId, recording.optString("talkId"))) {
            fail("录音不属于当前演讲，或已被删除");
            return;
        }
        String status = recording.optString("status");
        if (!("complete".equals(status) || "interrupted".equals(status))) {
            fail("请先结束并保存录音");
            return;
        }
        if (Objects.equals(id, recordingId) && useEnhanced == enhanced && player != null) {
            playWhenReady = shouldPlay && resumed;
            requestSeek(offset);
            return;
        }
        closePlayer(false);
        recordingId = id;
        enhanced = useEnhanced;
        positionMs = Math.max(0, offset);
        durationMs = Math.max(0, recording.optLong("durationMs"));
        if (durationMs > 0) positionMs = Math.min(positionMs, durationMs);
        playWhenReady = shouldPlay && resumed;
        timelineSlides = store.all("slides");
        message = "正在准备录音…";
        try {
            File file = enhanced ? store.enhancedAudioFile(id) : store.audioFile(id);
            if (!file.isFile() || file.length() <= 0) throw new IOException("录音没有可播放的内容");
            MediaPlayer current = new MediaPlayer();
            player = current;
            preparing = true;
            current.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            current.setDataSource(file.getAbsolutePath());
            current.setOnPreparedListener(value -> {
                if (player != current || disposed) return;
                try {
                    preparing = false;
                    ready = true;
                    durationMs = Math.max(0, current.getDuration());
                    if (durationMs == 0) { fail("录音没有可播放的时长，请确认录音文件完整"); return; }
                    positionMs = Math.min(positionMs, durationMs);
                    message = "已暂停";
                    requestSeek(positionMs);
                } catch (RuntimeException failure) { fail("无法读取录音时长，请尝试原录音"); }
            });
            current.setOnSeekCompleteListener(value -> {
                if (player != current || !ready || !seeking || disposed) return;
                seeking = false;
                if (queuedSeekMs >= 0) {
                    long next = queuedSeekMs;
                    queuedSeekMs = -1;
                    issueSeek(next);
                    return;
                }
                positionMs = requestedSeekMs;
                requestedSeekMs = -1;
                if (playWhenReady) startReady(); else { message = "已暂停"; render(); }
            });
            current.setOnCompletionListener(value -> {
                if (player != current || !ready || seeking || dragging || !playWhenReady || disposed) return;
                // A completion queued before a recent seek must not overwrite it.
                try { if ((long) current.getCurrentPosition() + 250 < durationMs) return; }
                catch (RuntimeException failure) { fail("播放失败，请重新选择录音"); return; }
                positionMs = durationMs;
                playWhenReady = false;
                message = "播放结束 · 可重新播放";
                abandonFocus();
                main.removeCallbacks(ticker);
                render();
            });
            current.setOnErrorListener((value, what, extra) -> {
                if (player == current && !disposed) fail("当前设备无法播放这段音频，请尝试原录音");
                return true;
            });
            current.prepareAsync();
            scheduleTicker();
        } catch (Exception error) { fail("无法打开录音，请确认录音文件完整"); }
        render();
    }

    public void toggle() {
        if (disposed || recordingId == null) return;
        if (playWhenReady) { pausePlayback("已暂停"); return; }
        if (RecordingService.snapshot().active) { toast("请先结束录音，再回听"); return; }
        if (player == null) {
            long start = durationMs > 0 && positionMs >= durationMs ? 0 : positionMs;
            open(recordingId, start, enhanced, true);
            return;
        }
        playWhenReady = resumed;
        if (ready && !seeking) {
            if (durationMs > 0 && positionMs >= durationMs) requestSeek(0);
            else startReady();
        }
        scheduleTicker();
        render();
    }

    private void startReady() {
        if (player == null || !ready || seeking || !playWhenReady || !resumed || disposed) return;
        if (RecordingService.snapshot().active) { pausePlayback("正在录音 · 回放已暂停"); return; }
        if (!focusHeld && audioManager != null) {
            focusHeld = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (!focusHeld) { playWhenReady = false; message = "其他应用正在使用音频 · 点播放重试"; render(); return; }
        }
        try { player.start(); message = "正在播放"; scheduleTicker(); render(); }
        catch (RuntimeException failure) { fail("播放失败，请重新选择录音"); }
    }

    private void pausePlayback(String reason) {
        if (disposed) return;
        readPosition();
        playWhenReady = false;
        if (player != null && ready) try { if (player.isPlaying()) player.pause(); } catch (RuntimeException ignored) { }
        abandonFocus();
        message = reason;
        main.removeCallbacks(ticker);
        render();
    }

    private void requestSeek(long offset) {
        if (disposed || recordingId == null) return;
        positionMs = Math.min(Math.max(0, offset), Math.max(0, durationMs));
        if (player == null || !ready) { render(); return; }
        if (seeking) queuedSeekMs = positionMs;
        else issueSeek(positionMs);
        scheduleTicker();
        render();
    }

    /** Keep only one seek outstanding so callback order cannot use an old target. */
    private void issueSeek(long offset) {
        if (player == null || !ready) return;
        try {
            if (player.isPlaying()) player.pause();
            requestedSeekMs = Math.min(Math.max(0, offset), durationMs);
            positionMs = requestedSeekMs;
            seeking = true;
            player.seekTo(requestedSeekMs, MediaPlayer.SEEK_CLOSEST);
        } catch (RuntimeException failure) { fail("无法定位这段录音，请重新选择录音"); }
    }

    /** A reusable stop: release decoder and return this recording to its start. */
    public void stop() {
        if (disposed) return;
        closePlayer(false);
        positionMs = 0;
        message = recordingId == null ? "选择录音，或点 PPT 的“回听”" : "已停止";
        render();
    }

    public void onResume() {
        if (disposed) return;
        resumed = true;
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else activity.registerReceiver(noisyReceiver, filter);
            receiverRegistered = true;
        }
        timelineSlides = store.all("slides");
        render();
    }

    /** Leave the microphone service alone; only this Activity's playback stops. */
    public void onPause() {
        if (disposed) return;
        readPosition();
        resumed = false;
        closePlayer(true);
        if (recordingId != null) message = "已暂停 · 点播放继续";
        unregisterReceiver();
        render();
    }

    public void saveState(Bundle out, String prefix) {
        readPosition();
        out.putString(prefix + ".meeting", meetingId);
        out.putString(prefix + ".talk", talkId);
        out.putString(prefix + ".recording", recordingId);
        out.putBoolean(prefix + ".enhanced", enhanced);
        out.putLong(prefix + ".position", positionMs);
        out.putLong(prefix + ".duration", durationMs);
    }

    /** Rotation/process restoration is paused until the user presses Play. */
    public void restoreState(Bundle saved, String prefix) {
        if (saved == null || disposed) return;
        String savedMeeting = saved.getString(prefix + ".meeting", ""), savedTalk = saved.getString(prefix + ".talk", "");
        if (!Objects.equals(meetingId, savedMeeting) || !Objects.equals(talkId, savedTalk)) return;
        String id = saved.getString(prefix + ".recording");
        JSONObject recording = store.get("recordings", id);
        if (recording == null || !Objects.equals(meetingId, recording.optString("meetingId"))
                || !Objects.equals(talkId, recording.optString("talkId"))) return;
        closePlayer(false);
        recordingId = id;
        enhanced = saved.getBoolean(prefix + ".enhanced", false) && store.enhancedAudioFile(id).isFile();
        durationMs = Math.max(0, recording.optLong("durationMs", saved.getLong(prefix + ".duration", 0)));
        positionMs = Math.min(Math.max(0, saved.getLong(prefix + ".position", 0)), durationMs);
        message = "已暂停 · 点播放继续";
        render();
    }

    /** Final Activity disposal; not intended for later reuse. */
    public void release() {
        if (disposed) return;
        closePlayer(false);
        disposed = true;
        resumed = false;
        unregisterReceiver();
        clearPicture();
        images.shutdownNow();
    }

    private void unregisterReceiver() {
        if (receiverRegistered) try { activity.unregisterReceiver(noisyReceiver); } catch (RuntimeException ignored) { }
        receiverRegistered = false;
    }

    private void closePlayer(boolean keepPosition) {
        if (keepPosition) readPosition();
        main.removeCallbacks(ticker);
        MediaPlayer old = player;
        player = null;
        ready = preparing = seeking = dragging = playWhenReady = false;
        requestedSeekMs = queuedSeekMs = -1;
        if (old != null) {
            old.setOnPreparedListener(null);
            old.setOnSeekCompleteListener(null);
            old.setOnCompletionListener(null);
            old.setOnErrorListener(null);
            try { old.release(); } catch (RuntimeException ignored) { }
        }
        abandonFocus();
    }

    private void abandonFocus() {
        if (focusHeld && audioManager != null) audioManager.abandonAudioFocusRequest(focusRequest);
        focusHeld = false;
    }

    private void readPosition() {
        if (player != null && ready && !seeking && !dragging) {
            try { positionMs = Math.min(durationMs, Math.max(0, player.getCurrentPosition())); }
            catch (RuntimeException ignored) { }
        }
    }

    private void fail(String reason) {
        closePlayer(true);
        message = reason;
        render();
        toast(reason);
    }

    private void scheduleTicker() {
        main.removeCallbacks(ticker);
        if (resumed && player != null && !disposed) main.postDelayed(ticker, 200);
    }

    private long fromProgress(int progress) { return Math.round(durationMs * (progress / (double) PROGRESS_MAX)); }
    private void render() {
        if (disposed) return;
        String source = recordingId == null ? "" : enhanced ? "增强音频 · " : "原录音 · ";
        title.setText(source + message);
        time.setText(Ui.clock(positionMs) + " / " + Ui.clock(durationMs));
        toggleButton.setEnabled(recordingId != null);
        toggleButton.setText(playWhenReady ? "暂停" : "播放");
        stopButton.setEnabled(recordingId != null);
        seekBar.setEnabled(recordingId != null && durationMs > 0);
        if (!dragging) seekBar.setProgress(durationMs > 0 ? (int) Math.round(Math.min(1, positionMs / (double) durationMs) * PROGRESS_MAX) : 0);
        previewTimeline();
    }

    private void previewTimeline() {
        SlidePlaybackTimeline.Result match = recordingId == null ? null
                : SlidePlaybackTimeline.find(timelineSlides, meetingId, talkId, recordingId, positionMs);
        if (match == null) {
            if (shownImageKey != null || shownSlideId != null) clearPicture();
            pictureLabel.setText(recordingId == null ? "按录音时间匹配 PPT" : "此时段暂无\n已关联 PPT");
            picture.setEnabled(false);
            return;
        }
        JSONObject slide = match.slide;
        String id = slide.optString("id");
        JSONObject crop = slide.optJSONObject("pptCrop");
        File processed = store.processedPhotoFile(id);
        boolean cropped = crop != null && processed.isFile();
        File file = cropped ? processed : store.photoFile(id);
        int rotation = slide.optInt("rotation", 0) - (cropped ? crop.optInt("baseRotation", 0) : 0);
        String key = id + ":" + file.getAbsolutePath() + ":" + file.lastModified() + ":" + rotation;
        shownSlideId = id;
        picture.setEnabled(true);
        pictureLabel.setText("第 " + match.pageNumber + " / " + match.totalPages + " 页 · " + Ui.clock(match.offsetMs) + "\n点击放大");
        if (Objects.equals(shownImageKey, key)) return;
        shownImageKey = key;
        long generation = ++pictureGeneration;
        swapBitmap(null);
        final int decodeRotation = rotation;
        if (!images.isShutdown()) images.execute(() -> {
            // Fast scrubbing may enqueue many pages; skip obsolete work before decoding.
            if (generation != pictureGeneration) return;
            Bitmap bitmap;
            try { bitmap = Ui.bitmap(file, 280, decodeRotation); }
            catch (RuntimeException | OutOfMemoryError failure) { bitmap = null; }
            final Bitmap decoded = bitmap;
            main.post(() -> {
                if (disposed || generation != pictureGeneration || !Objects.equals(key, shownImageKey)) {
                    if (decoded != null) decoded.recycle();
                    return;
                }
                swapBitmap(decoded);
                if (decoded == null) pictureLabel.setText("图片无法读取\n点击查看原图");
            });
        });
    }

    private void clearPicture() {
        pictureGeneration++;
        shownSlideId = shownImageKey = null;
        swapBitmap(null);
    }

    private void swapBitmap(Bitmap bitmap) {
        Bitmap old = shownBitmap;
        shownBitmap = bitmap;
        picture.setImageBitmap(bitmap);
        if (old != null && old != bitmap && !old.isRecycled()) old.recycle();
    }

    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_SHORT).show(); }
}
