package com.skyofyao.huiji;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;

/** Plain-JVM signal, sample-clock, source-preservation and failure checks. */
public final class AudioEnhancerTest {
    private static int checks;
    private static File directory;
    public static void main(String[] args) throws Exception {
        directory = Files.createTempDirectory("huiji-enhance-test-").toFile();
        try {
            speechAndHum(); silenceTinyAndFullScale(); sampleCountsAndEdges(); longRecording(); badInputs(); cancellation();
            System.out.println("AudioEnhancer: " + checks + " signal, timing, preservation and invalid-input checks passed");
        } finally {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) if (!file.delete()) throw new IOException("test cleanup failed");
            if (!directory.delete()) throw new IOException("test cleanup failed");
        }
    }
    private static void speechAndHum() throws Exception {
        int count = 16000 * 12 + 17;
        short[] signal = new short[count];
        for (int i = 0; i < count; i++) {
            double t = i / 16000.0;
            double envelope = (i / 3200) % 5 == 0 ? 0.15 : 1;
            signal[i] = pcm(0.16 * Math.sin(2 * Math.PI * 60 * t)
                    + envelope * (0.11 * Math.sin(2 * Math.PI * 600 * t) + 0.05 * Math.sin(2 * Math.PI * 1300 * t)));
        }
        File source = wav("hum-source", signal), output = next("hum-output");
        byte[] before = hash(source);
        AudioEnhancer.Result result = AudioEnhancer.enhance(source, output);
        short[] enhanced = samples(output);
        double originalRatio = amplitude(signal, 60, 16000, 128000) / amplitude(signal, 600, 16000, 128000);
        double processedRatio = amplitude(enhanced, 60, 16000, 128000) / amplitude(enhanced, 600, 16000, 128000);
        double improvement = 20 * Math.log10(originalRatio / processedRatio);
        check(improvement > 6.0, "low-frequency hum relative to simulated speech reduced by >6 dB, got " + improvement);
        check(amplitude(enhanced, 600, 16000, 128000) > 700, "speech-frequency signal retained");
        eq(result.frames, count, "exact frames"); eq(result.durationMs, count * 1000L / 16000, "same sample duration");
        check(Arrays.equals(before, hash(source)), "original SHA-256 unchanged");
        check(Arrays.equals(Arrays.copyOf(Files.readAllBytes(source.toPath()), 44), Arrays.copyOf(Files.readAllBytes(output.toPath()), 44)), "exact WAV header retained");
        check(result.warning.contains("不能恢复") && AudioEnhancer.METHOD_VERSION == 1, "honest limitations and version");
    }
    private static void silenceTinyAndFullScale() throws Exception {
        short[] silence = new short[16000 + 13];
        File silent = wav("silence", silence), out = next("silence-output");
        AudioEnhancer.Result result = AudioEnhancer.enhance(silent, out);
        check(peak(samples(out)) == 0, "silence remains silence");
        check(result.warning.contains("接近静音"), "silence warning");
        short[] tiny = new short[32000];
        for (int i = 0; i < tiny.length; i++) tiny[i] = (short) Math.round(4 * Math.sin(2 * Math.PI * 600 * i / 16000.0));
        File tinyOut = next("tiny-output"); AudioEnhancer.enhance(wav("tiny", tiny), tinyOut);
        int tinyPeak = peak(samples(tinyOut));
        check(tinyPeak > 0 && tinyPeak <= 8, "very quiet signal preserved without large noise amplification");
        short[] loud = new short[48000];
        for (int i = 0; i < loud.length; i++) loud[i] = (short) (i % 2 == 0 ? 32767 : -32768);
        File loudOut = next("loud-output"); AudioEnhancer.enhance(wav("loud", loud), loudOut);
        check(peak(samples(loudOut)) <= Math.round(0.95 * 32767), "full scale limited below clipping");
        check(peak(samples(loudOut)) > 1000, "full scale not gated to silence");
    }
    private static void sampleCountsAndEdges() throws Exception {
        for (int count : new int[]{0, 1, 2, 255, 256, 257, 511, 512, 513, 16001}) {
            short[] value = new short[count];
            for (int i = 0; i < count; i++) value[i] = (short) ((i % 7 - 3) * 600);
            File source = wav("edge-" + count, value), out = next("edge-output-" + count);
            AudioEnhancer.Result r = AudioEnhancer.enhance(source, out);
            eq(r.frames, count, "edge sample count " + count);
            eq(out.length(), source.length(), "edge no added/removed samples " + count);
            eq(samples(out).length, count, "edge exact data bytes " + count);
        }
    }
    private static void longRecording() throws Exception {
        // More than 10,000 overlapping windows, with non-aligned final frames.
        int frames = 16000 * 180 + 107;
        File source = next("long");
        try (RandomAccessFile file = new RandomAccessFile(source, "rw")) {
            file.write(header(frames));
            byte[] block = new byte[2 * 4096];
            for (int start = 0; start < frames; start += 4096) {
                int count = Math.min(4096, frames - start);
                for (int j = 0; j < count; j++) {
                    short sample = (short) Math.round(3500 * Math.sin(2 * Math.PI * 500 * (start + j) / 16000.0));
                    block[2 * j] = (byte) sample; block[2 * j + 1] = (byte) (sample >> 8);
                }
                file.write(block, 0, count * 2);
            }
        }
        byte[] before = hash(source);
        File out = next("long-output"); AudioEnhancer.Result r = AudioEnhancer.enhance(source, out);
        eq(r.frames, frames, "long stream frames");
        check(Arrays.equals(before, hash(source)), "long original unchanged");
        short[] signal = samples(out);
        // A continuous tone cannot develop periodic dropouts at analysis hop boundaries.
        double near = 0, away = 0; int nearCount = 0, awayCount = 0;
        int maxJump = 0;
        for (int i = 32000; i < signal.length - 512; i++) {
            maxJump = Math.max(maxJump, Math.abs(signal[i] - signal[i - 1]));
            if (i % 256 < 32) { near += (double) signal[i] * signal[i]; nearCount++; }
            else { away += (double) signal[i] * signal[i]; awayCount++; }
        }
        double ratio = (near / nearCount) / (away / awayCount);
        check(ratio > 0.90 && ratio < 1.10, "no block-boundary dropout " + ratio);
        check(maxJump < 1800, "no chunk-boundary clicks " + maxJump);
    }
    private static void badInputs() throws Exception {
        File good = wav("good", new short[]{12, 34, 56}); byte[] before = hash(good);
        expectFailure(good, good, "same path rejected");
        check(Arrays.equals(before, hash(good)), "same path original retained");
        File existing = next("existing"); Files.write(existing.toPath(), new byte[]{1, 2, 3});
        expectFailure(good, existing, "existing output rejected");
        check(Arrays.equals(Files.readAllBytes(existing.toPath()), new byte[]{1, 2, 3}), "existing output not deleted or changed");
        byte[] valid = Files.readAllBytes(good.toPath());
        for (int variant = 0; variant < 8; variant++) {
            byte[] value = valid.clone();
            if (variant == 0) value = Arrays.copyOf(value, 43);
            if (variant == 1) value = Arrays.copyOf(value, value.length - 2);
            if (variant == 2) value[24] = 0; // wrong sample rate
            if (variant == 3) value[22] = 2; // stereo
            if (variant == 4) value[34] = 8; // wrong PCM width
            if (variant == 5) value[40] = 5; // odd/truncated data length
            if (variant == 6) value[4] = 0; // RIFF length mismatch
            if (variant == 7) value[0] = 'X';
            File bad = next("bad-" + variant), out = next("bad-output-" + variant);
            Files.write(bad.toPath(), value);
            expectFailure(bad, out, "invalid WAV " + variant);
            check(!out.exists(), "invalid input leaves no output " + variant);
            check(Arrays.equals(value, Files.readAllBytes(bad.toPath())), "invalid input unchanged " + variant);
        }
        expectFailure(next("absent"), next("absent-output"), "missing source");
        expectFailure(good, new File(new File(directory, "missing-directory"), "new.pending"), "missing output directory");
    }
    private static void cancellation() throws Exception {
        File source = wav("cancel", new short[16000]), out = next("cancel-output"); byte[] before = hash(source);
        Thread.currentThread().interrupt();
        try { expectFailure(source, out, "interrupted processing rejected"); }
        finally { Thread.interrupted(); }
        check(!out.exists(), "failed work deletes only its new pending output");
        check(Arrays.equals(before, hash(source)), "cancel retains original");
    }
    private static File next(String name) { return new File(directory, name + ".wav"); }
    private static File wav(String name, short[] signal) throws Exception {
        File f = next(name);
        try (RandomAccessFile file = new RandomAccessFile(f, "rw")) {
            file.write(header(signal.length));
            for (short s : signal) { file.write(s & 255); file.write((s >> 8) & 255); }
        }
        return f;
    }
    private static byte[] header(int frames) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write("RIFF".getBytes("US-ASCII")); le(b, 36L + 2L * frames, 4); b.write("WAVEfmt ".getBytes("US-ASCII"));
        le(b, 16, 4); le(b, 1, 2); le(b, 1, 2); le(b, 16000, 4); le(b, 32000, 4); le(b, 2, 2); le(b, 16, 2);
        b.write("data".getBytes("US-ASCII")); le(b, frames * 2L, 4); return b.toByteArray();
    }
    private static void le(ByteArrayOutputStream b, long value, int count) { for (int i = 0; i < count; i++) b.write((int) (value >>> (8 * i)) & 255); }
    private static short[] samples(File file) throws Exception {
        byte[] b = Files.readAllBytes(file.toPath()); short[] s = new short[(b.length - 44) / 2];
        for (int i = 0; i < s.length; i++) s[i] = (short) ((b[44 + 2 * i] & 255) | (b[45 + 2 * i] << 8));
        return s;
    }
    private static short pcm(double value) { return (short) Math.round(value * 32767); }
    private static int peak(short[] s) { int peak = 0; for (short v : s) peak = Math.max(peak, Math.abs((int) v)); return peak; }
    private static double amplitude(short[] signal, double hz, int start, int length) {
        double real = 0, imag = 0;
        for (int i = start; i < start + length; i++) { double a = 2 * Math.PI * hz * i / 16000; real += signal[i] * Math.cos(a); imag += signal[i] * Math.sin(a); }
        return 2 * Math.hypot(real, imag) / length;
    }
    private static byte[] hash(File f) throws Exception { return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f.toPath())); }
    private static void expectFailure(File source, File out, String message) throws Exception {
        try { AudioEnhancer.enhance(source, out); throw new AssertionError(message + " accepted"); }
        catch (IOException expected) { checks++; }
    }
    private static void eq(long actual, long expected, String message) { check(actual == expected, message + ": " + actual + " != " + expected); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); checks++; }
}
