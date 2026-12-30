package com.skyofyao.huiji;

/** Sensor/preview geometry shared by rendering and touch metering; no Android dependency. */
final class CameraGeometry {
    private CameraGeometry() {}

    static float clampZoom(float zoom, float maximum) {
        if (!Float.isFinite(zoom)) return 1f;
        return Math.max(1f, Math.min(Math.max(1f, maximum), zoom));
    }

    /** Keep every valid scale delta; detector callbacks already advance the gesture baseline. */
    static float pinchZoom(float zoom, float factor, float maximum) {
        if (!Float.isFinite(factor) || factor <= 0) return clampZoom(zoom, maximum);
        return clampZoom(zoom * factor, maximum);
    }

    static int[] zoomCrop(int left, int top, int width, int height, float zoom, float maximum) {
        float z = clampZoom(zoom, maximum);
        int w = Math.max(1, Math.min(width, Math.round(width / z)));
        int h = Math.max(1, Math.min(height, Math.round(height / z)));
        int x = left + (width - w) / 2;
        int y = top + (height - h) / 2;
        return new int[] {x, y, x + w, y + h};
    }

    static int[] requestCrop(int left, int top, int width, int height, float zoom, float maximum,
                             boolean zoomRatio) {
        return zoomRatio ? new int[] {left, top, left + width, top + height}
                : zoomCrop(left, top, width, height, zoom, maximum);
    }

    /** A clockwise quarter-turn, in normalized coordinates. */
    static float[] rotate(float x, float y, int degrees) {
        switch ((degrees % 360 + 360) % 360) {
            case 90: return new float[] {1f - y, x};
            case 180: return new float[] {1f - x, 1f - y};
            case 270: return new float[] {y, 1f - x};
            default: return new float[] {x, y};
        }
    }

    /** Fit the entire image, so no screen-edge content disappears in either orientation. */
    static float[] fitCenter(int viewWidth, int viewHeight, int bufferWidth, int bufferHeight,
                             int rotation) {
        boolean swap = rotation % 180 != 0;
        float imageWidth = swap ? bufferHeight : bufferWidth;
        float imageHeight = swap ? bufferWidth : bufferHeight;
        float scale = Math.min(viewWidth / imageWidth, viewHeight / imageHeight);
        float w = imageWidth * scale, h = imageHeight * scale;
        return new float[] {(viewWidth - w) / 2, (viewHeight - h) / 2,
                (viewWidth + w) / 2, (viewHeight + h) / 2};
    }

    /** Map through fit-center bars, display rotation, optional mirror, stream crop and zoom. */
    static float[] viewToSensor(float x, float y, int viewWidth, int viewHeight,
                                int bufferWidth, int bufferHeight, int rotation,
                                boolean mirrored, int[] crop) {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return null;
        float[] image = fitCenter(viewWidth, viewHeight, bufferWidth, bufferHeight, rotation);
        if (x < image[0] || x > image[2] || y < image[1] || y > image[3]) return null;
        float nx = (x - image[0]) / (image[2] - image[0]);
        float ny = (y - image[1]) / (image[3] - image[1]);
        if (mirrored) nx = 1f - nx;
        float[] raw = rotate(nx, ny, 360 - rotation);
        float left = crop[0], top = crop[1];
        float width = crop[2] - crop[0], height = crop[3] - crop[1];
        float streamRatio = (float) bufferWidth / bufferHeight;
        if (width / height > streamRatio) {
            float streamWidth = height * streamRatio;
            left += (width - streamWidth) / 2;
            width = streamWidth;
        } else {
            float streamHeight = width / streamRatio;
            top += (height - streamHeight) / 2;
            height = streamHeight;
        }
        return new float[] {left + raw[0] * width, top + raw[1] * height};
    }

    static int[] meteringBox(float x, float y, int[] crop) {
        int width = crop[2] - crop[0], height = crop[3] - crop[1];
        int side = Math.max(1, Math.round(Math.min(width, height) * .12f));
        int left = Math.max(crop[0], Math.min(crop[2] - side, Math.round(x - side / 2f)));
        int top = Math.max(crop[1], Math.min(crop[3] - side, Math.round(y - side / 2f)));
        return new int[] {left, top, left + side, top + side};
    }
}
