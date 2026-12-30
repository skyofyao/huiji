package com.skyofyao.huiji;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;

/** Conservative, local speech cleanup. It never changes a recording's sample clock. */
public final class AudioEnhancer {
    public static final int METHOD_VERSION = 1;
    public static final String METHOD_ID = "local-conservative-v1";
    public static final String PARAMETERS = "90Hz Butterworth HP; STFT512/hop256; minimum-statistics noise; gain floor0.45; max gain3; peak0.95";
    public static final String LIMITATION = "本地轻度降噪仅减轻低频和稳定底噪，不能恢复未录到的人声或消除会场回响；原录音已保留。";
    private static final int RATE = 16000, SIZE = 512, HOP = 256;
    private static final double FLOOR_GAIN = 0.45, MAX_GAIN = 3.0, CEILING = 0.95;

    private AudioEnhancer() {}

    public static final class Result {
        public final long frames, durationMs;
        public final String warning;
        Result(long frames, String warning) {
            this.frames = frames;
            this.durationMs = frames * 1000L / RATE;
            this.warning = warning;
        }
    }

    /**
     * Two bounded-memory passes: measure processed peak/RMS, then write at safe fixed gain.
     * outputPending must not already exist. The caller atomically publishes it after success.
     * On failure only the newly created output is deleted. No source or existing file is removed.
     */
    public static Result enhance(File originalWav, File outputPending) throws IOException {
        if (originalWav == null || outputPending == null) throw new IOException("缺少录音文件路径");
        File source = originalWav.getCanonicalFile(), output = outputPending.getCanonicalFile();
        if (source.equals(output)) throw new IOException("增强音频必须另存，不能覆盖原录音");
        Header header = validate(source);
        if (output.exists()) throw new IOException("增强输出文件已存在，请重试");
        File parent = output.getParentFile();
        if (parent == null || !parent.isDirectory()) throw new IOException("增强输出目录不可用");
        boolean created = false, complete = false;
        try {
            if (!output.createNewFile()) throw new IOException("增强输出文件已存在，请重试");
            created = true;
            Stats stats = process(source, header, null, 1.0);
            Header again = validate(source);
            if (!Arrays.equals(header.bytes, again.bytes)) throw new IOException("原录音在处理期间发生变化，请结束录音后重试");
            double rms = stats.count == 0 ? 0 : Math.sqrt(stats.squares / stats.count);
            double gain = rms < 0.0003 ? 1.0 : Math.min(MAX_GAIN, 0.10 / rms);
            if (stats.peak > 0) gain = Math.min(gain, CEILING / stats.peak);
            // Gain may be below one for an already loud recording; never amplify almost silence.
            try (FileOutputStream stream = new FileOutputStream(output)) {
                stream.write(header.bytes);
                Stats written = process(source, header, stream, gain);
                if (written.count != header.frames) throw new IOException("增强音频采样数不一致");
                stream.getFD().sync();
            }
            Header finished = validate(source);
            if (!Arrays.equals(header.bytes, finished.bytes)) throw new IOException("原录音在处理期间发生变化，请重试");
            if (output.length() != header.length) throw new IOException("增强音频文件不完整");
            complete = true;
            String warning = LIMITATION;
            if (rms < 0.0003) warning = "这段录音接近静音，未强行放大底噪。" + warning;
            return new Result(header.frames, warning);
        } finally {
            if (created && !complete && output.exists() && !output.delete()) output.deleteOnExit();
        }
    }

