package com.skyofyao.huiji;

/** Plain JVM checks: no mock Android clock, wall clock or sleep-based duration. */
public final class AudioTimelineTest {
    private static void eq(long actual, long expected, String label) {
        if (actual != expected) throw new AssertionError(label + ": " + actual + " != " + expected);
    }
    public static void main(String[] args) {
        AudioTimeline t = new AudioTimeline();
        eq(t.offsetForCapture(1), -1, "no recording");
        long start = 10_000_000_000L;
        t.begin(start);
        t.appendFrames(32_000);
        eq(t.elapsedMs(), 2000, "sample duration");
        eq(t.offsetForCapture(start + 500_000_000L), 500, "estimated origin");
        if (!t.anchor(16_000, start + 1_020_000_000L)) throw new AssertionError("hardware anchor rejected");
        eq(t.offsetForCapture(start + 520_000_000L), 500, "hardware latency correction");
        eq(t.offsetForCapture(start + 2_200_000_000L), 2000, "clamp to acquired frames");
        if (t.anchor(100, start - 10_000_000_000L)) throw new AssertionError("backwards timestamp accepted");
        t.end(start + 2_100_000_000L);
        eq(t.offsetForCapture(start + 2_200_000_000L), -1, "paused gap");
        long resumed = start + 12_000_000_000L;
        t.begin(resumed);
        t.appendFrames(16_000);
        t.anchor(8000, resumed + 500_000_000L);
        eq(t.offsetForCapture(resumed + 500_000_000L), 2500, "resume excludes 10s pause");
        eq(t.elapsedMs(), 3000, "total exact frames");
        eq(t.offsetForCapture(start + 520_000_000L), 500, "old segment retained");
        eq(t.segments().size(), 2, "segments exported");
        t.end(resumed + 1_000_000_000L);
        eq(t.offsetForCapture(resumed + 2_000_000_000L), -1, "capture after stop");
        System.out.println("AudioTimeline: all frame, timestamp, pause and resume checks passed");
    }
}
