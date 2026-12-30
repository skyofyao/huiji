package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Reconstructs UTC -> BOOTTIME -> acquired PCM frames using persisted evidence only. */
public final class RecordingTimeMatcher {
    public static final class Result {
        public final boolean matched;
        public final String recordingId, reason, warning;
        public final long audioOffsetMs, precisionMs;
        private Result(boolean matched, String id, long offset, long precision, String reason, String warning) {
            this.matched = matched; this.recordingId = id; this.audioOffsetMs = offset;
            this.precisionMs = precision; this.reason = reason; this.warning = warning;
        }
        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            try { j.put("matched", matched).put("recordingId", matched ? recordingId : JSONObject.NULL)
                    .put("audioOffsetMs", matched ? audioOffsetMs : JSONObject.NULL)
                    .put("precisionMs", precisionMs).put("reason", reason).put("warning", warning); }
            catch (Exception ignored) { }
            return j;
        }
    }
    private static final class Candidate {
        String id;
        long offset;
        boolean estimate;
    }

    /** Callers must supply only the selected report's recordings. Mixed reports are rejected. */
    public static Result match(PhotoTimeReader.Result photo, JSONArray recordings) {
        Set<String> talks = new HashSet<>();
        for (int i = 0; i < recordings.length(); i++) {
            JSONObject r = recordings.optJSONObject(i);
            if (r != null && !r.optString("talkId").isEmpty()) talks.add(r.optString("talkId"));
        }
        if (talks.size() > 1) return failure("mixed_talks", "请选择当前报告后再匹配照片");
        return match(photo, recordings, talks.isEmpty() ? null : talks.iterator().next());
    }

    /** Safe overload filters by the current report even if the caller has all recordings. */
    public static Result match(PhotoTimeReader.Result photo, JSONArray recordings, String selectedTalkId) {
        if (photo == null || photo.captureEpochMs < 0)
            return failure(photo == null ? "missing_capture_metadata" : photo.reason,
                    photo == null ? "照片缺少可验证的拍摄时间，请手动关联" : photo.warning);
        if (!"high".equals(photo.confidence)) return failure(photo.reason, photo.warning);
        if (photo.precisionMs <= 0 || photo.precisionMs > 1000)
            return failure("unsupported_time_precision", "照片时间精度不足，请手动关联");
        double lowMs = photo.captureEpochMs, highMs = lowMs + photo.precisionMs;
        List<Candidate> candidates = new ArrayList<>();
        boolean missing = false, clockChanged = false, boundary = false, envelope = false, outOfFrames = false, noAudio = false;
        int eligible = 0;
        for (int rIndex = 0; rIndex < recordings.length(); rIndex++) {
            JSONObject recording = recordings.optJSONObject(rIndex);
            if (recording == null || selectedTalkId != null && !selectedTalkId.equals(recording.optString("talkId"))) continue;
            eligible++;
            JSONArray segments = recording.optJSONArray("segments");
            int rate = recording.optInt("sampleRate", AudioTimeline.SAMPLE_RATE);
            long totalFrames = recording.optLong("frames", -1), durationMs = recording.optLong("durationMs", -1);
            if (recording.optInt("chunkCount", 0) <= 0 || totalFrames <= 0 || durationMs <= 0) {
                noAudio = true; continue;
            }
            if (recording.optString("id").isEmpty()) { missing = true; continue; }
            if (rate <= 0 || segments == null || segments.length() == 0 || recording.optInt("timingVersion", 0) < 2) {
                missing = true; continue;
            }
            double envelopeLow = Double.POSITIVE_INFINITY, envelopeHigh = Double.NEGATIVE_INFINITY;
            long recordingClockBoot = -1, recordingClockEpoch = -1;
            for (int index = 0; index < segments.length(); index++) {
                JSONObject segment = segments.optJSONObject(index);
                if (segment == null) continue;
                JSONArray anchors = segment.optJSONArray("wallClockAnchors");
                if (anchors == null || anchors.length() == 0) { missing = true; continue; }
                JSONObject first = anchors.optJSONObject(0);
                if (first == null) { missing = true; continue; }
                long boot0 = first.optLong("bootTimeNs", -1), epoch0 = first.optLong("epochMs", -1);
                long startNs = segment.optLong("startBootTimeNs", -1);
                long frameCount = segment.optLong("frames", -1), baseFrame = segment.optLong("baseFrame", -1);
                long anchorFrame = segment.optLong("anchorFrame", -1), anchorNs = segment.optLong("anchorBootTimeNs", -1);
                if (boot0 <= 0 || epoch0 <= 0 || startNs <= 0 || frameCount < 0 || baseFrame < 0 || anchorFrame < 0 || anchorNs <= 0) {
                    missing = true; continue;
                }
                // The WAV's recovered top-level extent may be shorter than stale segment
                // metadata after a failed/partial write. Never seek beyond actual audio.
                frameCount = Math.min(frameCount, Math.max(0, totalFrames - baseFrame));
                long durationFrames = (long) Math.max(0, durationMs * (rate / 1000.0) - baseFrame);
                frameCount = Math.min(frameCount, durationFrames);
                boolean discontinuity = segment.optBoolean("clockDiscontinuity", false);
                if (recordingClockBoot < 0) { recordingClockBoot = boot0; recordingClockEpoch = epoch0; }
                else if (boot0 <= recordingClockBoot || Math.abs(epoch0 - recordingClockEpoch
                        - (boot0 - recordingClockBoot) / 1_000_000.0) > 1000) discontinuity = true;
                long lastBoot = boot0;
                double observedMin = epoch0, observedMax = epoch0;
                for (int a = 1; a < anchors.length(); a++) {
                    JSONObject item = anchors.optJSONObject(a);
                    if (item == null) { discontinuity = true; continue; }
                    long boot = item.optLong("bootTimeNs", -1), epoch = item.optLong("epochMs", -1);
                    if (boot <= lastBoot || epoch <= 0 || Math.abs(epoch - epoch0 - (boot - boot0) / 1_000_000.0) > 1000)
                        discontinuity = true;
                    lastBoot = Math.max(lastBoot, boot);
                    observedMin = Math.min(observedMin, epoch); observedMax = Math.max(observedMax, epoch);
                }
                // Persisted frame extent is the authority. An open checkpoint never licenses
                // extrapolating into future audio or into data not present in the snapshot.
                double originNs = anchorNs - anchorFrame * (1_000_000_000.0 / rate);
                if (Math.abs(originNs - startNs) > 5_000_000_000.0) { missing = true; continue; }
                double audioLowNs = Math.max(startNs, originNs);
                double audioHighNs = originNs + frameCount * (1_000_000_000.0 / rate);
                long endNs = segment.optLong("endBootTimeNs", -1);
                if (endNs > 0) audioHighNs = Math.min(audioHighNs, endNs);
                double segmentLowMs = epoch0 + (startNs - boot0) / 1_000_000.0;
                double segmentHighMs = epoch0 + ((endNs > 0 ? endNs : Math.max(lastBoot, (long) audioHighNs)) - boot0) / 1_000_000.0;
                envelopeLow = Math.min(envelopeLow, Math.min(segmentLowMs, observedMin));
                envelopeHigh = Math.max(envelopeHigh, Math.max(segmentHighMs, observedMax));
                if (discontinuity) {
                    double unsafeLow = Math.min(segmentLowMs, observedMin), unsafeHigh = Math.max(segmentHighMs, observedMax);
                    if (intersects(lowMs, highMs, unsafeLow, unsafeHigh + photo.precisionMs)) clockChanged = true;
                    continue;
                }
                double audioLowMs = epoch0 + (audioLowNs - boot0) / 1_000_000.0;
                double audioHighMs = epoch0 + (audioHighNs - boot0) / 1_000_000.0;
                if (audioHighMs <= audioLowMs) continue;
                if (lowMs >= audioLowMs && highMs <= audioHighMs) {
                    double middleBootNs = boot0 + ((lowMs + highMs) / 2 - epoch0) * 1_000_000.0;
                    double localFrame = anchorFrame + (middleBootNs - anchorNs) * (rate / 1_000_000_000.0);
                    if (localFrame < 0 || localFrame >= frameCount) { outOfFrames = true; continue; }
                    Candidate candidate = new Candidate(); candidate.id = recording.optString("id");
                    candidate.offset = (long) Math.floor((baseFrame + localFrame) * 1000.0 / rate);
                    candidate.estimate = !"audio_hardware_boottime".equals(segment.optString("timestampSource"));
                    candidates.add(candidate);
                } else if (intersects(lowMs, highMs, audioLowMs, audioHighMs)) boundary = true;
                else if (intersects(lowMs, highMs, segmentLowMs, segmentHighMs)) outOfFrames = true;
            }
            if (lowMs >= envelopeLow && highMs <= envelopeHigh) envelope = true;
        }
        // A discontinuous wall clock or a precision interval crossing an audio boundary must
        // never be hidden by selecting another recording that merely overlaps that instant.
        if (clockChanged) return failure("system_clock_changed", "录音期间系统时间发生跳变，请手动校准");
        if (boundary) return failure("time_precision_boundary", "照片时间精度跨过录音开始、暂停或结束边界，请手动校准");
        if (candidates.size() > 1) return failure("overlapping_recordings", "同一拍摄时间有多段录音，请手动选择");
        if (candidates.size() == 1) {
            Candidate c = candidates.get(0);
            String warning = photo.warning;
            if (c.estimate) warning = append(warning, "录音设备未提供硬件时间戳，对应位置为估计值");
            return new Result(true, c.id, c.offset, photo.precisionMs, "matched", warning);
        }
        if (eligible == 0) return failure("no_recordings", "当前报告没有录音，请手动关联");
        if (outOfFrames) return failure("outside_acquired_audio", "此时没有已写入的音频，请稍后重试或手动校准");
        if (envelope) return failure("paused_or_interrupted", "拍摄时录音处于暂停或中断期间");
        if (missing) return failure("missing_recording_clock_evidence", "此录音缺少时钟锚点，无法自动关联，请手动校准");
        if (noAudio) return failure("no_audio_data", "此录音没有可验证的已写入音频，请手动关联");
        return failure("outside_recording", "拍摄时间不在当前报告的录音范围内");
    }
    private static boolean intersects(double a, double b, double c, double d) { return a < d && b > c; }
    private static Result failure(String reason, String warning) { return new Result(false, "", -1, 0, reason, warning); }
    private static String append(String a, String b) { return a == null || a.isEmpty() ? b : a + "；" + b; }
}