    private static Header validate(File source) throws IOException {
        if (!source.isFile()) throw new IOException("找不到原录音文件");
        try (RandomAccessFile in = new RandomAccessFile(source, "r")) {
            long length = in.length();
            if (length < 44) throw new IOException("录音 WAV 头不完整");
            byte[] h = new byte[44]; in.readFully(h);
            long data = u32(h, 40);
            if (!ascii(h, 0, "RIFF") || !ascii(h, 8, "WAVE") || !ascii(h, 12, "fmt ")
                    || u32(h, 16) != 16 || u16(h, 20) != 1 || u16(h, 22) != 1
                    || u32(h, 24) != RATE || u32(h, 28) != RATE * 2
                    || u16(h, 32) != 2 || u16(h, 34) != 16 || !ascii(h, 36, "data")) {
                throw new IOException("仅支持本 APP 的 16 kHz 单声道 16 位 PCM WAV 原录音");
            }
            if ((data & 1) != 0 || data > 0xffffffffL - 36 || u32(h, 4) != data + 36 || length != data + 44) {
                throw new IOException("录音 WAV 长度不一致或尚未保存完成，请结束录音后重试");
            }
            return new Header(h, length, data / 2);
        }
    }

    private static final class Header {
        final byte[] bytes;
        final long length, frames;
        Header(byte[] bytes, long length, long frames) { this.bytes = bytes; this.length = length; this.frames = frames; }
    }
    private static final class Stats {
        double peak, squares;
        long count;
        void add(double value) { peak = Math.max(peak, Math.abs(value)); squares += value * value; count++; }
    }

