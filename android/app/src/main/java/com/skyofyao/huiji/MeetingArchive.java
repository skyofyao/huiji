package com.skyofyao.huiji;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.zip.CRC32;

/** Portable, uncompressed ZIP archives shared with the original web app. */
public final class MeetingArchive {
    public static final long MAX_ARCHIVE_BYTES = 2L * 1024 * 1024 * 1024 - 1;
    private static final long MAX_MANIFEST_BYTES = 16L * 1024 * 1024;
    private static final int MAX_FILES = 20000;
    private static final long MAX_DURATION_MS = 30L * 24 * 3600000;
    private final NativeStore store;

    public MeetingArchive(NativeStore store) { this.store = store; }
    public static void exportMeeting(Context context, String meetingId, OutputStream output) throws IOException {
        new MeetingArchive(NativeStore.get(context)).exportMeeting(meetingId, output);
    }
    public static void exportTalk(Context context, String talkId, OutputStream output) throws IOException {
        new MeetingArchive(NativeStore.get(context)).exportTalk(talkId, output);
    }
    public static JSONObject importMeeting(Context context, InputStream input) throws IOException {
        return new MeetingArchive(NativeStore.get(context)).importMeeting(input);
    }

    /** The caller owns the SAF stream. Stop an active recording before invoking this method. */
    public void exportMeeting(String meetingId, OutputStream output) throws IOException {
        exportScope(meetingId, null, output);
    }

    /** One report and only that report's media and notes; video archives use version 2. */
    public void exportTalk(String talkId, OutputStream output) throws IOException {
        require(talkId != null && !talkId.isEmpty(), "请先选择一场报告");
        exportScope(null, talkId, output);
    }

    private void exportScope(String meetingId, String talkId, OutputStream output) throws IOException {
        File work = new File(store.dataRoot(), ".export-" + NativeStore.newId());
        if (!work.mkdirs()) throw new IOException("无法创建导出临时目录");
        try {
            JSONObject source;
            synchronized (store) {
                JSONObject talk = talkId == null ? null : store.get("talks", talkId);
                if (talkId != null) {
                    require(talk != null, "找不到此报告，请重新选择后导出");
                    meetingId = talk.getString("meetingId");
                }
                require(meetingId != null && !meetingId.isEmpty(), "请先选择会议");
                JSONObject meeting = store.get("meetings", meetingId);
                require(meeting != null, "找不到此会议");
                source = NativeStore.json("format", "meeting-capture", "version", 1, "meeting", meeting,
                        "talks", talk == null ? selected("talks", meetingId, null) : new JSONArray().put(talk),
                        "slides", selected("slides", meetingId, talkId),
                        "recordings", selected("recordings", meetingId, talkId), "videos", selected("videos", meetingId, talkId),
                        "marks", selected("marks", meetingId, talkId),
                        "transcripts", completedTranscripts(meetingId, talkId));
                JSONArray videos = source.getJSONArray("videos");
                if (videos.length() > 0) source.put("version", 2);
                for (int i = 0; i < videos.length(); i++) {
                    JSONObject video = videos.getJSONObject(i);
                    require(!Arrays.asList("recording", "saving").contains(video.optString("status"))
                            && !"pending".equals(video.optString("muxStatus")),
                            "请先结束视频并等待保存；未完成的中断视频请先删除后再导出" + recordLabel(video));
                    normalizeLocalAudioReference(video);
                    video.put("file", mediaPath("videos", video));
                }
                JSONArray recordings = source.getJSONArray("recordings");
                for (int i = 0; i < recordings.length(); i++) {
                    JSONObject recording = recordings.getJSONObject(i);
                    String status = recording.optString("status");
                    require(!"recording".equals(status) && !"paused".equals(status) && !"saving".equals(status), "请先结束此报告的录音，再导出 ZIP");
                    // Older native builds called the terminal state completed.
                    if ("completed".equals(status)) recording.put("status", "complete");
                    if ("error".equals(status)) recording.put("status", "interrupted");
                    recording.put("chunkCount", recording.optInt("chunkCount") > 0 ? 1 : 0);
                    if (recording.getInt("chunkCount") == 0) {
                        recording.put("status", "interrupted");
                        recording.put("durationMs", 0);
                    }
                    recording.put("file", mediaPath("recordings", recording));
                }
                JSONArray slides = source.getJSONArray("slides");
                for (int i = 0; i < slides.length(); i++) {
                    JSONObject slide = slides.getJSONObject(i);
                    normalizeLocalAudioReference(slide);
                    if (!slide.isNull("timeMatch")) normalizeLocalAudioReference(slide.getJSONObject("timeMatch"));
                    slide.put("file", mediaPath("slides", slide));
                }
                JSONArray marks = source.getJSONArray("marks");
                for (int i = 0; i < marks.length(); i++) normalizeLocalAudioReference(marks.getJSONObject(i));
                ArchivePostprocess.addExportPaths(source);
            }
            JSONObject manifest = validateManifest(source);
            List<WriteEntry> media = new ArrayList<>();
            for (String kind : Arrays.asList("slides", "recordings", "videos")) {
                JSONArray values = manifest.getJSONArray(kind);
                for (int i = 0; i < values.length(); i++) {
                    JSONObject value = values.getJSONObject(i);
                    File original = store.mediaFile(kind, value.getString("id"), value.getString("mime"));
                    File copy = new File(work, Integer.toString(media.size()));
                    require(original.isFile() || ("recordings".equals(kind) && value.getInt("chunkCount") == 0), "媒体文件缺失，导出已停止");
                    if ("recordings".equals(kind) && value.getInt("chunkCount") == 0) syncBytes(copy, new byte[0]);
                    else if (original.isFile()) copyFile(original, copy, MAX_ARCHIVE_BYTES);
                    else syncBytes(copy, new byte[0]);
                    if ("slides".equals(kind)) validateImage(copy, value.getString("mime"));
                    else if ("videos".equals(kind)) validateVideo(copy);
                    else validateAudio(copy, value.getString("mime"), value.getInt("chunkCount"));
                    media.add(new WriteEntry(value.getString("file"), copy));
                }
            }
            for (int i = 0; i < manifest.getJSONArray("slides").length(); i++) {
                JSONObject slide=manifest.getJSONArray("slides").getJSONObject(i);
                if(!slide.isNull("pptCrop")) {
                    File derived=store.processedPhotoFile(slide.getString("id")), copy=new File(work,Integer.toString(media.size()));
                    require(derived.isFile(),"PPT 裁剪图缺失，请重新裁剪后导出"); copyFile(derived,copy,100L*1024*1024); validateDerivedJpeg(copy);
                    media.add(new WriteEntry(slide.getJSONObject("pptCrop").getString("file"),copy));
                }
            }
            for (int i = 0; i < manifest.getJSONArray("recordings").length(); i++) {
                JSONObject recording=manifest.getJSONArray("recordings").getJSONObject(i);
                if(!recording.isNull("enhancement")) {
                    File derived=store.enhancedAudioFile(recording.getString("id")), copy=new File(work,Integer.toString(media.size()));
                    require(derived.isFile(),"增强音频缺失，请重新增强后导出"); copyFile(derived,copy,MAX_ARCHIVE_BYTES);
                    File original=null;for(WriteEntry entry:media)if(entry.name.equals(recording.getString("file")))original=entry.file;
                    require(original!=null,"增强音频缺少原录音");
                    ArchivePostprocess.validateWavPair(filePrefix(original,44),original.length(),filePrefix(copy,44),copy.length(),recording);
                    media.add(new WriteEntry(recording.getJSONObject("enhancement").getString("file"),copy));
                }
            }
            for(int i=0;i<manifest.getJSONArray("transcripts").length();i++) {
                JSONObject transcript=manifest.getJSONArray("transcripts").getJSONObject(i);
                for(String format:Arrays.asList("srt","vtt","txt")) {
                    byte[] bytes=subtitle(transcript,format).getBytes(StandardCharsets.UTF_8);
                    require(bytes.length<=64L*1024*1024,"字幕文件超过64MB，请拆分报告后导出");
                    media.add(new WriteEntry(transcript.getJSONObject("files").getString(format),bytes));
                }
            }
            manifest.put("exportedAt", System.currentTimeMillis());
            byte[] manifestBytes = manifest.toString(2).getBytes(StandardCharsets.UTF_8);
            require(manifestBytes.length <= MAX_MANIFEST_BYTES, "会议文字内容过多，请拆分会议后重试");
            List<WriteEntry> entries = new ArrayList<>();
            entries.add(new WriteEntry("manifest.json", manifestBytes));
            entries.add(new WriteEntry("summary.md", renderSummary(manifest).getBytes(StandardCharsets.UTF_8)));
            entries.add(new WriteEntry("index.html", renderReader(manifest).getBytes(StandardCharsets.UTF_8)));
            entries.addAll(media);
            writeStoredZip(output, entries);
        } catch (JSONException | IllegalArgumentException error) {
            throw new IOException("会议内容不完整：" + error.getMessage(), error);
        } finally { deleteWork(work); }
    }

