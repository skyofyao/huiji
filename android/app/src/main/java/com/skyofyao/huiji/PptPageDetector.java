package com.skyofyao.huiji;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Conservative, offline page detection. A returned candidate always needs visual confirmation. */
public final class PptPageDetector {
    private static final int MAX_EDGE = 640;

    private PptPageDetector() {}

    public static final class Result {
        /** Clockwise TL, TR, BR, BL coordinates, normalized to the upright source image. */
        public final double[] points;
        public final double confidence;
        public final String reason;

        private Result(double[] points, double confidence, String reason) {
            this.points = points;
            this.confidence = confidence;
            this.reason = reason;
        }
        public boolean found() { return points != null; }
    }

    /** Uses downsampled luminance components; no model, network call or device library is required. */
    public static Result detect(int[] argb, int width, int height) {
        if (argb == null || width < 32 || height < 32 || (long) width * height > argb.length) {
            return new Result(null, 0, "图片尺寸不足，需手动框选");
        }
        double scale = Math.min(1, MAX_EDGE / (double) Math.max(width, height));
        int w = Math.max(1, (int) Math.round(width * scale));
        int h = Math.max(1, (int) Math.round(height * scale));
        byte[] gray = new byte[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int color = argb[Math.min(height - 1, (int) ((y + .5) * height / h)) * width
                    + Math.min(width - 1, (int) ((x + .5) * width / w))];
            gray[y * w + x] = (byte) (((color >> 16 & 255) * 77 + (color >> 8 & 255) * 150 + (color & 255) * 29) >> 8);
        }
        return detectGray(gray, w, h);
    }

    /** Gray input is deliberately bounded, allowing this algorithm to be regression tested on a JVM. */
    public static Result detectGray(byte[] pixels, int width, int height) {
        if (pixels == null || width < 32 || height < 32 || width > MAX_EDGE || height > MAX_EDGE
                || (long) width * height != pixels.length) return new Result(null, 0, "图片尺寸不足，需手动框选");
        int count = pixels.length;
        byte[] gray = blur(pixels, width, height);
        int[] histogram = new int[256];
        for (byte b : gray) histogram[b & 255]++;
        int dark = percentile(histogram, count, .1), light = percentile(histogram, count, .9);
        if (light - dark < 22) return new Result(null, 0, "画面边界对比不足，请拖动四角框选 PPT");
        int split = otsu(histogram, count);
        int[] thresholds = {Math.max(45, split), Math.min(235, split + 16), 96, 128, 160, 192, 224};
        Arrays.sort(thresholds);
        int[] visited = new int[count], queue = new int[count];
        Candidate best = null;
        int previous = -1, marker = 0;
        for (int threshold : thresholds) {
            if (threshold == previous) continue;
            previous = threshold;
            marker++;
            for (int start = 0; start < count; start++) {
                if (visited[start] == marker || (gray[start] & 255) < threshold) continue;
                int head = 0, tail = 1;
                queue[0] = start; visited[start] = marker;
                int minX = width, maxX = 0, minY = height, maxY = 0;
                while (head < tail) {
                    int position = queue[head++], x = position % width, y = position / width;
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                    if (x > 0) tail = enqueue(position - 1, threshold, marker, gray, visited, queue, tail);
                    if (x + 1 < width) tail = enqueue(position + 1, threshold, marker, gray, visited, queue, tail);
                    if (y > 0) tail = enqueue(position - width, threshold, marker, gray, visited, queue, tail);
                    if (y + 1 < height) tail = enqueue(position + width, threshold, marker, gray, visited, queue, tail);
                }
                if (tail < count * .075 || maxX - minX < width * .16 || maxY - minY < height * .13) continue;
                int touched = (minX <= 1 ? 1 : 0) + (maxX >= width - 2 ? 1 : 0)
                        + (minY <= 1 ? 1 : 0) + (maxY >= height - 2 ? 1 : 0);
                if (touched >= 3) continue;
                int[] rowMin = new int[height], rowMax = new int[height];
                Arrays.fill(rowMin, width); Arrays.fill(rowMax, -1);
                for (int i = 0; i < tail; i++) {
                    int x = queue[i] % width, y = queue[i] / width;
                    rowMin[y] = Math.min(rowMin[y], x); rowMax[y] = Math.max(rowMax[y], x);
                }
                List<Point> boundary = new ArrayList<>();
                for (int y = minY; y <= maxY; y++) if (rowMax[y] >= 0) {
                    boundary.add(new Point(rowMin[y], y));
                    if (rowMin[y] != rowMax[y]) boundary.add(new Point(rowMax[y], y));
                }
                List<Point> hull = hull(boundary);
                if (hull.size() < 4) continue;
                double hullArea = area(hull);
                List<Point> quad = reduce(hull);
                double quadArea = area(quad);
                // Curves and irregular bright blobs must not be presented as an identified page.
                if (quadArea / hullArea < .90 || tail / quadArea < .56 || tail / quadArea > 1.09) continue;
                double[] normalized = new double[8];
                for (int i = 0; i < 4; i++) {
                    normalized[i * 2] = quad.get(i).x / (width - 1.0);
                    normalized[i * 2 + 1] = quad.get(i).y / (height - 1.0);
                }
                normalized = order(normalized);
                if (!validQuadrilateral(normalized, .075) || polygonArea(normalized) > .94) continue;
                double shortest = Double.MAX_VALUE, longest = 0;
                for (int i = 0; i < 4; i++) {
                    double length = Math.hypot((normalized[i * 2] - normalized[((i + 1) % 4) * 2]) * width,
                            (normalized[i * 2 + 1] - normalized[((i + 1) % 4) * 2 + 1]) * height);
                    shortest = Math.min(shortest, length); longest = Math.max(longest, length);
                }
                if (shortest < Math.min(width, height) * .11 || longest / shortest > 6) continue;
                double contrast = borderContrast(normalized, gray, width, height);
                if (contrast < .58) continue;
                double score = polygonArea(normalized) * .55 + contrast * .30 + Math.min(1, tail / quadArea) * .15;
                if (best == null || score > best.score) best = new Candidate(normalized, score, contrast);
            }
        }
        return best == null ? new Result(null, 0, "没有找到可靠的 PPT 边界，请拖动四角手动框选")
                : new Result(best.points, Math.min(.98, best.contrast * .55 + .35), "已找到页面候选，请检查四角并预览后应用");
    }

