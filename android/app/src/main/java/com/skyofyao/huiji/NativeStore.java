package com.skyofyao.huiji;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** One process-wide, atomic metadata store. Media is kept as ordinary durable files. */
public final class NativeStore {
    private static final Set<String> COLLECTIONS = new HashSet<>(Arrays.asList(
            "meetings", "talks", "slides", "recordings", "videos", "marks", "transcripts"));
    private static NativeStore instance;
    private final File root;
    private final AtomicFile metadata;
    private JSONObject state;
    private final File filesRoot, cacheRoot;
    private long cleanupRevision;
    private final Set<String> activeOperations = new HashSet<>();

    public static synchronized NativeStore get(Context context) {
        if (instance == null) instance = new NativeStore(context.getApplicationContext());
        return instance;
    }

    private NativeStore(Context context) {
        filesRoot = context.getFilesDir();
        cacheRoot = context.getCacheDir();
        root = new File(context.getFilesDir(), "meeting-data");
        ensureDirectory(root);
        ensureDirectory(new File(root, "media/slides"));
        ensureDirectory(new File(root, "media/recordings"));
        ensureDirectory(new File(root, "media/videos"));
        metadata = new AtomicFile(new File(root, "metadata.json"));
        try {
            if (metadata.getBaseFile().exists() || new File(metadata.getBaseFile() + ".bak").exists()) {
                try (FileInputStream in = metadata.openRead()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[32768];
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        if (out.size() + count > 64 * 1024 * 1024) throw new IOException("本地数据文件过大");
                        out.write(buffer, 0, count);
                    }
                    state = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                }
            } else state = new JSONObject();
            for (String collection : COLLECTIONS) {
                if (!state.has(collection)) state.put(collection, new JSONArray());
                else if (!(state.get(collection) instanceof JSONArray)) throw new JSONException("无效集合 " + collection);
            }
            recoverInterruptedRecordings();
            recoverInterruptedVideos();
            recoverInterruptedTranscripts();
        } catch (IOException | JSONException error) {
            // Never replace a damaged database silently: keep it available for recovery.
            throw new IllegalStateException("无法读取会记本地数据，原始文件已保留", error);
        }
    }

    /** All returned JSON objects are detached copies, never mutable shared state. */
    public synchronized JSONArray all(String collection) {
        checkCollection(collection);
        return copyArray(state.optJSONArray(collection));
    }

    public synchronized JSONObject get(String collection, String id) {
        checkCollection(collection);
        if (id == null || id.isEmpty()) return null;
        int index = indexOf(state.optJSONArray(collection), id);
        return index < 0 ? null : copyObject(state.optJSONArray(collection).optJSONObject(index));
    }

    /** Replace a whole record. Use patch for concurrent edits to an existing recording. */
    public synchronized void put(String collection, JSONObject value) {
        JSONArray operations = new JSONArray();
        operations.put(json("type", "put", "collection", collection, "value", value));
        batch(operations);
    }

    /** Read/merge/write under the same lock; a service checkpoint cannot overwrite UI edits. */
    public synchronized void patch(String collection, String id, JSONObject fields) {
        JSONObject current = get(collection, id);
        if (current == null) throw new IllegalArgumentException("找不到记录 " + id);
        try {
            java.util.Iterator<String> names = fields.keys();
            while (names.hasNext()) {
                String key = names.next();
                if ("id".equals(key) && !id.equals(fields.optString(key))) throw new IllegalArgumentException("不能修改记录 ID");
                current.put(key, fields.get(key));
            }
        } catch (JSONException error) { throw new IllegalArgumentException(error); }
        put(collection, current);
    }

    public synchronized void createRecording(JSONObject value) { put("recordings", value); }
    public synchronized void updateRecording(String id, JSONObject fields) { patch("recordings", id, fields); }
    public synchronized void updateRecording(JSONObject value) { put("recordings", value); }

    public synchronized void remove(String collection, String id) {
        batch(new JSONArray().put(json("type", "remove", "collection", collection, "id", id)));
    }

    /** Applies {type, collection (or store), value/id} operations in one AtomicFile commit. */
    public synchronized void batch(JSONArray operations) {
        JSONObject next = copyObject(state);
        try {
            for (int i = 0; i < operations.length(); i++) {
                JSONObject operation = operations.getJSONObject(i);
                String collection = operation.optString("collection", operation.optString("store"));
                checkCollection(collection);
                JSONArray values = next.getJSONArray(collection);
                if ("put".equals(operation.getString("type"))) {
                    JSONObject value = copyObject(operation.getJSONObject("value"));
                    String id = value.getString("id");
                    checkId(id);
                    int index = indexOf(values, id);
                    if (index < 0) values.put(value); else values.put(index, value);
                } else if ("remove".equals(operation.getString("type"))) {
                    String id = operation.getString("id");
                    int index = indexOf(values, id);
                    if (index >= 0) values.remove(index);
                } else throw new IllegalArgumentException("不支持的存储操作");
            }
            writeState(next);
            state = next;
            cleanupRevision++;
        } catch (JSONException error) { throw new IllegalArgumentException("无效的数据操作", error); }
    }

    public File dataRoot() { return root; }

    /** Register before reading input metadata; clear in finally after all file IO. */
    public synchronized void beginActivity(String key) {
        if (key == null || key.isEmpty() || !activeOperations.add(key))
            throw new IllegalStateException("该处理任务正在执行");
        cleanupRevision++;
    }
    public synchronized void endActivity(String key) {
        if (activeOperations.remove(key)) cleanupRevision++;
    }
    synchronized void assertCleanupIdle() {
        if (!activeOperations.isEmpty()) throw new IllegalStateException("请先等待拍摄、导入导出或字幕处理完成");
        for (String collection : Arrays.asList("recordings", "videos", "transcripts")) {
            JSONArray rows = state.optJSONArray(collection);
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String status = row.optString("status");
                if (Arrays.asList("recording", "paused", "saving", "uploading", "querying").contains(status))
                    throw new IllegalStateException("请先结束录音、视频或正在执行的字幕任务");
            }
        }
    }
    synchronized JSONObject cleanupSnapshot() { return copyObject(state); }
    synchronized long cleanupRevision() { return cleanupRevision; }
    synchronized void commitCleanup(JSONObject next) {
        writeState(next);
        state = copyObject(next);
        cleanupRevision++;
    }
    File cleanupFilesRoot() { return filesRoot; }
    File cleanupCacheRoot() { return cacheRoot; }

    public synchronized File photoFile(String id) {
        JSONObject slide = get("slides", id);
        return mediaFile("slides", id, slide == null ? "image/jpeg" : slide.optString("mime", "image/jpeg"));
    }

    public synchronized File audioFile(String id) {
        JSONObject recording = get("recordings", id);
        return mediaFile("recordings", id, recording == null ? "audio/wav" : recording.optString("mime", "audio/wav"));
    }

    public synchronized File videoFile(String id) { return mediaFile("videos", id, "video/mp4"); }

    /** Derived media always lives beside its original and never replaces it. */
    public synchronized File processedPhotoFile(String id) {
        return new File(root, "media/slides/" + hexId(id) + ".ppt.jpg");
    }
    public synchronized File enhancedAudioFile(String id) {
        return new File(root, "media/recordings/" + hexId(id) + ".enhanced.wav");
    }

    public File mediaFile(String kind, String id, String mime) {
        if (!"slides".equals(kind) && !"recordings".equals(kind) && !"videos".equals(kind)) throw new IllegalArgumentException("未知媒体类型");
        if ("videos".equals(kind) && !"video/mp4".equals(mime)) throw new IllegalArgumentException("视频必须为 MP4 格式");
        checkId(id);
        return new File(root, "media/" + kind + "/" + hexId(id) + "." + extension(mime));
    }

    public static String newId() { return UUID.randomUUID().toString(); }

    public static JSONObject json(Object... pairs) {
        JSONObject value = new JSONObject();
        if (pairs.length % 2 != 0) throw new IllegalArgumentException("JSON字段必须成对");
        try {
            for (int i = 0; i < pairs.length; i += 2) value.put(String.valueOf(pairs[i]), pairs[i + 1] == null ? JSONObject.NULL : pairs[i + 1]);
        } catch (JSONException error) { throw new IllegalArgumentException(error); }
        return value;
    }

    public static String hexId(String id) {
        checkId(id);
        StringBuilder value = new StringBuilder();
        for (byte b : id.getBytes(StandardCharsets.UTF_8)) value.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return value.toString();
    }

    public static String extension(String mime) {
        String base = mime == null ? "" : mime.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
        switch (base) {
            case "image/jpeg": return "jpg";
            case "image/png": return "png";
            case "image/webp": return "webp";
            case "image/gif": return "gif";
            case "image/avif": return "avif";
            case "image/bmp": return "bmp";
            case "image/heic": return "heic";
            case "image/heif": return "heif";
            case "audio/webm": case "video/webm": return "webm";
            case "audio/ogg": return "ogg";
            case "audio/mp4": return "m4a";
            case "video/mp4": return "mp4";
            case "audio/mpeg": return "mp3";
            case "audio/wav": case "audio/x-wav": return "wav";
            case "audio/aac": return "aac";
            default: throw new IllegalArgumentException("不支持的媒体格式 " + base);
        }
    }

    private void writeState(JSONObject next) {
        FileOutputStream output = null;
        try {
            output = metadata.startWrite();
            output.write(next.toString().getBytes(StandardCharsets.UTF_8));
            output.flush();
            output.getFD().sync();
            metadata.finishWrite(output);
        } catch (IOException error) {
            if (output != null) metadata.failWrite(output);
            throw new IllegalStateException("保存失败，请检查可用存储空间", error);
        }
    }

    /** Executed once before any recording service is started in a fresh process. */
    private void recoverInterruptedRecordings() throws JSONException {
        JSONArray recordings = state.getJSONArray("recordings");
        boolean changed = false;
        for (int i = 0; i < recordings.length(); i++) {
            JSONObject recording = recordings.getJSONObject(i);
            String status = recording.optString("status");
            if (!"recording".equals(status) && !"paused".equals(status)) continue;
            File audio = audioFile(recording.getString("id"));
            if ("wav".equals(extension(recording.optString("mime", "audio/wav"))) && audio.length() >= 44) {
                try {
                    long duration = repairPcmWav(audio);
                    recording.put("durationMs", duration);
                    recording.put("persistedMs", duration);
                    recording.put("elapsedMs", duration);
                    recording.put("frames", Math.max(0, audio.length() - 44) / Math.max(1, recording.optInt("channels", 1) * recording.optInt("bitsPerSample", 16) / 8));
                    recording.put("chunkCount", audio.length() > 44 ? 1 : 0);
                } catch (IOException error) {
                    recording.put("recoveryError", "音频头修复失败，原始文件已保留");
                }
            } else recording.put("chunkCount", audio.length() > 0 ? 1 : 0);
            recording.put("status", "interrupted");
            recording.put("state", "interrupted");
            recording.put("interruptionReason", "上次录音因应用或系统停止而中断，已保留写入的音频");
            recording.put("endedAt", System.currentTimeMillis());
            changed = true;
        }
        if (changed) writeState(state);
    }

    /** Never promote an unfinished MP4 to complete: keep both final and pending bytes for recovery. */
    private void recoverInterruptedVideos() throws JSONException {
        JSONArray videos = state.getJSONArray("videos");
        boolean changed = false;
        for (int i = 0; i < videos.length(); i++) {
            JSONObject video = videos.getJSONObject(i);
            String status = video.optString("status");
            if (!"recording".equals(status) && !"saving".equals(status)) continue;
            video.put("status", "interrupted");
            video.put("interruptionReason", "上次视频因应用或系统停止而中断，已保留落盘文件；未完成文件可能无法播放");
            video.put("endedAt", System.currentTimeMillis());
            changed = true;
        }
        if (changed) writeState(state);
    }

    private void recoverInterruptedTranscripts() throws JSONException {
        JSONArray transcripts = state.getJSONArray("transcripts");
        boolean changed = false;
        for (int i = 0; i < transcripts.length(); i++) {
            JSONObject value = transcripts.getJSONObject(i);
            if (!"uploading".equals(value.optString("status"))) continue;
            // A persisted order can be queried after restart; an uncertain upload is never repeated automatically.
            value.put("status", "interrupted");
            value.put("error", "上次字幕任务因应用停止而中断；如已取得订单，可继续查询。未取得订单时请先在讯飞控制台确认，避免重复计费。");
            changed = true;
        }
        if (changed) writeState(state);
    }

    /** Rebuilds lengths from actual complete PCM frames; never trusts a stale WAV header. */
    static long repairPcmWav(File file) throws IOException {
        try (RandomAccessFile audio = new RandomAccessFile(file, "rw")) {
            byte[] header = new byte[44];
            audio.readFully(header);
            if (!ascii(header, 0, 4).equals("RIFF") || !ascii(header, 8, 4).equals("WAVE")
                    || !ascii(header, 12, 4).equals("fmt ") || !ascii(header, 36, 4).equals("data")
                    || u16(header, 20) != 1 || u32(header, 16) != 16) throw new IOException("不是标准PCM WAV");
            int channels = u16(header, 22), bits = u16(header, 34);
            long rate = u32(header, 24);
            if (channels < 1 || channels > 8 || bits < 8 || bits > 32 || bits % 8 != 0 || rate < 8000 || rate > 384000) throw new IOException("无效PCM参数");
            int frameBytes = channels * bits / 8;
            long dataBytes = Math.max(0, audio.length() - 44) / frameBytes * frameBytes;
            if (dataBytes > 0xffffffffL - 36) throw new IOException("WAV文件过大");
            audio.setLength(44 + dataBytes);
            audio.seek(4); writeU32(audio, 36 + dataBytes);
            audio.seek(40); writeU32(audio, dataBytes);
            audio.getFD().sync();
            return dataBytes / frameBytes * 1000L / rate;
        }
    }

    private static String ascii(byte[] bytes, int start, int length) { return new String(bytes, start, length, StandardCharsets.US_ASCII); }
    private static int u16(byte[] bytes, int offset) { return (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8); }
    private static long u32(byte[] bytes, int offset) { return (bytes[offset] & 255L) | ((bytes[offset + 1] & 255L) << 8) | ((bytes[offset + 2] & 255L) << 16) | ((bytes[offset + 3] & 255L) << 24); }
    private static void writeU32(RandomAccessFile file, long value) throws IOException { for (int i = 0; i < 4; i++) file.write((int) (value >>> (i * 8)) & 255); }
    private static void ensureDirectory(File directory) { if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("无法创建本地数据目录"); }
    private static void checkCollection(String collection) { if (!COLLECTIONS.contains(collection)) throw new IllegalArgumentException("未知数据集合 " + collection); }
    private static void checkId(String id) {
        if (id == null || id.isEmpty() || id.length() > 256) throw new IllegalArgumentException("无效记录 ID");
        for (int i = 0; i < id.length(); i++) if (id.charAt(i) < 32 || id.charAt(i) == 127) throw new IllegalArgumentException("无效记录 ID");
    }
    private static int indexOf(JSONArray values, String id) {
        for (int i = 0; i < values.length(); i++) if (values.optJSONObject(i) != null && id.equals(values.optJSONObject(i).optString("id"))) return i;
        return -1;
    }
    static JSONObject copyObject(JSONObject value) { try { return new JSONObject(value.toString()); } catch (JSONException error) { throw new IllegalArgumentException(error); } }
    private static JSONArray copyArray(JSONArray value) { try { return new JSONArray(value.toString()); } catch (JSONException error) { throw new IllegalArgumentException(error); } }
}