    /** Validates the complete input before adding fresh IDs in one metadata transaction. */
    public JSONObject importMeeting(InputStream input) throws IOException {
        File work = new File(store.dataRoot(), ".import-" + NativeStore.newId());
        if (!work.mkdirs()) throw new IOException("无法创建导入临时目录");
        List<File> installed = new ArrayList<>();
        boolean committed = false;
        try {
            File zip = new File(work, "archive.zip");
            try (FileOutputStream out = new FileOutputStream(zip)) {
                copyLimited(input, out, MAX_ARCHIVE_BYTES);
                out.getFD().sync();
            }
            try (StoredZip archive = new StoredZip(zip)) {
                ReadEntry manifestEntry = archive.files.get("manifest.json");
                require(manifestEntry != null && manifestEntry.size <= MAX_MANIFEST_BYTES, "归档缺少有效会议清单");
                JSONObject manifest;
                try { manifest = validateManifest(new JSONObject(decodeUtf8(archive.bytes(manifestEntry, MAX_MANIFEST_BYTES)))); }
                catch (JSONException | IllegalArgumentException error) { throw new IOException("会议清单无效：" + error.getMessage(), error); }
                Set<String> expected = new HashSet<>(Arrays.asList("manifest.json", "summary.md", "index.html"));
                for (String kind : Arrays.asList("slides", "recordings", "videos")) {
                    JSONArray values = manifest.getJSONArray(kind);
                    for (int i = 0; i < values.length(); i++) expected.add(values.getJSONObject(i).getString("file"));
                }
                for(String collection:Arrays.asList("slides","recordings")) {
                    JSONArray values=manifest.getJSONArray(collection); String feature="slides".equals(collection)?"pptCrop":"enhancement";
                    for(int i=0;i<values.length();i++)if(!values.getJSONObject(i).isNull(feature))expected.add(values.getJSONObject(i).getJSONObject(feature).getString("file"));
                }
                for(int i=0;i<manifest.getJSONArray("transcripts").length();i++)for(String format:Arrays.asList("srt","vtt","txt"))expected.add(manifest.getJSONArray("transcripts").getJSONObject(i).getJSONObject("files").getString(format));
                require(archive.files.keySet().equals(expected), "归档媒体文件缺失或包含未声明的文件");
                require(archive.files.get("summary.md").size <= MAX_MANIFEST_BYTES && archive.files.get("index.html").size <= 64L * 1024 * 1024, "归档阅读文件过大");
                // All CRCs were checked by StoredZip. Check content signatures before installing.
                for (String kind : Arrays.asList("slides", "recordings", "videos")) {
                    JSONArray values = manifest.getJSONArray(kind);
                    for (int i = 0; i < values.length(); i++) {
                        JSONObject value = values.getJSONObject(i);
                        ReadEntry entry = archive.files.get(value.getString("file"));
                        byte[] prefix = archive.prefix(entry, 32);
                        if ("slides".equals(kind)) validateImage(prefix, entry.size, value.getString("mime"));
                        else if ("videos".equals(kind)) validateVideo(archive.input, entry.dataOffset, entry.size);
                        else validateAudio(prefix, entry.size, value.getString("mime"), value.getInt("chunkCount"));
                    }
                }
                for(int i=0;i<manifest.getJSONArray("slides").length();i++) {
                    JSONObject value=manifest.getJSONArray("slides").getJSONObject(i); if(value.isNull("pptCrop"))continue;
                    ReadEntry e=archive.files.get(value.getJSONObject("pptCrop").getString("file"));
                    validateImage(archive.prefix(e,32),e.size,"image/jpeg"); archive.input.seek(e.dataOffset+e.size-2); require(archive.input.readUnsignedByte()==255 && archive.input.readUnsignedByte()==217,"PPT 裁剪 JPEG 不完整");
                }
                for(int i=0;i<manifest.getJSONArray("recordings").length();i++) {
                    JSONObject value=manifest.getJSONArray("recordings").getJSONObject(i); if(value.isNull("enhancement"))continue;
                    ReadEntry a=archive.files.get(value.getString("file")), b=archive.files.get(value.getJSONObject("enhancement").getString("file"));
                    ArchivePostprocess.validateWavPair(archive.prefix(a,44),a.size,archive.prefix(b,44),b.size,value);
                }
                for(int i=0;i<manifest.getJSONArray("transcripts").length();i++) {
                    JSONObject value=manifest.getJSONArray("transcripts").getJSONObject(i);
                    for(String format:Arrays.asList("srt","vtt","txt")) require(decodeUtf8(archive.bytes(archive.files.get(value.getJSONObject("files").getString(format)),64L*1024*1024)).equals(subtitle(value,format)),"字幕文件与清单内容不一致");
                }
                Map<String, String> remap = new HashMap<>();
                remap.put(manifest.getJSONObject("meeting").getString("id"), NativeStore.newId());
                for (String collection : Arrays.asList("talks", "slides", "recordings", "videos", "marks", "transcripts")) {
                    JSONArray values = manifest.getJSONArray(collection);
                    for (int i = 0; i < values.length(); i++) remap.put(values.getJSONObject(i).getString("id"), NativeStore.newId());
                }
                String meetingId = remap.get(manifest.getJSONObject("meeting").getString("id"));
                JSONArray operations = new JSONArray();
                JSONObject meeting = NativeStore.copyObject(manifest.getJSONObject("meeting"));
                meeting.put("id", meetingId);
                operations.put(NativeStore.json("type", "put", "collection", "meetings", "value", meeting));
                for (String collection : Arrays.asList("talks", "recordings", "slides", "videos", "marks", "transcripts")) {
                    JSONArray values = manifest.getJSONArray(collection);
                    for (int i = 0; i < values.length(); i++) {
                        JSONObject value = NativeStore.copyObject(values.getJSONObject(i));
                        String oldId = value.getString("id");
                        value.put("id", remap.get(oldId));
                        value.put("meetingId", meetingId);
                        if (value.has("talkId")) value.put("talkId", remap.get(value.getString("talkId")));
                        if (!value.isNull("recordingId")) value.put("recordingId", remap.get(value.getString("recordingId")));
                        if (!value.isNull("timeMatch")) {
                            JSONObject match = value.getJSONObject("timeMatch");
                            if (!match.isNull("recordingId")) match.put("recordingId", remap.get(match.getString("recordingId")));
                        }
                        if ("recordings".equals(collection) || "slides".equals(collection) || "videos".equals(collection)) {
                            String archivePath = value.getString("file");
                            value.remove("file");
                            File target = store.mediaFile(collection, value.getString("id"), value.getString("mime"));
                            require(!target.exists(), "导入目标已存在，请重试");
                            installed.add(target);
                            try (FileOutputStream out = new FileOutputStream(target)) {
                                archive.copyTo(archive.files.get(archivePath), out);
                                out.getFD().sync();
                            }
                            if ("recordings".equals(collection)) {
                                String status = value.optString("status");
                                if ("recording".equals(status) || "paused".equals(status)) {
                                    value.put("status", "interrupted");
                                    value.put("interruptionReason", "从归档恢复的录音，已保留全部音频");
                                }
                                value.put("state", value.optString("status"));
                            }
                        }
                        String feature="slides".equals(collection)?"pptCrop":"recordings".equals(collection)?"enhancement":null;
                        if(feature!=null && !value.isNull(feature)) {
                            JSONObject derived=value.getJSONObject(feature); String path=derived.getString("file"); derived.remove("file");
                            File target="slides".equals(collection)?store.processedPhotoFile(value.getString("id")):store.enhancedAudioFile(value.getString("id"));
                            require(!target.exists(),"派生文件导入目标已存在"); installed.add(target);
                            try(FileOutputStream out=new FileOutputStream(target)){archive.copyTo(archive.files.get(path),out);out.getFD().sync();}
                        }
                        if("transcripts".equals(collection))value.remove("files");
                        operations.put(NativeStore.json("type", "put", "collection", collection, "value", value));
                    }
                }
                store.batch(operations);
                committed = true;
                return NativeStore.json("meetingId", meetingId, "slideCount", manifest.getJSONArray("slides").length(), "videoCount", manifest.getJSONArray("videos").length());
            }
        } catch (JSONException | IllegalArgumentException error) {
            throw new IOException("会议归档无效：" + error.getMessage(), error);
        } finally {
            if (!committed) for (File file : installed) if (file.exists()) file.delete();
            deleteWork(work);
        }
    }

    private JSONArray selected(String collection, String meetingId, String talkId) {
        JSONArray result = new JSONArray(), values = store.all(collection);
        for (int i = 0; i < values.length(); i++) {
            JSONObject value = values.optJSONObject(i);
            if (value != null && meetingId.equals(value.optString("meetingId"))
                    && (talkId == null || talkId.equals(value.optString("talkId")))) result.put(value);
        }
        return result;
    }

