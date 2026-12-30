package com.skyofyao.huiji;

/** Pure JVM geometry checks; no camera, Android runtime or guessed AF results. */
public final class CameraGeometryTest {
    private static void near(float actual, float expected, String label) {
        if (Math.abs(actual - expected) > .02f) throw new AssertionError(label + ": " + actual + " != " + expected);
    }
    private static void point(float[] point, float x, float y, String label) {
        if (point == null) throw new AssertionError(label + ": outside image");
        near(point[0], x, label + " x"); near(point[1], y, label + " y");
    }
    public static void main(String[] args) {
        int[] active = {100, 200, 4100, 3200};
        int[] zoom = CameraGeometry.zoomCrop(100, 200, 4000, 3000, 2, 6);
        point(new float[] {zoom[0], zoom[1]}, 1100, 950, "2x crop origin");
        point(new float[] {zoom[2], zoom[3]}, 3100, 2450, "2x crop end");
        int[] ratioCrop = CameraGeometry.requestCrop(100, 200, 4000, 3000, 2, 6, true);
        point(new float[] {ratioCrop[0], ratioCrop[1]}, 100, 200, "ratio crop stays full array");
        point(new float[] {ratioCrop[2], ratioCrop[3]}, 4100, 3200, "ratio crop must not zoom twice");
        point(CameraGeometry.viewToSensor(0, 0, 1000, 750, 400, 300, 0, false, ratioCrop),
                100, 200, "ratio AF uses post-zoom active array");
        int[] legacyCrop = CameraGeometry.requestCrop(100, 200, 4000, 3000, 2, 6, false);
        point(CameraGeometry.viewToSensor(0, 0, 1000, 750, 400, 300, 0, false, legacyCrop),
                1100, 950, "legacy AF uses physical crop");
        near(CameraGeometry.clampZoom(Float.NaN, 6), 1, "NaN zoom");
        near(CameraGeometry.clampZoom(Float.POSITIVE_INFINITY, 6), 1, "infinite stored zoom");
        near(CameraGeometry.clampZoom(Float.NEGATIVE_INFINITY, 6), 1, "negative infinite stored zoom");
        near(CameraGeometry.clampZoom(.1f, 6), 1, "pinch minimum");
        near(CameraGeometry.clampZoom(100, 6), 6, "pinch maximum");
        float slowPinch = 1;
        for (int i = 0; i < 400; i++) slowPinch = CameraGeometry.pinchZoom(slowPinch, 1.002f, 6);
        near(slowPinch, (float) Math.pow(1.002, 400), "small scale deltas must accumulate");
        for (int i = 0; i < 400; i++) slowPinch = CameraGeometry.pinchZoom(slowPinch, 1f / 1.002f, 6);
        near(slowPinch, 1, "slow pinch returns to minimum");
        near(CameraGeometry.pinchZoom(2, Float.NaN, 6), 2, "invalid scale retains zoom");
        near(CameraGeometry.pinchZoom(2, 0, 6), 2, "zero scale retains zoom");
        float pinch = 1;
        for (int i = 0; i < 200; i++) pinch = CameraGeometry.clampZoom(pinch * 1.1f, 6);
        near(pinch, 6, "repeated pinch maximum");
        for (int i = 0; i < 200; i++) pinch = CameraGeometry.clampZoom(pinch * .9f, 6);
        near(pinch, 1, "repeated pinch minimum");
        for (int rotation : new int[] {0, 90, 180, 270}) {
            int width = rotation % 180 == 0 ? 1000 : 750;
            int height = rotation % 180 == 0 ? 750 : 1000;
            point(CameraGeometry.viewToSensor(width / 2f, height / 2f, width, height, 400, 300,
                    rotation, false, zoom), 2100, 1700, "center rotation " + rotation);
            for (float x : new float[] {.0f, .2f, .8f, 1f}) for (float y : new float[] {.0f, .3f, .7f, 1f}) {
                float[] display = CameraGeometry.rotate(x, y, rotation);
                point(CameraGeometry.viewToSensor(display[0] * width, display[1] * height, width, height,
                        400, 300, rotation, false, zoom), 1100 + 2000 * x, 950 + 1500 * y,
                        "rotation round-trip " + rotation);
            }
        }
        // A square view letterboxes a 4:3 landscape image from y=125 to y=875.
        if (CameraGeometry.viewToSensor(500, 100, 1000, 1000, 400, 300, 0, false, active) != null)
            throw new AssertionError("tap in letterbox accepted");
        point(CameraGeometry.viewToSensor(0, 125, 1000, 1000, 400, 300, 0, false, active), 100, 200, "letterbox top-left");
        point(CameraGeometry.viewToSensor(0, 125, 1000, 1000, 400, 300, 0, true, active), 4100, 200, "front mirror");
        // 16:9 preview stream removes sensor top/bottom from a 4:3 sensor crop.
        point(CameraGeometry.viewToSensor(0, 0, 1600, 900, 1600, 900, 0, false, active), 100, 575, "stream aspect crop");
        for (float x : new float[] {-10000, 1100, 2100, 3100, 10000}) {
            int[] box = CameraGeometry.meteringBox(x, x, zoom);
            if (box[0] < zoom[0] || box[1] < zoom[1] || box[2] > zoom[2] || box[3] > zoom[3]
                    || box[2] <= box[0] || box[3] <= box[1]) throw new AssertionError("metering box escaped crop");
        }
        System.out.println("CameraGeometry: rotation, letterbox, mirror, stream crop, metering and pinch boundaries passed");
    }
}
