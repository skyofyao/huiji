package com.skyofyao.huiji;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps BOOTTIME nanoseconds (elapsedRealtimeNanos / Camera2 REALTIME) to WAV frames.
 * Pauses are represented by gaps between segments, never by invented silent frames.
 * This class has no Android dependency so its timing arithmetic can be tested on a JVM.
 */
public final class AudioTimeline {
    public static final int SAMPLE_RATE = 16000;
    private final List<Segment> segments = new ArrayList<>();
    private Segment current;
    private long totalFrames;

    private static final class Segment {
        long baseFrame;
        long startNs;
        long endNs = Long.MAX_VALUE;
        long frames;
        long anchorFrame;
        long anchorNs;
        boolean hardwareTimestamp;
        final List<Map<String, Object>> wallClockAnchors = new ArrayList<>();
        boolean clockDiscontinuity;
    }

    public synchronized void begin(long bootTimeNs) {
        if (current != null) throw new IllegalStateException("Audio segment already open");
        Segment s = new Segment();
        s.baseFrame = totalFrames;
        s.startNs = bootTimeNs;
        s.anchorNs = bootTimeNs;
        segments.add(s);
        current = s;
    }

    public synchronized void begin(long bootTimeNs, long epochMs) {
        begin(bootTimeNs);
        sampleClock(bootTimeNs, epochMs);
    }

    /** Persist paired UTC/BOOTTIME observations, never the current phone timezone. */
    public synchronized void sampleClock(long bootTimeNs, long epochMs) {
        if (current == null || bootTimeNs < current.startNs || epochMs <= 0) return;
        List<Map<String, Object>> anchors = current.wallClockAnchors;
        if (anchors.isEmpty() && segments.size() > 1) {
            List<Map<String, Object>> earlier = segments.get(segments.size() - 2).wallClockAnchors;
            if (!earlier.isEmpty()) {
                Map<String, Object> previous = earlier.get(earlier.size() - 1);
                long oldBoot = (Long) previous.get("bootTimeNs"), oldEpoch = (Long) previous.get("epochMs");
                if (bootTimeNs <= oldBoot || Math.abs(epochMs - oldEpoch - (bootTimeNs - oldBoot) / 1_000_000.0) > 1000)
                    current.clockDiscontinuity = true;
            }
        }
        if (!anchors.isEmpty()) {
            Map<String, Object> previous = anchors.get(anchors.size() - 1);
            long oldBoot = (Long) previous.get("bootTimeNs");
            long oldEpoch = (Long) previous.get("epochMs");
            if (bootTimeNs <= oldBoot) return;
            double driftMs = epochMs - oldEpoch - (bootTimeNs - oldBoot) / 1_000_000.0;
            if (Math.abs(driftMs) > 1000) current.clockDiscontinuity = true;
            // Keep sufficient observations to detect clock changes, without writing every UI tick.
            if (bootTimeNs - oldBoot < 1_000_000_000L && Math.abs(driftMs) <= 1000) return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bootTimeNs", bootTimeNs); m.put("epochMs", epochMs);
        m.put("frame", totalFrames);
        anchors.add(m);
    }

    /** Call only after the exact PCM bytes have been written successfully. */
    public synchronized void appendFrames(long frames) {
        if (current == null || frames < 0) throw new IllegalStateException("No open audio segment");
        current.frames += frames;
        totalFrames += frames;
    }

    /** AudioRecord.getTimestamp(TIMEBASE_BOOTTIME), with frame count reset per start. */
    public synchronized boolean anchor(long localFrame, long bootTimeNs) {
        if (current == null || localFrame < 0 || bootTimeNs <= 0) return false;
        Segment s = current;
        if (s.hardwareTimestamp && (localFrame < s.anchorFrame || bootTimeNs < s.anchorNs)) return false;
        double originNs = bootTimeNs - localFrame * (1_000_000_000.0 / SAMPLE_RATE);
        // Broken driver timestamps must not move a photograph into another session.
        if (Math.abs(originNs - s.startNs) > 5_000_000_000.0) return false;
        s.anchorFrame = localFrame;
        s.anchorNs = bootTimeNs;
        s.hardwareTimestamp = true;
        return true;
    }

    public synchronized void end(long bootTimeNs) {
        if (current == null) return;
        current.endNs = Math.max(current.startNs, bootTimeNs);
        current = null;
    }

    public synchronized void end(long bootTimeNs, long epochMs) {
        sampleClock(bootTimeNs, epochMs);
        end(bootTimeNs);
    }

    public synchronized long totalFrames() { return totalFrames; }
    public synchronized long elapsedMs() { return framesToMs(totalFrames); }

    /** Returns -1 for a photo taken before recording or in a paused/interrupted gap. */
    public synchronized long offsetForCapture(long bootTimeNs) {
        for (int i = segments.size() - 1; i >= 0; i--) {
            Segment s = segments.get(i);
            if (bootTimeNs < s.startNs || bootTimeNs > s.endNs) continue;
            long localFrame = Math.round(s.anchorFrame
                    + (bootTimeNs - s.anchorNs) * (SAMPLE_RATE / 1_000_000_000.0));
            // A current photo can be a few milliseconds ahead of the last disk write.
            localFrame = Math.max(0, Math.min(s.frames, localFrame));
            return framesToMs(s.baseFrame + localFrame);
        }
        return -1;
    }

    public synchronized boolean hasHardwareTimestamp() {
        return current != null && current.hardwareTimestamp;
    }

    public synchronized List<Map<String, Object>> segments() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Segment s : segments) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("baseFrame", s.baseFrame);
            m.put("startBootTimeNs", s.startNs);
            m.put("endBootTimeNs", s.endNs == Long.MAX_VALUE ? null : s.endNs);
            m.put("frames", s.frames);
            m.put("anchorFrame", s.anchorFrame);
            m.put("anchorBootTimeNs", s.anchorNs);
            m.put("timestampSource", s.hardwareTimestamp ? "audio_hardware_boottime" : "start_estimate");
            m.put("wallClockAnchors", new ArrayList<>(s.wallClockAnchors));
            m.put("clockDiscontinuity", s.clockDiscontinuity);
            result.add(m);
        }
        return result;
    }

    public static long framesToMs(long frames) { return frames * 1000L / SAMPLE_RATE; }
}