    /** Only local legacy blank optional links are repaired; imported archives remain strict. */
    private static void normalizeLocalAudioReference(JSONObject value) throws IOException, JSONException {
        Object reference = value.opt("recordingId");
        if (!(reference instanceof String) || !((String) reference).isEmpty()) return;
        Object offset = value.opt("audioOffsetMs");
        require((offset == null || offset == JSONObject.NULL || offset instanceof Number && ((Number) offset).doubleValue() == 0)
                && !value.optBoolean("matched"), "存在缺少录音 ID 的讲解位置，请先为该页重新选择录音" + recordLabel(value));
        value.put("recordingId", JSONObject.NULL).put("audioOffsetMs", JSONObject.NULL);
    }

    /** Keep the web archive's documented schema, rather than copying native-only fields. */
    public static JSONObject validateManifest(JSONObject input) throws IOException, JSONException {
        require("meeting-capture".equals(input.optString("format")) && input.opt("version") instanceof Number
                && (((Number)input.get("version")).doubleValue() == 1 || ((Number)input.get("version")).doubleValue() == 2 || ((Number)input.get("version")).doubleValue() == 3), "归档版本不受支持");
        int version = input.getInt("version");
        JSONArray rawVideos = input.has("videos") ? array(input, "videos", 2000) : new JSONArray();
        require(version < 2 || input.has("videos"), "视频归档缺少视频清单");
        require(version != 1 || rawVideos.length() == 0, "版本 1 归档不能包含视频，请使用新版重新导出");
        JSONArray rawTranscripts=input.has("transcripts")?array(input,"transcripts",2000):new JSONArray();
        require(version>=3 || rawTranscripts.length()==0,"旧版本归档不能包含字幕，请使用新版重新导出");
        JSONObject rawMeeting = input.getJSONObject("meeting");
        JSONObject meeting = new JSONObject();
        copyId(rawMeeting, meeting, "id");
        copyString(rawMeeting, meeting, "title", 1000);
        copyString(rawMeeting, meeting, "date", 64);
        require(meeting.getString("date").isEmpty() || validDate(meeting.getString("date")), "会议日期无效");
        copyString(rawMeeting, meeting, "location", 2000);
        copyTimestamp(rawMeeting, meeting, "createdAt", false);
        copyTimestamp(rawMeeting, meeting, "updatedAt", false);
        final String meetingId = meeting.getString("id");
        Set<String> ids = new HashSet<>(); ids.add(meetingId);
        Set<String> talkIds = new HashSet<>();
        Set<String> mediaPaths = new HashSet<>(Arrays.asList("manifest.json", "summary.md", "index.html"));
        JSONArray talks = new JSONArray();
        JSONArray rawTalks = array(input, "talks", 2000);
        for (int i = 0; i < rawTalks.length(); i++) {
            JSONObject raw = rawTalks.getJSONObject(i), value = baseRecord(raw, meetingId, ids);
            copyString(raw, value, "title", 2000); copyString(raw, value, "speaker", 1000);
            copyString(raw, value, "tags", 10000); copyString(raw, value, "notes", 2000000);
            copyTimestamp(raw, value, "createdAt", false);
            talks.put(value); talkIds.add(value.getString("id"));
        }
        JSONArray recordings = new JSONArray();
        Map<String, JSONObject> recordingMap = new HashMap<>();
        JSONArray rawRecordings = array(input, "recordings", 2000);
        for (int i = 0; i < rawRecordings.length(); i++) {
            JSONObject raw = rawRecordings.getJSONObject(i), value = baseRecord(raw, meetingId, ids);
            copyTalk(raw, value, talkIds); copyString(raw, value, "name", 2000);
            copyMime(raw, value, "recordings");
            copyTimestamp(raw, value, "startedAt", false); copyTimestamp(raw, value, "endedAt", true);
            copyNumber(raw, value, "durationMs", 0, MAX_DURATION_MS, false);
            copyString(raw, value, "status", 100);
            require(Arrays.asList("recording", "paused", "complete", "interrupted").contains(value.getString("status")), "录音状态无效");
            copyNumber(raw, value, "chunkCount", 0, 1, true);
            require(value.getInt("chunkCount") > 0 || "interrupted".equals(value.getString("status")), "无音频的录音必须标记为中断");
            copyRecordingTiming(raw, value);
            if(!raw.isNull("enhancement")) {require(version>=3,"旧版本归档不能包含增强音频");value.put("enhancement",ArchivePostprocess.enhancement(raw.getJSONObject("enhancement"),value.getString("id"),mediaPaths));require(value.getInt("chunkCount")>0,"增强音频缺少原录音");}
            copyFile(raw, value, "recordings", mediaPaths);
            recordings.put(value); recordingMap.put(value.getString("id"), value);
        }
        JSONArray videos = new JSONArray();
        for (int i = 0; i < rawVideos.length(); i++) {
            JSONObject raw = rawVideos.getJSONObject(i), value = baseRecord(raw, meetingId, ids);
            copyTalk(raw, value, talkIds); copyString(raw, value, "filename", 2000); copyMime(raw, value, "videos");
            copyTimestamp(raw, value, "createdAt", false); copyTimestamp(raw, value, "startedAt", false); copyTimestamp(raw, value, "endedAt", true);
            copyNumber(raw, value, "durationMs", 0, MAX_DURATION_MS, false);
            copyNumber(raw, value, "width", 0, 16384, true); copyNumber(raw, value, "height", 0, 16384, true);
            copyNumber(raw, value, "rotation", 0, 270, true); require(value.getInt("rotation") % 90 == 0, "视频旋转无效");
            copyString(raw, value, "status", 100); require(Arrays.asList("complete", "interrupted").contains(value.getString("status")), "视频尚未保存完成");
            copyString(raw, value, "muxStatus", 100); require(Arrays.asList("embedded", "failed", "silent").contains(value.getString("muxStatus")), "视频声音尚未保存完成");
            copyBoolean(raw, value, "hasAudio");
            require(value.getBoolean("hasAudio") == "embedded".equals(value.getString("muxStatus")), "视频声音状态不一致");
            copyAudioReference(raw, value, recordingMap);
            long start = copyNanoseconds(raw, value, "videoStartBootTimeNs", false);
            long end = copyNanoseconds(raw, value, "videoEndBootTimeNs", true);
            require(end < 0 || end >= start, "视频采集时间顺序无效");
            copyString(raw, value, "alignmentSource", 100); require("start_estimate".equals(value.getString("alignmentSource")), "视频对齐来源无效");
            copyString(raw, value, "error", 2000); copyString(raw, value, "note", 2000000);
            if (!raw.isNull("audioHasGaps")) copyBoolean(raw, value, "audioHasGaps");
            copyFile(raw, value, "videos", mediaPaths); videos.put(value);
        }
        JSONArray slides = new JSONArray(), rawSlides = array(input, "slides", 15000);
        for (int i = 0; i < rawSlides.length(); i++) {
            JSONObject raw = rawSlides.getJSONObject(i), value = baseRecord(raw, meetingId, ids);
            copyTalk(raw, value, talkIds); copyTimestamp(raw, value, "createdAt", false); copyTimestamp(raw, value, "capturedAt", true);
            copyString(raw, value, "filename", 2000); copyMime(raw, value, "slides"); copyString(raw, value, "note", 2000000);
            require(raw.get("important") instanceof Boolean && raw.get("question") instanceof Boolean, "照片标记无效");
            value.put("important", raw.getBoolean("important")); value.put("question", raw.getBoolean("question"));
            copyNumber(raw, value, "order", -1000000000, 1000000000, false);
            copyNumber(raw, value, "rotation", 0, 270, true);
            require(value.getInt("rotation") % 90 == 0, "照片旋转无效");
            if (!raw.isNull("source")) {
                copyString(raw, value, "source", 100);
                require(Arrays.asList("camera", "gallery").contains(value.getString("source")), "照片来源无效");
            }
            if (!raw.isNull("alignmentSource")) {
                copyString(raw, value, "alignmentSource", 100);
                require(Arrays.asList("sensor_timestamp", "shutter_estimate", "photo_exif", "photo_exif_offset", "media_store", "system_photo_time", "manual").contains(value.getString("alignmentSource")), "对齐来源无效");
            }
            if (!raw.isNull("captureBootTimeNs")) {
                copyNanoseconds(raw, value, "captureBootTimeNs", false);
            }
            if (!raw.isNull("audioTimestampSource")) copyString(raw, value, "audioTimestampSource", 100);
            copyAudioReference(raw, value, recordingMap);
            copyPhotoTiming(raw, value, recordingMap);
            if(!raw.isNull("pptCrop")) {require(version>=3,"旧版本归档不能包含 PPT 裁剪图");value.put("pptCrop",ArchivePostprocess.crop(raw.getJSONObject("pptCrop"),value.getString("id"),mediaPaths));}
            copyFile(raw, value, "slides", mediaPaths);
            slides.put(value);
        }
        JSONArray marks = new JSONArray(), rawMarks = array(input, "marks", 15000);
        for (int i = 0; i < rawMarks.length(); i++) {
            JSONObject raw = rawMarks.getJSONObject(i), value = baseRecord(raw, meetingId, ids);
            copyTalk(raw, value, talkIds); copyString(raw, value, "type", 100); copyString(raw, value, "text", 2000000);
            copyTimestamp(raw, value, "createdAt", false); copyAudioReference(raw, value, recordingMap);
            marks.put(value);
        }
        JSONArray transcripts=new JSONArray();
        for(int i=0;i<rawTranscripts.length();i++)transcripts.put(ArchivePostprocess.transcript(rawTranscripts.getJSONObject(i),meetingId,ids,talkIds,recordingMap,mediaPaths));
        require(mediaPaths.size() <= MAX_FILES, "归档文件数量过多");
        return NativeStore.json("format", "meeting-capture", "version", version, "meeting", meeting,
                "talks", talks, "recordings", recordings, "videos", videos, "slides", slides, "marks", marks, "transcripts", transcripts);
    }

