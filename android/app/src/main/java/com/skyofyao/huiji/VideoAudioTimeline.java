package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Pure Java mapping from a continuous video clock to the WAV's pause-free PCM frames. */
public final class VideoAudioTimeline {
    public static final int SAMPLE_RATE = 16000;
    public static final long FRAME_NS = 62500L;
    public static final long MAX_DURATION_US = 6L * 3600 * 1000000;
    private static final long MAX_WAV_FRAMES = (0xffffffffL - 36) / 2;
    private VideoAudioTimeline() { }

    public static final class Span {
        public final long outputStartFrame, outputEndFrame, sourceStartFrame;
        Span(long start, long end, long source) {
            outputStartFrame = start; outputEndFrame = end; sourceStartFrame = source;
        }
    }

    public static final class Plan {
        public final long totalFrames, realFrames;
        public final boolean hasGaps, estimated;
        public final List<Span> spans;
        Plan(long total, long real, boolean estimated, List<Span> spans) {
            totalFrames = total; realFrames = real; hasGaps = real < total;
            this.estimated = estimated; this.spans = Collections.unmodifiableList(spans);
        }

        /** Writes only the requested PCM window; absent/unwritten samples are explicit zeroes. */
        public void readPcm(RandomAccessFile wav, long outputFrame, byte[] target,
                            int offset, int frameCount) throws IOException {
            if (wav == null || target == null || outputFrame < 0 || frameCount < 0
                    || outputFrame > totalFrames - frameCount || offset < 0 || offset > target.length
                    || frameCount > (target.length - offset) / 2)
                throw new IOException("视频配音读取范围无效");
            Arrays.fill(target, offset, offset + frameCount * 2, (byte) 0);
            long end = outputFrame + frameCount;
            int lo = 0, hi = spans.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (spans.get(mid).outputEndFrame <= outputFrame) lo = mid + 1;
                else hi = mid;
            }
            for (int i = lo; i < spans.size(); i++) {
                Span span = spans.get(i);
                if (span.outputStartFrame >= end) break;
                long from = Math.max(outputFrame, span.outputStartFrame);
                long until = Math.min(end, span.outputEndFrame);
                long source = span.sourceStartFrame + from - span.outputStartFrame;
                wav.seek(44 + source * 2);
                wav.readFully(target, offset + (int) (from - outputFrame) * 2, (int) (until - from) * 2);
            }
        }
    }

    /** durationUs comes from the finalized MP4 track, not an Activity stopwatch. */
    public static Plan build(JSONObject timing, long videoStartBootTimeNs, long durationUs,
                             long availableFrames) throws IOException {
        if (timing == null || videoStartBootTimeNs <= 0 || durationUs <= 0
                || durationUs > MAX_DURATION_US || availableFrames < 0)
            throw new IOException("视频或录音时间依据无效");
        if (videoStartBootTimeNs > Long.MAX_VALUE - durationUs * 1000)
            throw new IOException("视频时钟超出范围");
        if (timing.optInt("sampleRate", SAMPLE_RATE) != SAMPLE_RATE
                || timing.optInt("channels", 1) != 1 || timing.optInt("bitsPerSample", 16) != 16)
            throw new IOException("视频配音仅支持会记的 16 kHz 单声道 PCM 录音");
        long total = (durationUs * SAMPLE_RATE + 999999) / 1000000;
        long recorded = number(timing, "frames", false);
        long limit = Math.min(Math.min(availableFrames, recorded), MAX_WAV_FRAMES);
        JSONArray values = timing.optJSONArray("segments");
        if (values == null || values.length() > 20000) throw new IOException("缺少有效录音分段依据");
        List<Span> spans = new ArrayList<>();
        long previousTime = -1, previousSourceEnd = 0, previousOutputEnd = 0, real = 0;
        boolean estimated = false;
        for (int i = 0; i < values.length(); i++) {
            JSONObject segment = values.optJSONObject(i);
            if (segment == null) throw new IOException("录音分段无效");
            long base = number(segment, "baseFrame", false), frames = number(segment, "frames", false);
            long start = number(segment, "startBootTimeNs", false), end = number(segment, "endBootTimeNs", true);
            long anchorFrame = number(segment, "anchorFrame", false), anchor = number(segment, "anchorBootTimeNs", false);
            if (base > MAX_WAV_FRAMES || frames > MAX_WAV_FRAMES - base || anchorFrame > MAX_WAV_FRAMES
                    || start <= 0 || anchor <= 0 || start < previousTime || base != previousSourceEnd
                    || (end >= 0 && end < start) || (end < 0 && i != values.length() - 1))
                throw new IOException("录音分段顺序或范围无效");
            long origin = anchor - anchorFrame * FRAME_NS;
            if (origin < 0 || Math.abs(origin - start) > 5000000000L
                    || origin > Long.MAX_VALUE - frames * FRAME_NS)
                throw new IOException("录音硬件时间戳偏差过大");
            long present = Math.max(0, Math.min(frames, limit - base));
            long sampleEnd = origin + present * FRAME_NS;
            long usableStart = Math.max(start, origin);
            long usableEnd = end < 0 ? sampleEnd : Math.min(end, sampleEnd);
            long from = Math.max(0, ceilDiv(usableStart - videoStartBootTimeNs, FRAME_NS));
            long until = Math.min(total, ceilDiv(usableEnd - videoStartBootTimeNs, FRAME_NS));
            if (from < until && present > 0) {
                long source = base + Math.floorDiv(videoStartBootTimeNs + from * FRAME_NS - origin, FRAME_NS);
                if (from < previousOutputEnd || source < base || source + until - from > base + present)
                    throw new IOException("录音分段映射存在重叠或越界");
                spans.add(new Span(from, until, source));
                real += until - from; previousOutputEnd = until;
                estimated |= !"audio_hardware_boottime".equals(segment.optString("timestampSource"));
            }
            previousSourceEnd = base + frames;
            previousTime = end < 0 ? Long.MAX_VALUE : end;
        }
        return new Plan(total, real, estimated, spans);
    }

    private static long ceilDiv(long value, long divisor) { return -Math.floorDiv(-value, divisor); }
    private static long number(JSONObject value, String key, boolean nullable) throws IOException {
        Object item = value.opt(key);
        if (item == null || item == JSONObject.NULL) {
            if (nullable) return -1;
            throw new IOException("缺少录音时间字段 " + key);
        }
        try {
            long result;
            if (item instanceof String && ((String) item).matches("[0-9]{1,19}")) result = Long.parseLong((String) item);
            else if (item instanceof Number) {
                double d = ((Number) item).doubleValue();
                result = ((Number) item).longValue();
                if (!Double.isFinite(d) || d != result) throw new NumberFormatException();
            } else throw new NumberFormatException();
            if (result < 0) throw new NumberFormatException();
            return result;
        } catch (NumberFormatException error) { throw new IOException("录音时间字段无效 " + key, error); }
    }
}
