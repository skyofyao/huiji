package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;

/** JVM checks use real PCM files and adversarial pause/write boundaries, without Android mocks. */
public final class VideoAudioTimelineTest {
    private static final long START = 10000000000L;
    private static int checks;
    private static JSONObject segment(long base, long frames, long start, Long end,
                                      long anchorFrame, long anchor, String source) throws Exception {
        return new JSONObject().put("baseFrame", base).put("frames", frames)
                .put("startBootTimeNs", Long.toString(start))
                .put("endBootTimeNs", end == null ? JSONObject.NULL : Long.toString(end))
                .put("anchorFrame", anchorFrame).put("anchorBootTimeNs", Long.toString(anchor))
                .put("timestampSource", source);
    }
    private static JSONObject timing(long frames, JSONObject... segments) throws Exception {
        JSONArray values = new JSONArray(); for (JSONObject s : segments) values.put(s);
        return new JSONObject().put("frames", frames).put("sampleRate", 16000).put("channels", 1)
                .put("bitsPerSample", 16).put("segments", values);
    }
    private static JSONObject second(long base, long start) throws Exception {
        return segment(base, 16000, start, start + 1000000000L, 8000,
                start + 500000000L, "audio_hardware_boottime");
    }
    private static void eq(long actual, long expected, String label) {
        checks++; if (actual != expected) throw new AssertionError(label + ": " + actual + " != " + expected);
    }
    private static void yes(boolean actual, String label) {
        checks++; if (!actual) throw new AssertionError(label);
    }
    private interface Checked { void run() throws Exception; }
    private static void bad(Checked action, String label) throws Exception {
        checks++; try { action.run(); } catch (IOException expected) { return; }
        throw new AssertionError(label);
    }
    public static void main(String[] args) throws Exception {
        JSONObject continuous = timing(16000, second(0, START));
        VideoAudioTimeline.Plan full = VideoAudioTimeline.build(continuous, START, 1000000, 16000);
        eq(full.totalFrames, 16000, "MP4 duration determines sample count");
        eq(full.realFrames, 16000, "full actual PCM coverage");
        yes(!full.hasGaps && !full.estimated, "hardware continuous recording is covered");
        eq(full.spans.get(0).sourceStartFrame, 0, "source origin");

        VideoAudioTimeline.Plan inside = VideoAudioTimeline.build(continuous, START + 250000000L, 500000, 16000);
        eq(inside.realFrames, 8000, "clip begins inside WAV segment");
        eq(inside.spans.get(0).sourceStartFrame, 4000, "clip starts at corresponding WAV frame");

        JSONObject pauses = timing(32000, second(0, START), second(16000, START + 3000000000L));
        VideoAudioTimeline.Plan paused = VideoAudioTimeline.build(pauses, START, 4000000, 32000);
        eq(paused.totalFrames, 64000, "video retains pause duration");
        eq(paused.realFrames, 32000, "WAV samples are not stretched across pause");
        yes(paused.hasGaps && paused.spans.size() == 2, "pause becomes two spans and explicit gap");
        eq(paused.spans.get(1).outputStartFrame, 48000, "resume lands at video three seconds");
        eq(paused.spans.get(1).sourceStartFrame, 16000, "resume uses contiguous pause-free WAV");

        VideoAudioTimeline.Plan late = VideoAudioTimeline.build(continuous, START - 1000000000L, 3000000, 16000);
        eq(late.spans.get(0).outputStartFrame, 16000, "late audio leaves leading silence");
        eq(late.spans.get(0).outputEndFrame, 32000, "ended audio leaves trailing silence");
        yes(late.hasGaps, "late/early audio reported as gaps");

        VideoAudioTimeline.Plan written = VideoAudioTimeline.build(continuous, START, 1000000, 8000);
        eq(written.realFrames, 8000, "actual WAV bytes bound stale metadata");
        yes(written.hasGaps, "not-yet-written data is a gap");
        JSONObject capped = timing(4000, second(0, START));
        eq(VideoAudioTimeline.build(capped, START, 1000000, 16000).realFrames, 4000, "timing frame checkpoint bounds physical bytes");

        JSONObject current = timing(16000, segment(0, 16000, START, null, 8000,
                START + 500000000L, "audio_hardware_boottime"));
        eq(VideoAudioTimeline.build(current, START, 2000000, 16000).realFrames, 16000, "open segment never invents future PCM");
        JSONObject delayed = timing(16000, segment(0, 16000, START, START + 2000000000L, 8000,
                START + 520000000L, "audio_hardware_boottime"));
        VideoAudioTimeline.Plan delay = VideoAudioTimeline.build(delayed, START, 1020000, 16000);
        eq(delay.spans.get(0).outputStartFrame, 320, "hardware latency puts first sample 20ms later");
        eq(delay.realFrames, 16000, "hardware latency keeps all actual samples");
        JSONObject estimated = timing(16000, segment(0, 16000, START, null, 0, START, "start_estimate"));
        yes(VideoAudioTimeline.build(estimated, START, 1000000, 16000).estimated, "estimated anchors remain distinguishable");
        eq(VideoAudioTimeline.build(continuous, START + 2000000000L, 1000000, 16000).realFrames, 0, "no overlapping audio is not invented");
        eq(VideoAudioTimeline.build(continuous, START, 63, 16000).totalFrames, 2, "sub-frame MP4 duration rounds up once");

        File fixture = File.createTempFile("huiji-video-audio", ".wav");
        try (RandomAccessFile pcm = new RandomAccessFile(fixture, "rw")) {
            pcm.setLength(44); pcm.seek(44);
            for (int i = 0; i < 32000; i++) { pcm.write(i & 255); pcm.write((i >>> 8) & 255); }
            byte[] out = new byte[16]; Arrays.fill(out, (byte) 0x7f);
            paused.readPcm(pcm, 15998, out, 2, 6);
            eq((out[2] & 255) | ((out[3] & 255) << 8), 15998, "read exact pre-pause samples");
            eq((out[4] & 255) | ((out[5] & 255) << 8), 15999, "last real pre-pause sample");
            eq(out[6], 0, "pause filled with zero"); eq(out[13], 0, "whole missing region zeroed");
            eq(out[0], 0x7f, "caller prefix unchanged"); eq(out[15], 0x7f, "caller suffix unchanged");
            paused.readPcm(pcm, 47998, out, 0, 6);
            eq(out[0], 0, "just before resume stays silent");
            eq((out[4] & 255) | ((out[5] & 255) << 8), 16000, "resume reads second source segment");
            bad(() -> paused.readPcm(pcm, 63999, out, 0, 2), "reads past video rejected");
            bad(() -> paused.readPcm(pcm, 0, out, 15, 1), "undersized output rejected");
            bad(() -> paused.readPcm(pcm, 0, out, 17, 0), "offset past empty output rejected");
            eq(pcm.length(), 64044, "PCM source is not rewritten or extended");
        } finally { if (!fixture.delete()) fixture.deleteOnExit(); }

        bad(() -> VideoAudioTimeline.build(continuous, 0, 1000000, 16000), "invalid video origin rejected");
        bad(() -> VideoAudioTimeline.build(continuous, START, VideoAudioTimeline.MAX_DURATION_US + 1, 16000), "unbounded duration rejected");
        JSONObject invalid = timing(32000, second(0, START), second(16000, START + 500000000L));
        bad(() -> VideoAudioTimeline.build(invalid, START, 2000000, 32000), "overlapping segments rejected");
        JSONObject discontinuous = timing(32000, second(0, START), second(17000, START + 3000000000L));
        bad(() -> VideoAudioTimeline.build(discontinuous, START, 4000000, 32000), "inconsistent WAV base rejected");
        JSONObject wrongFormat = new JSONObject(continuous.toString()).put("sampleRate", 48000);
        bad(() -> VideoAudioTimeline.build(wrongFormat, START, 1000000, 16000), "wrong sample rate rejected");
        JSONObject badAnchor = timing(16000, segment(0, 16000, START, null, 0, START + 6000000000L, "audio_hardware_boottime"));
        bad(() -> VideoAudioTimeline.build(badAnchor, START, 1000000, 16000), "driver clock errors rejected");
        JSONObject negative = new JSONObject(continuous.toString()).put("frames", -1);
        bad(() -> VideoAudioTimeline.build(negative, START, 1000000, 16000), "negative frame count rejected");
        JSONObject hugeClock = timing(16000, segment(0, 16000, Long.MAX_VALUE - 100, null, 0,
                Long.MAX_VALUE - 100, "audio_hardware_boottime"));
        bad(() -> VideoAudioTimeline.build(hugeClock, START, 1000000, 16000), "sample clock addition overflow rejected");
        System.out.println("VideoAudioTimeline: " + checks + " real PCM, pause, hardware-clock, bounds and invalid-input checks passed");
    }
}
