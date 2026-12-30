package com.skyofyao.huiji;

public final class VideoCaptureConfigTest {
    public static void main(String[] args) {
        check(VideoCaptureConfig.chooseSize(new int[] {1920, 640, 1280}, new int[] {1080, 480, 720}) == 2, "720p wins");
        check(VideoCaptureConfig.chooseSize(new int[] {1920, 640}, new int[] {1080, 480}) == 1, "bounded fallback before 1080p");
        check(VideoCaptureConfig.chooseSize(new int[] {640, 960, 1280}, new int[] {480, 540, 720}) == 2, "largest preferred 16:9");
        check(VideoCaptureConfig.chooseSize(new int[] {1281, 640}, new int[] {720, 360}) == 1, "odd encoder dimensions rejected");
        check(VideoCaptureConfig.bitrate(1280, 720) == 3686400, "720p bounded bitrate");
        check(VideoCaptureConfig.bitrate(8000, 8000) == 6000000, "upper bitrate bound");
        check(VideoCaptureConfig.bitrate(320, 180) == 1000000, "lower bitrate bound");
        check(VideoCaptureConfig.MAX_BYTES == 536870912L && VideoCaptureConfig.MAX_DURATION_MS == 600000, "clip safety bounds");
        boolean rejected = false;
        try { VideoCaptureConfig.chooseSize(new int[] {}, new int[] {}); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "invalid profiles rejected");
        System.out.println("VideoCaptureConfigTest: 9 checks passed");
    }
    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}