    /** All manual points must remain convex and non-degenerate; no silent corner reordering on drag. */
    public static boolean validQuadrilateral(double[] points, double minArea) {
        if (points == null || points.length != 8) return false;
        for (double value : points) if (!Double.isFinite(value) || value < 0 || value > 1) return false;
        double sign = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4, k = (i + 2) % 4;
            double ax = points[j * 2] - points[i * 2], ay = points[j * 2 + 1] - points[i * 2 + 1];
            double bx = points[k * 2] - points[j * 2], by = points[k * 2 + 1] - points[j * 2 + 1];
            double cross = ax * by - ay * bx;
            if (cross < .0002 || Math.hypot(ax, ay) < .025) return false;
            if (sign != 0 && cross * sign <= 0) return false;
            sign = cross;
        }
        return polygonArea(points) >= minArea;
    }

    /** Re-express stored points when a user rotates the original by another quarter turn. */
    public static double[] rotatePoints(double[] points, int clockwise) {
        if (!validQuadrilateral(points, .01) || clockwise % 90 != 0) return null;
        int rotation = ((clockwise % 360) + 360) % 360;
        double[] out = points.clone();
        for (int i = 0; i < 4; i++) {
            double x = points[i * 2], y = points[i * 2 + 1];
            out[i * 2] = rotation == 90 ? 1 - y : rotation == 180 ? 1 - x : rotation == 270 ? y : x;
            out[i * 2 + 1] = rotation == 90 ? x : rotation == 180 ? 1 - y : rotation == 270 ? 1 - x : y;
        }
        return order(out);
    }

    private static int enqueue(int index, int threshold, int marker, byte[] gray, int[] visited, int[] queue, int tail) {
        if (visited[index] != marker && (gray[index] & 255) >= threshold) {
            visited[index] = marker; queue[tail++] = index;
        }
        return tail;
    }
    private static byte[] blur(byte[] gray, int width, int height) {
        byte[] out = gray.clone();
        for (int y = 1; y < height - 1; y++) for (int x = 1; x < width - 1; x++) {
            int total = 0;
            for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) total += gray[(y + dy) * width + x + dx] & 255;
            out[y * width + x] = (byte) ((total + 4) / 9);
        }
        return out;
    }
    private static int percentile(int[] histogram, int count, double percentile) {
        int sum = 0;
        for (int i = 0; i < histogram.length; i++) { sum += histogram[i]; if (sum >= count * percentile) return i; }
        return 255;
    }
    private static int otsu(int[] histogram, int count) {
        double total = 0;
        for (int i = 0; i < 256; i++) total += (double) i * histogram[i];
        int lowCount = 0, best = 128;
        double lowSum = 0, bestVariance = -1;
        for (int i = 0; i < 255; i++) {
            lowCount += histogram[i]; lowSum += (double) i * histogram[i];
            if (lowCount == 0 || lowCount == count) continue;
            double diff = lowSum / lowCount - (total - lowSum) / (count - lowCount);
            double variance = (double) lowCount * (count - lowCount) * diff * diff;
            if (variance > bestVariance) { bestVariance = variance; best = i + 1; }
        }
        return best;
    }
    private static List<Point> hull(List<Point> values) {
        values.sort(Comparator.comparingDouble((Point p) -> p.x).thenComparingDouble(p -> p.y));
        List<Point> output = new ArrayList<>();
        for (Point p : values) {
            while (output.size() >= 2 && cross(output.get(output.size() - 2), output.get(output.size() - 1), p) <= 0) output.remove(output.size() - 1);
            output.add(p);
        }
        int lower = output.size();
        for (int i = values.size() - 2; i >= 0; i--) {
            Point p = values.get(i);
            while (output.size() > lower && cross(output.get(output.size() - 2), output.get(output.size() - 1), p) <= 0) output.remove(output.size() - 1);
            output.add(p);
        }
        if (output.size() > 1) output.remove(output.size() - 1);
        return output;
    }
    private static List<Point> reduce(List<Point> hull) {
        List<Point> out = new ArrayList<>(hull);
        while (out.size() > 4) {
            int remove = -1;
            double smallest = Double.MAX_VALUE;
            for (int i = 0; i < out.size(); i++) {
                double loss = Math.abs(cross(out.get((i + out.size() - 1) % out.size()), out.get(i), out.get((i + 1) % out.size())));
                if (loss < smallest) { smallest = loss; remove = i; }
            }
            out.remove(remove);
        }
        return out;
    }
    private static double area(List<Point> points) {
        double sum = 0;
        for (int i = 0; i < points.size(); i++) {
            Point a = points.get(i), b = points.get((i + 1) % points.size()); sum += a.x * b.y - b.x * a.y;
        }
        return Math.abs(sum) / 2;
    }
    private static double polygonArea(double[] points) {
        double sum = 0;
        for (int i = 0; i < 4; i++) { int j = (i + 1) % 4; sum += points[i * 2] * points[j * 2 + 1] - points[j * 2] * points[i * 2 + 1]; }
        return Math.abs(sum) / 2;
    }
    private static double[] order(double[] points) {
        int start = 0;
        for (int i = 1; i < 4; i++) if (points[i * 2] + points[i * 2 + 1] < points[start * 2] + points[start * 2 + 1]) start = i;
        double[] out = new double[8];
        for (int i = 0; i < 4; i++) { int j = (start + i) % 4; out[i * 2] = points[j * 2]; out[i * 2 + 1] = points[j * 2 + 1]; }
        return out;
    }
    private static double cross(Point a, Point b, Point c) { return (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x); }
    private static double borderContrast(double[] points, byte[] gray, int width, int height) {
        double weighted = 0, total = 0;
        for (int edge = 0; edge < 4; edge++) {
            int end = (edge + 1) % 4;
            double ax = points[edge * 2] * (width - 1), ay = points[edge * 2 + 1] * (height - 1);
            double bx = points[end * 2] * (width - 1), by = points[end * 2 + 1] * (height - 1);
            double length = Math.hypot(bx - ax, by - ay), nx = -(by - ay) / length, ny = (bx - ax) / length;
            double supported = 0;
            int samples = 28;
            for (int sample = 0; sample < samples; sample++) {
                double t = .07 + .86 * sample / (samples - 1), x = ax + (bx - ax) * t, y = ay + (by - ay) * t;
                double inside = 0, outside = 0;
                for (int distance = 3; distance <= 6; distance++) {
                    inside += sample(gray, width, height, x + nx * distance, y + ny * distance);
                    outside += sample(gray, width, height, x - nx * distance, y - ny * distance);
                }
                double difference = (inside - outside) / 4;
                supported += Math.max(0, Math.min(1, (difference - 7) / 24));
            }
            double support = supported / samples;
            // A single unsupported edge is usually a wall or an incomplete, unreliable page.
            if (support < .34) return 0;
            weighted += support * length; total += length;
        }
        return weighted / total;
    }
    private static int sample(byte[] values, int width, int height, double x, double y) {
        return values[Math.max(0, Math.min(height - 1, (int) Math.round(y))) * width
                + Math.max(0, Math.min(width - 1, (int) Math.round(x)))] & 255;
    }
    private static final class Point { final double x, y; Point(double x, double y) { this.x = x; this.y = y; } }
    private static final class Candidate {
        final double[] points; final double score, contrast;
        Candidate(double[] points, double score, double contrast) { this.points = points; this.score = score; this.contrast = contrast; }
    }
}