    private static Stats process(File source, Header header, FileOutputStream out, double gain) throws IOException {
        Stats stats = new Stats();
        double[] input = new double[SIZE], real = new double[SIZE], imag = new double[SIZE];
        double[] overlap = new double[SIZE], weights = new double[SIZE], window = new double[SIZE];
        double[] noise = new double[SIZE / 2 + 1], minimum = new double[noise.length], smoothGain = new double[noise.length];
        Arrays.fill(minimum, Double.POSITIVE_INFINITY); Arrays.fill(smoothGain, 1.0);
        for (int i = 0; i < SIZE; i++) window[i] = Math.sin(Math.PI * (i + 0.5) / SIZE);
        HighPass hp = new HighPass();
        byte[] read = new byte[HOP * 2], write = out == null ? null : new byte[HOP * 2];
        long readFrames = 0;
        int noiseFrames = 0;
        try (RandomAccessFile in = new RandomAccessFile(source, "r")) {
            in.seek(44);
            int first = (int) Math.min(HOP, header.frames);
            fill(in, read, input, HOP, first, hp); readFrames += first;
            // A leading zero-padded window makes the first real sample receive full overlap coverage.
            for (long start = -HOP; start < header.frames; start += HOP) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("音频增强已取消");
                for (int i = 0; i < SIZE; i++) { real[i] = input[i] * window[i]; imag[i] = 0; }
                fft(real, imag, false);
                for (int k = 0; k < noise.length; k++) {
                    double power = real[k] * real[k] + imag[k] * imag[k];
                    minimum[k] = Math.min(minimum[k], power);
                    // Bound suppression to ~7 dB. No hard gate or silence deletion is used.
                    double target = Math.sqrt(Math.max(FLOOR_GAIN * FLOOR_GAIN, 1.0 - 1.2 * noise[k] / (power + 1e-18)));
                    smoothGain[k] = 0.7 * smoothGain[k] + 0.3 * target;
                    double g = smoothGain[k]; real[k] *= g; imag[k] *= g;
                    if (k > 0 && k < SIZE / 2) { real[SIZE - k] *= g; imag[SIZE - k] *= g; }
                }
                // Minima over one second resist short speech bursts. Update only after the window.
                if (++noiseFrames == 63) {
                    for (int k = 0; k < noise.length; k++) {
                        double candidate = minimum[k] * 0.75;
                        noise[k] = noise[k] == 0 ? candidate : 0.7 * noise[k] + 0.3 * candidate;
                        minimum[k] = Double.POSITIVE_INFINITY;
                    }
                    noiseFrames = 0;
                }
                fft(real, imag, true);
                for (int i = 0; i < SIZE; i++) {
                    overlap[i] += real[i] * window[i]; weights[i] += window[i] * window[i];
                }
                int writtenBytes = 0;
                for (int i = 0; i < HOP; i++) {
                    long frame = start + i;
                    if (frame < 0 || frame >= header.frames) continue;
                    double value = weights[i] > 1e-12 ? overlap[i] / weights[i] : 0;
                    if (!Double.isFinite(value)) throw new IOException("音频增强计算失败");
                    stats.add(value);
                    if (out != null) {
                        // The measured global peak bounds gain; the clamp also protects against rounding.
                        int pcm = (int) Math.round(Math.max(-CEILING, Math.min(CEILING, value * gain)) * 32767.0);
                        write[writtenBytes++] = (byte) pcm; write[writtenBytes++] = (byte) (pcm >> 8);
                    }
                }
                if (out != null && writtenBytes > 0) out.write(write, 0, writtenBytes);
                System.arraycopy(input, HOP, input, 0, HOP);
                System.arraycopy(overlap, HOP, overlap, 0, HOP);
                System.arraycopy(weights, HOP, weights, 0, HOP);
                Arrays.fill(input, HOP, SIZE, 0); Arrays.fill(overlap, HOP, SIZE, 0); Arrays.fill(weights, HOP, SIZE, 0);
                int next = (int) Math.min(HOP, header.frames - readFrames);
                fill(in, read, input, HOP, next, hp); readFrames += next;
            }
            if (in.length() != header.length || readFrames != header.frames) throw new IOException("原录音在处理期间发生变化");
        }
        return stats;
    }

    private static void fill(RandomAccessFile in, byte[] bytes, double[] into, int offset, int count, HighPass hp) throws IOException {
        if (count == 0) return;
        in.readFully(bytes, 0, count * 2);
        for (int i = 0; i < count; i++) {
            short pcm = (short) ((bytes[2 * i] & 255) | (bytes[2 * i + 1] << 8));
            into[offset + i] = hp.apply(pcm / 32768.0);
        }
    }

    /** Second-order Butterworth high pass, maintained continuously across all chunks. */
    private static final class HighPass {
        final double b0, b1, b2, a1, a2;
        double x1, x2, y1, y2;
        HighPass() {
            double w = 2 * Math.PI * 90.0 / RATE, c = Math.cos(w), alpha = Math.sin(w) / Math.sqrt(2.0);
            double a0 = 1 + alpha;
            b0 = (1 + c) / (2 * a0); b1 = -(1 + c) / a0; b2 = b0;
            a1 = -2 * c / a0; a2 = (1 - alpha) / a0;
        }
        double apply(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            return y;
        }
    }

    /** In-place radix-2 FFT. Fixed arrays keep memory independent of recording length. */
    private static void fft(double[] real, double[] imag, boolean inverse) {
        int n = real.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double r = real[i]; real[i] = real[j]; real[j] = r;
                double m = imag[i]; imag[i] = imag[j]; imag[j] = m;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double angle = (inverse ? 2 : -2) * Math.PI / len;
            double wrStep = Math.cos(angle), wiStep = Math.sin(angle);
            for (int offset = 0; offset < n; offset += len) {
                double wr = 1, wi = 0;
                for (int j = 0; j < len / 2; j++) {
                    int a = offset + j, b = a + len / 2;
                    double tr = real[b] * wr - imag[b] * wi, ti = real[b] * wi + imag[b] * wr;
                    real[b] = real[a] - tr; imag[b] = imag[a] - ti;
                    real[a] += tr; imag[a] += ti;
                    double nextWr = wr * wrStep - wi * wiStep;
                    wi = wr * wiStep + wi * wrStep; wr = nextWr;
                }
            }
        }
        if (inverse) for (int i = 0; i < n; i++) { real[i] /= n; imag[i] /= n; }
    }

    private static int u16(byte[] b, int p) { return (b[p] & 255) | ((b[p + 1] & 255) << 8); }
    private static long u32(byte[] b, int p) { return (u16(b, p) | ((long) u16(b, p + 2) << 16)) & 0xffffffffL; }
    private static boolean ascii(byte[] b, int p, String s) {
        for (int i = 0; i < s.length(); i++) if ((b[p + i] & 255) != s.charAt(i)) return false;
        return true;
    }
}