    private JSONArray completedTranscripts(String meetingId,String talkId) {
        JSONArray out=new JSONArray(), values=selected("transcripts",meetingId,talkId);
        for(int i=0;i<values.length();i++){JSONObject value=values.optJSONObject(i);if(value!=null&&"complete".equals(value.optString("status")))out.put(value);}return out;
    }
    public static String subtitle(JSONObject transcript,String format) throws IOException,JSONException {
        JSONArray segments=transcript.getJSONArray("segments");
        if("srt".equals(format))return SubtitleUtils.toSrt(segments);
        if("vtt".equals(format))return SubtitleUtils.toVtt(segments);
        if("txt".equals(format))return SubtitleUtils.toTxt(segments);
        throw new IOException("不支持的字幕格式");
    }
    private static byte[] filePrefix(File file,int length)throws IOException {
        byte[] bytes=new byte[(int)Math.min(length,file.length())];try(FileInputStream in=new FileInputStream(file)){int p=0,n;while(p<bytes.length&&(n=in.read(bytes,p,bytes.length-p))!=-1)p+=n;}return bytes;
    }
    private static void validateDerivedJpeg(File file)throws IOException {
        validateImage(file,"image/jpeg");require(file.length()>=5,"PPT 裁剪 JPEG 不完整");try(RandomAccessFile in=new RandomAccessFile(file,"r")){in.seek(file.length()-2);require(in.readUnsignedByte()==255&&in.readUnsignedByte()==217,"PPT 裁剪 JPEG 不完整");}
    }

