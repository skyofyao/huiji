package com.skyofyao.huiji;

/** Bounded defaults for short conference clips; independent of Android for regression checks. */
final class VideoCaptureConfig {
    static final int MAX_DURATION_MS = 10 * 60 * 1000;
    static final long MAX_BYTES = 512L * 1024 * 1024;
    static final int FRAME_RATE = 30;
    private VideoCaptureConfig() {}

    static int chooseSize(int[] widths, int[] heights) {
        if (widths == null || heights == null || widths.length != heights.length || widths.length == 0)
            throw new IllegalArgumentException("没有可用录像尺寸");
        int best = -1;
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < widths.length; i++) {
            int w = widths[i], h = heights[i];
            if (w <= 0 || h <= 0 || (w & 1) != 0 || (h & 1) != 0) continue;
            long pixels = (long) w * h;
            // Prefer 16:9 720p, then another <=720p mode; avoid high resolution fallback.
            long aspect = Math.abs((long) w * 9 - (long) h * 16);
            long score = (pixels > 1280L * 720 ? 1000000000000L : 0)
                    + aspect * 100000L + Math.abs(pixels - 1280L * 720);
            if (score < bestScore) { best = i; bestScore = score; }
        }
        if (best < 0) throw new IllegalArgumentException("此相机没有可用录像尺寸");
        return best;
    }

    static int bitrate(int width, int height) {
        return (int) Math.max(1000000L, Math.min(6000000L, (long) width * height * 4));
    }
}
