package com.skyofyao.huiji;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Adds AAC from the existing WAV. Never opens a microphone or changes either input file. */
public final class VideoAudioMuxer {
    private static final int MAX_VIDEO_SAMPLE_BYTES = 16 * 1024 * 1024;
    private static final long STALL_NS = 15000000000L;
    private VideoAudioMuxer() { }

    public static final class Result {
        public final boolean hasAudio, hasGaps;
        public final String warning;
        public final long durationMs;
        Result(boolean hasAudio, boolean hasGaps, String warning, long durationMs) {
            this.hasAudio = hasAudio; this.hasGaps = hasGaps; this.warning = warning; this.durationMs = durationMs;
        }
    }

    /**
     * Call on a worker. The caller atomically installs outputPending only after success.
     * Failure removes only the output created by this call; the silent MP4 and WAV survive.
     * videoEndBootTimeNs is a sanity observation, not the source of output duration.
     */
    public static Result finish(File silentVideo, File wav, JSONObject recordingTiming,
                                long videoStartBootTimeNs, long videoEndBootTimeNs,
                                File outputPending) throws IOException {
        if (silentVideo == null || wav == null || outputPending == null || !silentVideo.isFile()
                || !wav.isFile() || silentVideo.length() == 0 || videoStartBootTimeNs <= 0
                || videoEndBootTimeNs < videoStartBootTimeNs)
            throw new IOException("视频配音输入文件或时间无效");
        File output = outputPending.getCanonicalFile();
        if (output.equals(silentVideo.getCanonicalFile()) || output.equals(wav.getCanonicalFile()))
            throw new IOException("配音输出不能覆盖原始文件");
        if (!output.createNewFile()) throw new IOException("配音临时文件已存在，请重试");
        MediaExtractor video = new MediaExtractor();
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean encoderStarted = false, muxerStarted = false, complete = false;
        try (RandomAccessFile pcm = new RandomAccessFile(wav, "r")) {
            long availableFrames = validateWav(pcm);
            video.setDataSource(silentVideo.getAbsolutePath());
            int sourceTrack = -1;
            MediaFormat videoFormat = null;
            for (int i = 0; i < video.getTrackCount(); i++) {
                MediaFormat candidate = video.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) { sourceTrack = i; videoFormat = candidate; break; }
            }
            if (sourceTrack < 0 || videoFormat == null) throw new IOException("视频中没有可保存的画面轨道");
            video.selectTrack(sourceTrack);
            VideoInfo info = inspectVideo(video, videoFormat);
            VideoAudioTimeline.Plan plan = VideoAudioTimeline.build(recordingTiming,
                    videoStartBootTimeNs, info.durationUs, availableFrames);
            if (plan.realFrames == 0) throw new IOException("视频对应时段尚无实际录音采样，原视频已保留");

            MediaFormat audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,
                    VideoAudioTimeline.SAMPLE_RATE, 1);
            audioFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            audioFormat.setInteger(MediaFormat.KEY_BIT_RATE, 32000);
            audioFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            encoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start(); encoderStarted = true;
            muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int rotation = videoFormat.containsKey(MediaFormat.KEY_ROTATION) ? videoFormat.getInteger(MediaFormat.KEY_ROTATION) : 0;
            if (rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270) muxer.setOrientationHint(rotation);
            int videoTrack = muxer.addTrack(videoFormat), audioTrack = -1;
            byte[] window = new byte[8192];
            long queuedFrames = 0, lastProgress = System.nanoTime(), lastAudioPts = -1;
            int audioSamples = 0;
            long outputBuffers = 0, maximumOutputBuffers = (plan.totalFrames + 1023) / 1024 + 1024;
            boolean inputDone = false, outputDone = false;
            MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
            while (!outputDone) {
                checkInterrupted();
                boolean progress = false;
                if (!inputDone) {
                    int slot = encoder.dequeueInputBuffer(10000);
                    if (slot >= 0) {
                        ByteBuffer input = encoder.getInputBuffer(slot);
                        if (input == null) throw new IOException("AAC 编码器未提供输入缓冲区");
                        input.clear();
                        int frames = (int) Math.min(plan.totalFrames - queuedFrames, Math.min(window.length, input.remaining()) / 2);
                        if (frames > 0) {
                            plan.readPcm(pcm, queuedFrames, window, 0, frames);
                            input.put(window, 0, frames * 2);
                            encoder.queueInputBuffer(slot, 0, frames * 2, queuedFrames * 1000000L / VideoAudioTimeline.SAMPLE_RATE, 0);
                            queuedFrames += frames;
                        } else if (queuedFrames == plan.totalFrames) {
                            encoder.queueInputBuffer(slot, 0, 0, queuedFrames * 1000000L / VideoAudioTimeline.SAMPLE_RATE,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else throw new IOException("AAC 输入缓冲区过小");
                        progress = true;
                    }
                }
                int slot = encoder.dequeueOutputBuffer(encoded, 10000);
                if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (muxerStarted) throw new IOException("AAC 编码格式意外变化");
                    audioTrack = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start(); muxerStarted = true;
                    // Copy encoded video packets without decoding or buffering the whole clip.
                    copyVideo(video, info, muxer, videoTrack, videoFormat);
                    progress = true;
                } else if (slot >= 0) {
                    try {
                        if (++outputBuffers > maximumOutputBuffers)
                            throw new IOException("AAC 编码器返回了过多片段，处理已停止");
                        ByteBuffer packet = encoder.getOutputBuffer(slot);
                        if (encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                                && encoded.presentationTimeUs >= 0 && encoded.presentationTimeUs < info.durationUs) {
                            if (!muxerStarted || audioTrack < 0 || packet == null) throw new IOException("AAC 音轨尚未准备好");
                            if (encoded.offset < 0 || encoded.size > packet.capacity() - encoded.offset)
                                throw new IOException("AAC 输出缓冲区范围无效");
                            if (encoded.presentationTimeUs < lastAudioPts) throw new IOException("AAC 时间戳顺序无效");
                            packet.position(encoded.offset); packet.limit(encoded.offset + encoded.size);
                            MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
                            sample.set(encoded.offset, encoded.size, encoded.presentationTimeUs,
                                    encoded.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            muxer.writeSampleData(audioTrack, packet, sample);
                            lastAudioPts = encoded.presentationTimeUs; audioSamples++;
                        }
                        if ((encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                    } finally { encoder.releaseOutputBuffer(slot, false); }
                    progress = true;
                }
                if (progress) lastProgress = System.nanoTime();
                else if (System.nanoTime() - lastProgress > STALL_NS) throw new IOException("视频配音编码超时，原视频已保留");
            }
            if (!muxerStarted || audioSamples == 0) throw new IOException("AAC 编码器未生成有效音频");
            // MP4 accepts an empty EOS sample to specify the actual final sample duration.
            // This trims AAC packet padding to the finalized video duration.
            writeEnd(muxer, audioTrack, info.durationUs);
            muxer.stop(); muxerStarted = false;
            muxer.release(); muxer = null;
            try (RandomAccessFile saved = new RandomAccessFile(output, "rw")) { saved.getFD().sync(); }
            if (output.length() < 32) throw new IOException("合成视频文件不完整");
            verifyOutput(output);
            complete = true;
            String warning = plan.hasGaps ? "录音暂停、未开始或未写入的时段已保留为静音；完整会议录音未受影响。" : "";
            if (plan.estimated) warning += "部分配音位置由录音启动时刻估计，请检查音画对应。";
            return new Result(true, plan.hasGaps, warning, (info.durationUs + 999) / 1000);
        } catch (IOException error) { throw error; }
        catch (RuntimeException error) { throw new IOException("视频配音失败，原视频和会议录音已保留：" + useful(error), error); }
        finally {
            try { video.release(); } catch (RuntimeException ignored) { }
            if (encoder != null) {
                if (encoderStarted) try { encoder.stop(); } catch (RuntimeException ignored) { }
                try { encoder.release(); } catch (RuntimeException ignored) { }
            }
            if (muxer != null) {
                if (muxerStarted) try { muxer.stop(); } catch (RuntimeException ignored) { }
                try { muxer.release(); } catch (RuntimeException ignored) { }
            }
            if (!complete) output.delete();
        }
    }

    private static final class VideoInfo {
        final long firstPtsUs, durationUs;
        VideoInfo(long first, long duration) { firstPtsUs = first; durationUs = duration; }
    }

    private static VideoInfo inspectVideo(MediaExtractor input, MediaFormat format) throws IOException {
        long minimum = Long.MAX_VALUE, maximum = -1, previous = -1, lastDelta = 33333;
        int samples = 0;
        while (input.getSampleTime() >= 0) {
            checkInterrupted();
            long pts = input.getSampleTime();
            if ((input.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0)
                throw new IOException("不支持加密视频");
            minimum = Math.min(minimum, pts); maximum = Math.max(maximum, pts);
            if (previous >= 0 && pts > previous) lastDelta = Math.min(1000000, pts - previous);
            previous = pts;
            if (++samples > 2000000 || maximum - minimum > VideoAudioTimeline.MAX_DURATION_US)
                throw new IOException("视频时长超过配音处理上限");
            if (!input.advance()) break;
        }
        if (samples == 0) throw new IOException("视频没有有效画面帧");
        long observed = maximum - minimum;
        long duration = observed + Math.max(1, lastDelta);
        if (format.containsKey(MediaFormat.KEY_DURATION)) {
            long declared = format.getLong(MediaFormat.KEY_DURATION);
            if (declared > observed && declared - observed <= 1000000) duration = declared;
        }
        if (duration <= 0 || duration > VideoAudioTimeline.MAX_DURATION_US) throw new IOException("视频时长无效");
        input.seekTo(minimum, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        return new VideoInfo(minimum, duration);
    }

    private static void copyVideo(MediaExtractor input, VideoInfo info, MediaMuxer muxer,
                                  int track, MediaFormat format) throws IOException {
        int initial = 8 * 1024 * 1024;
        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
            initial = Math.max(65536, Math.min(MAX_VIDEO_SAMPLE_BYTES, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)));
        ByteBuffer packet = ByteBuffer.allocateDirect(initial);
        MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
        int count = 0;
        while (input.getSampleTime() >= 0) {
            checkInterrupted();
            if (Build.VERSION.SDK_INT >= 28) {
                long required = input.getSampleSize();
                if (required > MAX_VIDEO_SAMPLE_BYTES) throw new IOException("单个视频帧过大");
                if (required > packet.capacity()) packet = ByteBuffer.allocateDirect((int) required);
            }
            packet.clear();
            int size = input.readSampleData(packet, 0);
            if (size < 0) break;
            if (size > packet.capacity()) throw new IOException("视频帧缓冲区不足");
            long pts = input.getSampleTime() - info.firstPtsUs;
            if (pts < 0 || pts > info.durationUs) throw new IOException("视频画面时间戳无效");
            int flags = (input.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            sample.set(0, size, pts, flags);
            packet.position(0); packet.limit(size);
            muxer.writeSampleData(track, packet, sample);
            if (++count > 2000000) throw new IOException("视频帧数超过上限");
            if (!input.advance()) break;
        }
        if (count == 0) throw new IOException("视频画面复制失败");
        writeEnd(muxer, track, info.durationUs);
    }

    private static void writeEnd(MediaMuxer muxer, int track, long durationUs) {
        MediaCodec.BufferInfo end = new MediaCodec.BufferInfo();
        end.set(0, 0, durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        muxer.writeSampleData(track, ByteBuffer.allocate(0), end);
    }

    private static void verifyOutput(File file) throws IOException {
        MediaExtractor check = new MediaExtractor();
        try {
            check.setDataSource(file.getAbsolutePath());
            boolean video = false, audio = false;
            for (int i = 0; i < check.getTrackCount(); i++) {
                String mime = check.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime == null || !(mime.startsWith("video/") || mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC))) continue;
                check.selectTrack(i);
                check.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                if (check.getSampleTime() < 0) throw new IOException("合成视频缺少有效媒体采样");
                if (mime.startsWith("video/")) video = true; else audio = true;
                check.unselectTrack(i);
            }
            if (!video || !audio) throw new IOException("合成视频缺少画面或声音轨道");
        } finally { check.release(); }
    }

    /** A live WAV may have a stale data-length header; only complete actual PCM frames count. */
    private static long validateWav(RandomAccessFile input) throws IOException {
        if (input.length() < 44) throw new IOException("会议录音文件尚未准备好");
        byte[] h = new byte[44]; input.readFully(h);
        if (!ascii(h, 0, "RIFF") || !ascii(h, 8, "WAVE") || !ascii(h, 12, "fmt ")
                || u32(h, 16) != 16 || u16(h, 20) != 1 || u16(h, 22) != 1
                || u32(h, 24) != 16000 || u32(h, 28) != 32000 || u16(h, 32) != 2
                || u16(h, 34) != 16 || !ascii(h, 36, "data"))
            throw new IOException("会议录音不是支持的标准 PCM WAV");
        return (input.length() - 44) / 2;
    }
    private static boolean ascii(byte[] h, int offset, String text) {
        return text.equals(new String(h, offset, text.length(), StandardCharsets.US_ASCII));
    }
    private static int u16(byte[] h, int at) { return (h[at] & 255) | ((h[at + 1] & 255) << 8); }
    private static long u32(byte[] h, int at) { return (h[at] & 255L) | ((h[at + 1] & 255L) << 8) | ((h[at + 2] & 255L) << 16) | ((h[at + 3] & 255L) << 24); }
    private static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("视频配音已取消，原始文件已保留");
    }
    private static String useful(Throwable error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }
}