    private static JSONObject baseRecord(JSONObject raw, String meetingId, Set<String> ids) throws IOException, JSONException {
        JSONObject value = new JSONObject(); copyId(raw, value, "id");
        require(ids.add(value.getString("id")), "清单中存在重复记录 ID");
        require(meetingId.equals(raw.get("meetingId")), "记录指向其他会议");
        value.put("meetingId", meetingId); return value;
    }
    private static void copyTalk(JSONObject raw, JSONObject value, Set<String> ids) throws IOException, JSONException {
        copyId(raw, value, "talkId"); require(ids.contains(value.getString("talkId")), "记录引用不存在的报告");
    }
    private static void copyId(JSONObject raw, JSONObject value, String key) throws IOException, JSONException {
        copyString(raw, value, key, 256);
        String id = value.getString(key);
        String error = key + "：记录 ID 无效" + recordLabel(raw);
        require(!id.isEmpty(), error);
        for (int i = 0; i < id.length(); i++) require(id.charAt(i) >= 32 && id.charAt(i) != 127, error);
    }
    private static String recordLabel(JSONObject value) {
        String name = value.optString("filename", value.optString("name", value.optString("title", value.optString("id"))));
        name = name.replaceAll("[\\p{Cntrl}]", " ");
        if (name.length() > 80) name = name.substring(0, 80) + "…";
        return name.isEmpty() ? "" : "（" + name + "）";
    }
    private static void copyString(JSONObject raw, JSONObject value, String key, int max) throws IOException, JSONException {
        Object text = raw.get(key);
        require(text instanceof String && ((String) text).length() <= max && ((String) text).indexOf('\0') < 0, key + " 格式无效");
        value.put(key, text);
    }
    private static void copyNumber(JSONObject raw, JSONObject value, String key, double min, double max, boolean integer) throws IOException, JSONException {
        Object item = raw.get(key); require(item instanceof Number, key + " 不是数字");
        double number = ((Number) item).doubleValue();
        require(!Double.isNaN(number) && !Double.isInfinite(number) && number >= min && number <= max && (!integer || number == Math.rint(number)), key + " 数值无效");
        value.put(key, item);
    }
    private static void copyTimestamp(JSONObject raw, JSONObject value, String key, boolean nullable) throws IOException, JSONException {
        Object timestamp = raw.get(key);
        if (timestamp == JSONObject.NULL && nullable) { value.put(key, JSONObject.NULL); return; }
        if (timestamp instanceof Number) copyNumber(raw, value, key, 0, 8640000000000000D, false);
        else { copyString(raw, value, key, 64); require(validDate(value.getString(key)), key + " 时间无效"); }
    }
    private static boolean validDate(String date) {
        try { java.time.Instant.parse(date); return true; } catch (java.time.format.DateTimeParseException ignored) { }
        try { java.time.OffsetDateTime.parse(date); return true; } catch (java.time.format.DateTimeParseException ignored) { }
        String[] formats = {"yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd"};
        for (String pattern : formats) {
            SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.ROOT);
            format.setTimeZone(TimeZone.getTimeZone("UTC")); format.setLenient(false);
            ParsePosition position = new ParsePosition(0);
            if (format.parse(date, position) != null && position.getIndex() == date.length()) return true;
        }
        return false;
    }
    private static JSONArray array(JSONObject raw, String key, int max) throws IOException, JSONException {
        JSONArray values = raw.getJSONArray(key); require(values.length() <= max, key + " 数量过多"); return values;
    }
    private static void copyMime(JSONObject raw, JSONObject value, String kind) throws IOException, JSONException {
        copyString(raw, value, "mime", 200);
        String mime = value.getString("mime");
        require(!java.util.regex.Pattern.compile("[\\r\\n<>\"']").matcher(mime).find(), "媒体类型无效");
        String base = baseMime(mime);
        require("slides".equals(kind) ? base.startsWith("image/") : "videos".equals(kind) ? mime.equals("video/mp4")
                : (base.startsWith("audio/") || base.equals("video/webm") || base.equals("video/mp4")), "媒体类型不匹配");
        try { NativeStore.extension(mime); } catch (IllegalArgumentException error) { throw new IOException(error.getMessage(), error); }
    }
    private static void copyFile(JSONObject raw, JSONObject value, String kind, Set<String> paths) throws IOException, JSONException {
        copyString(raw, value, "file", 1024); String path = value.getString("file"); safePath(path);
        require(path.equals(mediaPath(kind, value)) && paths.add(path), "媒体路径与记录不匹配");
    }
    private static void copyAudioReference(JSONObject raw, JSONObject value, Map<String, JSONObject> recordings) throws IOException, JSONException {
        if (raw.isNull("recordingId")) {
            require(raw.isNull("audioOffsetMs"), "没有录音不能设置音频位置");
            value.put("recordingId", JSONObject.NULL); value.put("audioOffsetMs", JSONObject.NULL); return;
        }
        copyId(raw, value, "recordingId"); JSONObject recording = recordings.get(value.getString("recordingId"));
        require(recording != null && recording.getString("talkId").equals(value.getString("talkId")), "音频引用无效或不属于此报告");
        if (raw.isNull("audioOffsetMs")) value.put("audioOffsetMs", JSONObject.NULL);
        else copyNumber(raw, value, "audioOffsetMs", 0, MAX_DURATION_MS, false);
    }

    /** Optional version-1 extensions retain clock evidence through native/web backup roundtrips. */
    private static void copyRecordingTiming(JSONObject raw, JSONObject value) throws IOException, JSONException {
        for (String key : Arrays.asList("sampleRate", "channels", "bitsPerSample"))
            if (!raw.isNull(key)) copyNumber(raw, value, key, 1, "sampleRate".equals(key) ? 384000 : 64, true);
        for (String key : Arrays.asList("frames", "persistedMs", "elapsedMs"))
            if (!raw.isNull(key)) copyNumber(raw, value, key, 0, 9007199254740991D, true);
        if (!raw.isNull("timingVersion")) copyNumber(raw, value, "timingVersion", 1, 2, true);
        if (!raw.isNull("timingClock")) {
            copyString(raw, value, "timingClock", 100);
            require("utc_boottime_frames".equals(value.getString("timingClock")), "录音时钟类型无效");
        }
        if (!raw.isNull("segments")) {
            JSONArray source = array(raw, "segments", 20000), segments = new JSONArray();
            long previousEnd = -1;
            for (int i = 0; i < source.length(); i++) {
                JSONObject segment = source.getJSONObject(i), out = new JSONObject();
                for (String key : Arrays.asList("baseFrame", "frames", "anchorFrame")) copyNumber(segment, out, key, 0, 9007199254740991D, true);
                long start = copyNanoseconds(segment, out, "startBootTimeNs", false);
                long end = copyNanoseconds(segment, out, "endBootTimeNs", true);
                copyNanoseconds(segment, out, "anchorBootTimeNs", false);
                require(start >= previousEnd && (end < 0 || end >= start), "录音分段时钟顺序无效");
                require(end >= 0 || i == source.length() - 1, "未结束的录音分段必须位于末尾");
                previousEnd = end;
                copyString(segment, out, "timestampSource", 100);
                require(Arrays.asList("audio_hardware_boottime", "start_estimate").contains(out.getString("timestampSource")), "录音时间依据无效");
                if (!segment.isNull("clockDiscontinuity")) copyBoolean(segment, out, "clockDiscontinuity");
                if (!segment.isNull("wallClockAnchors")) {
                    JSONArray anchors = array(segment, "wallClockAnchors", 200000), copied = new JSONArray();
                    long previousBoot = -1;
                    for (int j = 0; j < anchors.length(); j++) {
                        JSONObject anchor = anchors.getJSONObject(j), item = new JSONObject();
                        long boot = copyNanoseconds(anchor, item, "bootTimeNs", false);
                        require(boot >= start && boot > previousBoot && (end < 0 || boot <= end), "录音时钟锚点顺序无效");
                        previousBoot = boot;
                        copyNumber(anchor, item, "epochMs", 0, 8640000000000000D, true);
                        copyNumber(anchor, item, "frame", 0, 9007199254740991D, true);
                        copied.put(item);
                    }
                    out.put("wallClockAnchors", copied);
                }
                segments.put(out);
            }
            value.put("segments", segments);
        }
        if (!raw.isNull("events")) {
            JSONArray events = array(raw, "events", 20000), copied = new JSONArray();
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.getJSONObject(i), out = new JSONObject();
                copyString(event, out, "type", 100); copyString(event, out, "reason", 2000);
                copyTimestamp(event, out, "at", false); copyNanoseconds(event, out, "bootTimeNs", false);
                copyNumber(event, out, "offsetMs", 0, MAX_DURATION_MS, false); copied.put(out);
            }
            value.put("events", copied);
        }
    }

    private static void copyPhotoTiming(JSONObject raw, JSONObject value, Map<String, JSONObject> recordings) throws IOException, JSONException {
        if (!raw.isNull("captureTime")) {
            JSONObject source = raw.getJSONObject("captureTime"), out = new JSONObject();
            for (String key : Arrays.asList("captureEpochMs", "mediaStoreDateTakenMs")) {
                if (source.isNull(key)) { if (source.has(key)) out.put(key, JSONObject.NULL); }
                else copyNumber(source, out, key, 0, 8640000000000000D, true);
            }
            if (!source.isNull("precisionMs")) copyNumber(source, out, "precisionMs", 0, MAX_DURATION_MS, true);
            for (String key : Arrays.asList("source", "confidence", "container", "dateTimeOriginal", "subSecTimeOriginal", "offsetTimeOriginal", "warning", "reason"))
                if (!source.isNull(key)) copyString(source, out, key, "warning".equals(key) || "reason".equals(key) ? 2000 : 100);
            value.put("captureTime", out);
        }
        if (!raw.isNull("timeMatch")) {
            JSONObject source = raw.getJSONObject("timeMatch"), out = new JSONObject();
            copyBoolean(source, out, "matched");
            copyString(source, out, "reason", 2000); copyString(source, out, "warning", 2000);
            if (!source.isNull("precisionMs")) copyNumber(source, out, "precisionMs", 0, MAX_DURATION_MS, true);
            // Historical automatic evidence may differ from a later manual association.
            out.put("talkId", value.getString("talkId"));
            try { copyAudioReference(source, out, recordings); }
            catch (IOException error) { throw new IOException(error.getMessage() + recordLabel(raw), error); }
            out.remove("talkId");
            require(!out.getBoolean("matched") || !out.isNull("recordingId") && !out.isNull("audioOffsetMs"), "照片匹配证据无效");
            value.put("timeMatch", out);
        }
    }

    private static void copyBoolean(JSONObject raw, JSONObject value, String key) throws IOException, JSONException {
        require(raw.get(key) instanceof Boolean, key + " 必须是布尔值"); value.put(key, raw.getBoolean(key));
    }

    /** Decimal strings preserve BOOTTIME beyond JavaScript's 53-bit integer range. */
    private static long copyNanoseconds(JSONObject raw, JSONObject value, String key, boolean nullable) throws IOException, JSONException {
        if (nullable && raw.isNull(key)) { value.put(key, JSONObject.NULL); return -1; }
        Object item = raw.get(key);
        require(item instanceof String || item instanceof Number, key + " 时钟格式无效");
        String decimal = item.toString();
        require(decimal.matches("[0-9]{1,19}"), key + " 时钟格式无效");
        long number;
        try { number = Long.parseLong(decimal); } catch (NumberFormatException error) { throw new IOException(key + " 时钟越界", error); }
        value.put(key, Long.toString(number)); return number;
    }
    private static String mediaPath(String kind, JSONObject value) throws JSONException {
        return "media/" + kind + "/" + NativeStore.hexId(value.getString("id")) + "." + NativeStore.extension(value.getString("mime"));
    }

    private static void safePath(String path) throws IOException {
        require(path.length() > 0 && path.length() <= 1024 && path.matches("[A-Za-z0-9_./-]+") && !path.startsWith("/") && !path.endsWith("/") && !path.contains("//"), "归档包含不安全路径");
        for (String component : path.split("/")) require(!component.equals(".") && !component.equals(".."), "归档包含越界路径");
    }
    private static String baseMime(String mime) { return mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT); }
    private static byte[] prefix(File file) throws IOException {
        byte[] bytes = new byte[(int) Math.min(32, file.length())];
        try (FileInputStream in = new FileInputStream(file)) { int offset = 0, count; while (offset < bytes.length && (count = in.read(bytes, offset, bytes.length - offset)) != -1) offset += count; }
        return bytes;
    }
    private static void validateImage(File file, String mime) throws IOException { validateImage(prefix(file), file.length(), mime); }
    private static void validateAudio(File file, String mime, int chunks) throws IOException { validateAudio(prefix(file), file.length(), mime, chunks); }
    private static void validateVideo(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) { validateVideo(input, 0, file.length()); }
    }
    /** Check complete ISO-BMFF box boundaries, rather than trusting an MP4 filename or ftyp prefix. */
    private static void validateVideo(RandomAccessFile input, long offset, long length) throws IOException {
        require(length >= 32 && length <= MAX_ARCHIVE_BYTES, "视频为空或未保存完整，请删除中断视频后重试");
        long position = 0; boolean type = false, movie = false, data = false; int count = 0;
        while (position < length) {
            require(length - position >= 8 && ++count <= 100000, "视频 MP4 结构损坏");
            input.seek(offset + position);
            long size = input.readInt() & 0xffffffffL;
            byte[] tag = new byte[4]; input.readFully(tag); String name = new String(tag, StandardCharsets.US_ASCII);
            int header = 8;
            if (size == 1) { require(length - position >= 16, "视频 MP4 结构损坏"); size = input.readLong(); header = 16; }
            else if (size == 0) size = length - position;
            require(size >= header && size <= length - position, "视频 MP4 文件被截断");
            if ("ftyp".equals(name)) { require(position == 0 && size >= 16, "视频 MP4 类型无效"); type = true; }
            if ("moov".equals(name)) { require(size > header, "视频缺少播放索引"); movie = true; }
            if ("mdat".equals(name)) { require(size > header, "视频没有画面数据"); data = true; }
            position += size;
        }
        require(type && movie && data, "视频未保存完整或缺少播放索引，请删除中断视频后重试");
    }
    private static void validateImage(byte[] bytes, long size, String mime) throws IOException {
        require(size > 0 && size <= 100L * 1024 * 1024, "照片为空或超过100MB");
        boolean valid;
        switch (baseMime(mime)) {
            case "image/jpeg": valid = bytes.length >= 3 && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255; break;
            case "image/png": valid = bytes.length >= 8 && Arrays.equals(Arrays.copyOf(bytes, 8), new byte[]{(byte)137,80,78,71,13,10,26,10}); break;
            case "image/gif": valid = ascii(bytes, 0, 6).equals("GIF87a") || ascii(bytes, 0, 6).equals("GIF89a"); break;
            case "image/webp": valid = ascii(bytes, 0, 4).equals("RIFF") && ascii(bytes, 8, 4).equals("WEBP"); break;
            case "image/bmp": valid = ascii(bytes, 0, 2).equals("BM"); break;
            case "image/avif": valid = ascii(bytes, 4, 4).equals("ftyp") && ascii(bytes, 8, 24).matches(".*(?:avif|avis).*"); break;
            case "image/heic": valid = ascii(bytes, 4, 4).equals("ftyp") && ascii(bytes, 8, 24).matches(".*(?:heic|heix|hevc|hevx|mif1).*"); break;
            case "image/heif": valid = ascii(bytes, 4, 4).equals("ftyp") && ascii(bytes, 8, 24).matches(".*(?:heic|heix|hevc|hevx|mif1|msf1).*"); break;
            default: valid = false;
        }
        require(valid, "照片实际格式与清单不一致或文件损坏");
    }
    private static void validateAudio(byte[] bytes, long size, String mime, int chunks) throws IOException {
        if (chunks == 0) { require(size == 0, "标记为空的录音包含未声明音频"); return; }
        require(size > 0, "录音文件为空");
        boolean valid;
        switch (baseMime(mime)) {
            case "audio/webm": case "video/webm": valid = bytes.length >= 4 && (bytes[0]&255)==0x1a && (bytes[1]&255)==0x45 && (bytes[2]&255)==0xdf && (bytes[3]&255)==0xa3; break;
            case "audio/ogg": valid = ascii(bytes, 0, 4).equals("OggS"); break;
            case "audio/mp4": case "video/mp4": valid = ascii(bytes, 4, 4).equals("ftyp"); break;
            case "audio/wav": case "audio/x-wav": valid = ascii(bytes, 0, 4).equals("RIFF") && ascii(bytes, 8, 4).equals("WAVE"); break;
            case "audio/mpeg": valid = ascii(bytes, 0, 3).equals("ID3") || bytes.length > 1 && (bytes[0]&255)==255 && (bytes[1]&0xe0)==0xe0; break;
            case "audio/aac": valid = bytes.length > 1 && (bytes[0]&255)==255 && (bytes[1]&0xf6)==0xf0; break;
            default: valid = false;
        }
        require(valid, "录音实际格式与清单不一致或文件损坏");
    }
    private static String ascii(byte[] bytes, int start, int length) { return start >= bytes.length ? "" : new String(bytes, start, Math.min(length, bytes.length-start), StandardCharsets.US_ASCII); }
    private static void require(boolean condition, String message) throws IOException { if (!condition) throw new IOException(message); }
    private static String decodeUtf8(byte[] bytes) throws IOException {
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException error) { throw new IOException("归档文本不是有效UTF-8", error); }
    }

    private static final class WriteEntry {
        final String name; final byte[] bytes; final File file; long crc, size, offset;
        WriteEntry(String name, byte[] bytes) { this.name = name; this.bytes = bytes; this.file = null; this.size = bytes.length; }
        WriteEntry(String name, File file) { this.name = name; this.bytes = null; this.file = file; this.size = file.length(); }
        void checksum() throws IOException {
            CRC32 checksum = new CRC32();
            if (bytes != null) checksum.update(bytes);
            else try (FileInputStream in = new FileInputStream(file)) { byte[] buffer = new byte[65536]; int count; while ((count=in.read(buffer))!=-1) checksum.update(buffer,0,count); }
            crc = checksum.getValue();
        }
    }
    private static void writeStoredZip(OutputStream output, List<WriteEntry> entries) throws IOException {
        require(!entries.isEmpty() && entries.size() <= MAX_FILES, "归档文件数量无效");
        long offset = 0, centralSize = 0;
        Set<String> paths = new HashSet<>();
        for (WriteEntry entry : entries) {
            safePath(entry.name); require(paths.add(entry.name), "归档存在重复文件");
            entry.checksum(); entry.offset = offset;
            offset += 30 + entry.name.length() + entry.size;
            centralSize += 46 + entry.name.length();
            require(offset + centralSize + 22 <= MAX_ARCHIVE_BYTES, "归档超过2GB，请拆分会议后导出");
        }
        for (WriteEntry entry : entries) {
            u32(output,0x04034b50); u16(output,20); u16(output,0x0800); u16(output,0); u16(output,0); u16(output,0x21);
            u32(output,entry.crc); u32(output,entry.size); u32(output,entry.size); u16(output,entry.name.length()); u16(output,0);
            output.write(entry.name.getBytes(StandardCharsets.US_ASCII));
            if (entry.bytes != null) output.write(entry.bytes);
            else try (FileInputStream in = new FileInputStream(entry.file)) { long copied = copyLimited(in, output, entry.size); require(copied == entry.size, "导出媒体文件发生变化"); }
        }
        for (WriteEntry entry : entries) {
            u32(output,0x02014b50); u16(output,20); u16(output,20); u16(output,0x0800); u16(output,0); u16(output,0); u16(output,0x21);
            u32(output,entry.crc); u32(output,entry.size); u32(output,entry.size); u16(output,entry.name.length());
            u16(output,0); u16(output,0); u16(output,0); u16(output,0); u32(output,0); u32(output,entry.offset);
            output.write(entry.name.getBytes(StandardCharsets.US_ASCII));
        }
        u32(output,0x06054b50); u16(output,0); u16(output,0); u16(output,entries.size()); u16(output,entries.size());
        u32(output,centralSize); u32(output,offset); u16(output,0); output.flush();
    }
    private static void u16(OutputStream out, long value) throws IOException { out.write((int)value&255); out.write((int)(value>>>8)&255); }
    private static void u32(OutputStream out, long value) throws IOException { for (int i=0;i<4;i++) out.write((int)(value>>>(i*8))&255); }
    private static int read16(RandomAccessFile in) throws IOException { return in.readUnsignedByte() | in.readUnsignedByte()<<8; }
    private static long read32(RandomAccessFile in) throws IOException { return (long)in.readUnsignedByte() | (long)in.readUnsignedByte()<<8 | (long)in.readUnsignedByte()<<16 | (long)in.readUnsignedByte()<<24; }
    private static final class ReadEntry { String name; long size, crc, offset, dataOffset; int nameLength; }
    private static final class StoredZip implements Closeable {
        final RandomAccessFile input;
        final Map<String, ReadEntry> files = new LinkedHashMap<>();
        StoredZip(File file) throws IOException {
            input = new RandomAccessFile(file, "r");
            try { parse(); } catch (IOException | RuntimeException error) { input.close(); throw error; }
        }
        void parse() throws IOException {
            long length = input.length(); require(length >= 22 && length <= MAX_ARCHIVE_BYTES, "请选择小于2GB的完整会议ZIP");
            input.seek(length-22); require(read32(input)==0x06054b50L, "仅支持本应用导出的完整无压缩ZIP");
            require(read16(input)==0 && read16(input)==0, "不支持分卷归档");
            int diskCount = read16(input), count=read16(input);
            long centralSize=read32(input), centralOffset=read32(input);
            require(read16(input)==0 && count>0 && count<=MAX_FILES && count==diskCount, "归档文件数量无效");
            require(centralSize<=24L*1024*1024 && centralOffset+centralSize==length-22, "归档目录损坏");
            input.seek(centralOffset); List<ReadEntry> entries=new ArrayList<>();
            for (int i=0;i<count;i++) {
                require(input.getFilePointer()+46<=length-22 && read32(input)==0x02014b50L,"归档目录损坏");
                read16(input); read16(input); int flags=read16(input), method=read16(input); read16(input); read16(input);
                ReadEntry entry=new ReadEntry(); entry.crc=read32(input); long compressed=read32(input); entry.size=read32(input);
                entry.nameLength=read16(input); int extra=read16(input), comment=read16(input), disk=read16(input);
                read16(input); read32(input); entry.offset=read32(input);
                require(flags==0x0800 && method==0 && compressed==entry.size && extra==0 && comment==0 && disk==0,"归档格式不受支持");
                require(entry.nameLength>0 && entry.nameLength<=1024 && input.getFilePointer()+entry.nameLength<=length-22,"归档文件名无效");
                byte[] name=new byte[entry.nameLength]; input.readFully(name);
                for (byte b:name) require((b&255)<128,"归档路径必须使用ASCII ID");
                entry.name=decodeUtf8(name); safePath(entry.name);
                require(!files.containsKey(entry.name),"归档包含重复文件"); files.put(entry.name,entry); entries.add(entry);
            }
            require(input.getFilePointer()==length-22,"归档目录包含多余内容");
            Collections.sort(entries, new Comparator<ReadEntry>() { @Override public int compare(ReadEntry a, ReadEntry b) { return Long.compare(a.offset,b.offset); } });
            long expected=0;
            for (ReadEntry entry:entries) {
                require(entry.offset==expected && entry.offset+30+entry.nameLength+entry.size<=centralOffset,"归档文件重叠或越界");
                input.seek(entry.offset); require(read32(input)==0x04034b50L,"归档文件头损坏"); read16(input);
                require(read16(input)==0x0800 && read16(input)==0,"归档文件头格式无效"); read16(input); read16(input);
                require(read32(input)==entry.crc && read32(input)==entry.size && read32(input)==entry.size && read16(input)==entry.nameLength && read16(input)==0,"归档文件头与目录不一致");
                byte[] name=new byte[entry.nameLength]; input.readFully(name); require(decodeUtf8(name).equals(entry.name),"归档文件名不一致");
                entry.dataOffset=input.getFilePointer(); CRC32 crc=new CRC32(); byte[] buffer=new byte[65536]; long remaining=entry.size;
                while (remaining>0) { int bytesRead=input.read(buffer,0,(int)Math.min(buffer.length,remaining)); require(bytesRead>0,"归档文件被截断"); crc.update(buffer,0,bytesRead); remaining-=bytesRead; }
                require(crc.getValue()==entry.crc,"文件校验失败："+entry.name);
                expected=entry.dataOffset+entry.size;
            }
            require(expected==centralOffset,"归档包含未声明内容");
        }
        byte[] bytes(ReadEntry entry, long maximum) throws IOException { require(entry.size<=maximum,"归档文本过大"); byte[] bytes=new byte[(int)entry.size]; input.seek(entry.dataOffset); input.readFully(bytes); return bytes; }
        byte[] prefix(ReadEntry entry,int length) throws IOException { byte[] bytes=new byte[(int)Math.min(entry.size,length)]; input.seek(entry.dataOffset); input.readFully(bytes); return bytes; }
        void copyTo(ReadEntry entry,OutputStream out) throws IOException {
            input.seek(entry.dataOffset); byte[] buffer=new byte[65536]; long remaining=entry.size;
            while (remaining>0) { int count=input.read(buffer,0,(int)Math.min(buffer.length,remaining)); require(count>0,"归档文件被截断"); out.write(buffer,0,count); remaining-=count; }
        }
        @Override public void close() throws IOException { input.close(); }
    }
    private static long copyLimited(InputStream in,OutputStream out,long maximum) throws IOException {
        byte[] buffer=new byte[65536]; long total=0; int count;
        while ((count=in.read(buffer))!=-1) { total+=count; require(total<=maximum,"文件超过允许大小"); out.write(buffer,0,count); }
        return total;
    }
    private static void copyFile(File from,File to,long maximum) throws IOException {
        try (FileInputStream in=new FileInputStream(from); FileOutputStream out=new FileOutputStream(to)) { copyLimited(in,out,maximum); out.getFD().sync(); }
    }
    private static void syncBytes(File to,byte[] bytes) throws IOException { try (FileOutputStream out=new FileOutputStream(to)) { out.write(bytes); out.getFD().sync(); } }
    private static void deleteWork(File directory) {
        File[] children=directory.listFiles(); if(children!=null) for(File child:children) { if(child.isDirectory()) deleteWork(child); else child.delete(); }
        directory.delete();
    }

    private static String h(Object value) { return String.valueOf(value==null?"":value).replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;"); }
    private static String md(String value) { return value.replace("\\","\\\\").replaceAll("([\\[\\]`*_{}()#+.!|>~-])","\\\\$1").replace("<","&lt;").replace(">","&gt;"); }
    private static String time(double millis) { long seconds=(long)Math.max(0,millis)/1000; return String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60); }
    private static List<JSONObject> values(JSONArray values,String key,String id) throws JSONException {
        List<JSONObject> result=new ArrayList<>(); for(int i=0;i<values.length();i++) if(id.equals(values.getJSONObject(i).optString(key))) result.add(values.getJSONObject(i)); return result;
    }
    private static List<JSONObject> slides(JSONObject manifest,String talkId) throws JSONException {
        List<JSONObject> result=values(manifest.getJSONArray("slides"),"talkId",talkId);
        Collections.sort(result,new Comparator<JSONObject>() { @Override public int compare(JSONObject a,JSONObject b) { return Double.compare(a.optDouble("order"),b.optDouble("order")); } }); return result;
    }
    private static String renderSummary(JSONObject manifest) throws JSONException {
        JSONObject meeting=manifest.getJSONObject("meeting");
        StringBuilder out=new StringBuilder("# ").append(md(meeting.optString("title"))).append("\n\n日期：").append(md(meeting.optString("date"))).append("\n\n地点：").append(md(meeting.optString("location"))).append("\n\n> 解压后打开 index.html，可浏览 PPT 裁剪图与原图、对比原录音与增强音频，并点击字幕回听。仅包含已完成字幕，待完成任务不随 ZIP 导出。\n\n");
        JSONArray talks=manifest.getJSONArray("talks");
        for(int i=0;i<talks.length();i++) {
            JSONObject talk=talks.getJSONObject(i); String id=talk.getString("id");
            out.append("## ").append(md(talk.optString("title"))).append("\n\n报告人：").append(md(talk.optString("speaker"))).append("\n\n标签：").append(md(talk.optString("tags"))).append("\n\n").append(md(talk.optString("notes"))).append("\n\n");
            Map<String,JSONObject> audio=new HashMap<>();
            for(JSONObject recording:values(manifest.getJSONArray("recordings"),"talkId",id)) {
                audio.put(recording.getString("id"),recording);
                out.append("录音：[").append(md(recording.optString("name"))).append("](").append(recording.getString("file")).append(") · ").append(time(recording.optDouble("durationMs"))).append("\n\n");
            }
            for(JSONObject recording:values(manifest.getJSONArray("recordings"),"talkId",id)) if(!recording.isNull("enhancement"))out.append("增强试听：[增强音频](").append(recording.getJSONObject("enhancement").getString("file")).append(") · 原录音仍保留\n\n");
            for(JSONObject transcript:values(manifest.getJSONArray("transcripts"),"talkId",id)) {
                out.append("字幕：[SRT](").append(transcript.getJSONObject("files").getString("srt")).append(") · [VTT](").append(transcript.getJSONObject("files").getString("vtt")).append(") · [TXT](").append(transcript.getJSONObject("files").getString("txt")).append(")\n\n");
                JSONArray segments=transcript.getJSONArray("segments");for(int j=0;j<segments.length();j++){JSONObject segment=segments.getJSONObject(j);out.append("- [").append(time(segment.getDouble("startMs"))).append("] ").append(md(segment.getString("text"))).append('\n');}out.append('\n');
            }
            for(JSONObject video:values(manifest.getJSONArray("videos"),"talkId",id)) {
                out.append("视频：[").append(md(video.optString("filename"))).append("](").append(video.getString("file")).append(") · ").append(time(video.optDouble("durationMs"))).append(video.optBoolean("hasAudio")?" · 已含声音":" · 无内嵌声音，原报告录音单独保留").append("\n\n");
                if(!video.optString("error").isEmpty()) out.append(md(video.optString("error"))).append("\n\n");
                if(!video.optString("note").isEmpty()) out.append(md(video.optString("note"))).append("\n\n");
                JSONObject recording=audio.get(video.optString("recordingId"));
                if(recording!=null&&!video.isNull("audioOffsetMs")) out.append("视频开始对应录音：[").append(time(video.optDouble("audioOffsetMs"))).append("](").append(recording.getString("file")).append("#t=").append(video.optDouble("audioOffsetMs")/1000).append(") · 按开始时刻估计\n\n");
            }
            int page=0;
            for(JSONObject slide:slides(manifest,id)) {
                out.append("### 第 ").append(++page).append(" 页").append(slide.optBoolean("important")?" · 重点":"").append(slide.optBoolean("question")?" · 待提问":"").append("\n\n![PPT](").append(slide.isNull("pptCrop")?slide.getString("file"):slide.getJSONObject("pptCrop").getString("file")).append(")\n\n[保留的原图](").append(slide.getString("file")).append(")\n\n").append(md(slide.optString("note"))).append("\n\n");
                JSONObject recording=audio.get(slide.optString("recordingId"));
                out.append(md(slideTimeLabel(slide))).append("\n\n");
                if(!alignmentLabel(slide).isEmpty())out.append(md(alignmentLabel(slide))).append("\n\n");
                if(recording!=null && !slide.isNull("audioOffsetMs")) out.append("音频位置：[").append(time(slide.optDouble("audioOffsetMs"))).append("](").append(recording.getString("file")).append("#t=").append(slide.optDouble("audioOffsetMs")/1000).append(")\n\n");
            }
            for(JSONObject mark:values(manifest.getJSONArray("marks"),"talkId",id)) out.append("- ").append(mark.isNull("audioOffsetMs")?"":"["+time(mark.optDouble("audioOffsetMs"))+"] ").append(md(mark.optString("type"))).append("：").append(md(mark.optString("text"))).append("\n");
            out.append('\n');
        }
        return out.toString();
    }
    private static String seek(JSONObject item,Map<String,Integer> audio) {
        Integer index=audio.get(item.optString("recordingId"));
        if(index==null || item.isNull("audioOffsetMs")) return "";
        return "<button data-player='audio-"+index+"' data-time='"+(item.optDouble("audioOffsetMs")/1000)+"'>回听此刻 · "+time(item.optDouble("audioOffsetMs"))+"</button>";
    }
    private static String alignmentLabel(JSONObject slide) {
        if ("manual".equals(slide.optString("alignmentSource"))) return "已手动校准录音位置";
        JSONObject match = slide.optJSONObject("timeMatch");
        if (match != null) {
            String label = match.optBoolean("matched") ? "按原图拍摄时间对应讲解" : "尚未自动关联讲解";
            String warning = match.optString("warning");
            return label + (warning.isEmpty() ? "" : " · " + warning);
        }
        return "shutter_estimate".equals(slide.optString("alignmentSource")) ? "讲解位置由快门时刻估计" : "";
    }
    private static String slideTimeLabel(JSONObject slide) {
        boolean unknown = slide.isNull("capturedAt");
        Object timestamp = slide.opt(unknown ? "createdAt" : "capturedAt");
        String date = timestamp instanceof Number ? java.time.Instant.ofEpochMilli(((Number) timestamp).longValue()).toString() : String.valueOf(timestamp);
        return (unknown ? "拍摄时间未知 · 导入时间 " : "拍摄时间 ") + date;
    }
    private static String renderReader(JSONObject manifest) throws JSONException {
        JSONObject meeting=manifest.getJSONObject("meeting");
        StringBuilder out=new StringBuilder("<!doctype html><html lang='zh-CN'><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><meta name='referrer' content='no-referrer'><title>").append(h(meeting.optString("title"))).append(" · 会记离线归档</title><style>body{margin:0;background:#f3f5f1;color:#203834;font:16px/1.65 system-ui,sans-serif}body>header{padding:30px max(20px,calc((100vw - 1000px)/2));background:#153f38;color:white}main{max-width:1000px;margin:auto;padding:20px}h1{margin:10px 0}section{margin:16px 0 48px}article,.recording,.notes{background:white;border:1px solid #dde6df;border-radius:14px;padding:18px;margin:16px 0}.photos{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,360px),1fr));gap:18px}article{min-width:0;margin:0}img{display:block;max-width:100%;max-height:70vh;object-fit:contain;margin:auto}audio{display:block;width:100%;margin-top:12px}.notes,p{white-space:pre-wrap;overflow-wrap:anywhere}button{border:0;border-radius:8px;padding:8px 12px;background:#e1eee7;color:#17624e;cursor:pointer}a{color:#176757}small{color:#6e7d75}.photo{overflow:hidden;background:#e8ece7}footer{text-align:center;color:#6e7d75;padding:30px}@media print{audio,button{display:none}.photos{display:block}article{break-inside:avoid;margin:20px 0}}</style><body><header><small style='color:#d3e6dc'>会记 / 离线归档</small><h1>").append(h(meeting.optString("title"))).append("</h1><div>").append(h(meeting.optString("date"))).append(" · ").append(h(meeting.optString("location"))).append("</div></header><main>");
        Map<String,Integer> audio=new HashMap<>(); JSONArray recordings=manifest.getJSONArray("recordings");
        for(int i=0;i<recordings.length();i++) if(recordings.getJSONObject(i).optInt("chunkCount")>0) audio.put(recordings.getJSONObject(i).getString("id"),i);
        JSONArray talks=manifest.getJSONArray("talks");
        for(int i=0;i<talks.length();i++) {
            JSONObject talk=talks.getJSONObject(i); String id=talk.getString("id");
            out.append("<section><h2>").append(h(talk.optString("title"))).append("</h2><p>").append(h(talk.optString("speaker"))).append(" · ").append(h(talk.optString("tags"))).append("</p><div class='notes'>").append(h(talk.optString("notes"))).append("</div>");
            for(JSONObject recording:values(recordings,"talkId",id)) {
                out.append("<div class='recording'><strong>").append(h(recording.optString("name"))).append("</strong> · ").append(time(recording.optDouble("durationMs")));
                Integer index=audio.get(recording.getString("id"));
                if(index!=null) out.append("<audio id='audio-").append(index).append("' controls preload='metadata' src='").append(h(recording.getString("file"))).append("'></audio><a download href='").append(h(recording.getString("file"))).append("'>保存录音</a>");
                else out.append("<p>录音中断，未保存到音频片段。</p>");
                if(index!=null && !recording.isNull("enhancement")) out.append("<p><button data-source='audio-").append(index).append("' data-src='").append(h(recording.getString("file"))).append("'>原录音</button> <button data-source='audio-").append(index).append("' data-src='").append(h(recording.getJSONObject("enhancement").getString("file"))).append("'>增强试听</button> <a download href='").append(h(recording.getJSONObject("enhancement").getString("file"))).append("'>保存增强音频</a></p><small>").append(h(recording.getJSONObject("enhancement").optString("warning"))).append("</small>");
                out.append("</div>");
            }
            for(JSONObject transcript:values(manifest.getJSONArray("transcripts"),"talkId",id)) {
                out.append("<div class='recording'><strong>自动字幕 · 请校对</strong><p>");
                for(String format:Arrays.asList("srt","vtt","txt"))out.append("<a download href='").append(h(transcript.getJSONObject("files").getString(format))).append("'>").append(format.toUpperCase(Locale.ROOT)).append("</a> ");
                out.append("</p>"); JSONArray segments=transcript.getJSONArray("segments");
                for(int j=0;j<segments.length();j++){JSONObject segment=segments.getJSONObject(j);Integer player=audio.get(transcript.getString("recordingId"));out.append("<p>");if(player!=null)out.append("<button data-player='audio-").append(player).append("' data-time='").append(segment.getDouble("startMs")/1000).append("'>").append(time(segment.getDouble("startMs"))).append("</button> ");out.append(h(segment.getString("speaker"))).append(" ").append(h(segment.getString("text"))).append("</p>");}out.append("</div>");
            }
            for(JSONObject video:values(manifest.getJSONArray("videos"),"talkId",id)) {
                out.append("<div class='recording'><strong>").append(h(video.optString("filename"))).append("</strong> · ").append(time(video.optDouble("durationMs"))).append("<video controls playsinline preload='metadata' style='display:block;width:100%;max-height:70vh;background:#111' src='").append(h(video.getString("file"))).append("'></video><a download href='").append(h(video.getString("file"))).append("'>保存视频</a><p>").append(video.optBoolean("hasAudio")?"已含声音":"无内嵌声音，原报告录音单独保留").append("</p><small>").append(h(video.optString("error"))).append("</small><p>").append(h(video.optString("note"))).append("</p>").append(seek(video,audio)).append("</div>");
            }
            for(JSONObject mark:values(manifest.getJSONArray("marks"),"talkId",id)) out.append("<p><b>").append(h(mark.optString("type"))).append("</b> ").append(h(mark.optString("text"))).append(" ").append(seek(mark,audio)).append("</p>");
            out.append("<div class='photos'>"); int page=0;
            for(JSONObject slide:slides(manifest,id)) {
                String image=slide.isNull("pptCrop")?slide.getString("file"):slide.getJSONObject("pptCrop").getString("file");
                int rotation=slide.getInt("rotation")-(slide.isNull("pptCrop")?0:slide.getJSONObject("pptCrop").getInt("baseRotation"));
                out.append("<article><h3>第 ").append(++page).append(" 页").append(slide.optBoolean("important")?" · 重点":"").append(slide.optBoolean("question")?" · 待提问":"").append("</h3>").append(seek(slide,audio)).append("<a class='photo' href='").append(h(image)).append("' target='_blank' rel='noopener'><img loading='lazy' src='").append(h(image)).append("' alt='PPT' style='transform:rotate(").append(rotation).append("deg)'></a><a href='").append(h(slide.getString("file"))).append("' target='_blank' rel='noopener'>查看保留的原图</a><p>").append(h(slide.optString("note"))).append("</p><small>").append(h(alignmentLabel(slide))).append("<br>").append(h(slideTimeLabel(slide))).append("<br>").append(h(slide.optString("filename"))).append("</small></article>");
            }
            out.append("</div></section>");
        }
        out.append("</main><footer>原图、原录音及派生媒体保存在 media 文件夹。仅包含已完成字幕，待完成任务不随 ZIP 导出；播放支持取决于浏览器。</footer><script>document.addEventListener('play',e=>{if(e.target.matches('audio,video'))document.querySelectorAll('audio,video').forEach(x=>{if(x!==e.target)x.pause()})},true);document.addEventListener('click',async function(e){const switcher=e.target.closest('button[data-source]');if(switcher){const p=document.getElementById(switcher.dataset.source);if(!p)return;const t=p.currentTime,playing=!p.paused;p.pause();p.src=switcher.dataset.src;p.addEventListener('loadedmetadata',()=>{p.currentTime=Math.min(t,Number.isFinite(p.duration)?Math.max(0,p.duration-.1):t);if(playing)p.play().catch(()=>{})},{once:true});p.load();return;}const b=e.target.closest('button[data-player]');if(!b)return;const a=document.getElementById(b.dataset.player);if(!a)return;try{document.querySelectorAll('audio,video').forEach(x=>{if(x!==a)x.pause()});if(a.readyState<1)await new Promise((resolve,reject)=>{const timer=setTimeout(()=>{clean();reject(Error('timeout'))},15000);function clean(){clearTimeout(timer);a.removeEventListener('loadedmetadata',loaded);a.removeEventListener('error',failed)}function loaded(){clean();resolve()}function failed(){clean();reject(Error('audio'))}a.addEventListener('loadedmetadata',loaded);a.addEventListener('error',failed);a.load()});const t=Number(b.dataset.time);a.currentTime=Number.isFinite(a.duration)?Math.min(t,Math.max(0,a.duration-.1)):t;await a.play();a.scrollIntoView({behavior:'smooth',block:'center'})}catch(error){alert('无法播放该音频格式，请下载录音后用播放器打开。')}});</script></body></html>");
        return out.toString();
    }
}
