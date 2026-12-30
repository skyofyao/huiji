package com.skyofyao.huiji;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Durable cloud order IDs; uploads are never retried automatically. No credentials enter metadata. */
final class TranscriptionJobs {
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final ConcurrentHashMap<String, XfyunClient.Cancellation> ACTIVE = new ConcurrentHashMap<>();
    private TranscriptionJobs() {}
    static boolean busy(String id) { return id != null && ACTIVE.containsKey(id); }
    static void cancel(String id) { XfyunClient.Cancellation operation = ACTIVE.get(id); if (operation != null) operation.cancel(); }

    static void recover(NativeStore store, String id) {
        JSONObject value = store.get("transcripts", id);
        if (value != null && "interrupted".equals(value.optString("status")) && !value.optString("orderId").isEmpty() && !value.optString("signatureRandom").isEmpty()) {
            store.patch("transcripts", id, NativeStore.json("status", "pending", "updatedAt", Ui.iso(), "error", "已恢复讯飞订单，可继续查询")); return;
        }
        if (value != null && "uploading".equals(value.optString("status")) && !busy(id))
            store.patch("transcripts", id, NativeStore.json("status", "interrupted", "updatedAt", Ui.iso(),
                    "error", "上次上传结果未确认。请先在讯飞控制台核实订单，再决定是否重新提交，避免重复计费。"));
    }

    static String submit(Context context, NativeStore store, String recordingId, boolean enhanced) throws IOException {
        synchronized (store) {
            String activityKey = "transcript:" + NativeStore.newId();
            store.beginActivity(activityKey);
            try { return submitTracked(context, store, recordingId, enhanced, activityKey); }
            catch (IOException | RuntimeException error) { store.endActivity(activityKey); throw error; }
        }
    }

    private static String submitTracked(Context context, NativeStore store, String recordingId, boolean enhanced, String activityKey) throws IOException {
        JSONObject recording = store.get("recordings", recordingId);
        if (recording == null || !("complete".equals(recording.optString("status")) || "interrupted".equals(recording.optString("status"))))
            throw new IOException("请先结束并保存这段录音");
        if (!XfyunSettings.isConfigured(context)) throw new IOException("请先配置讯飞录音转写大模型凭据");
        for (JSONObject other : records(store))
            if (recordingId.equals(other.optString("recordingId")) && busy(other.optString("id")))
                throw new IOException("这段录音已有上传或查询正在执行");
        File input = enhanced ? store.enhancedAudioFile(recordingId) : store.audioFile(recordingId);
        if (!input.isFile()) throw new IOException("所选音频不存在，请重新选择");
        String id = NativeStore.newId();
        XfyunClient.Cancellation operation = new XfyunClient.Cancellation();
        ACTIVE.put(id, operation);
        try {
            store.put("transcripts", NativeStore.json("id", id, "meetingId", recording.optString("meetingId"),
                    "talkId", recording.optString("talkId"), "recordingId", recordingId, "provider", "xfyun-file-llm",
                    "source", enhanced ? "enhanced" : "original", "status", "uploading", "createdAt", Ui.iso(),
                    "updatedAt", Ui.iso(), "orderId", "", "signatureRandom", "", "segments", new JSONArray(),
                    "error", "", "queryCount", 0, "lastQueryAt", 0));
        } catch (RuntimeException failure) { ACTIVE.remove(id); throw failure; }
        Context application = context.getApplicationContext();
        WORK.execute(() -> {
            try {
                XfyunClient.Job job = XfyunClient.submit(input, recording.optLong("durationMs"), XfyunSettings.read(application), "", operation);
                store.patch("transcripts", id, NativeStore.json("status", "pending", "orderId", job.orderId,
                        "signatureRandom", job.signatureRandom, "estimatedMs", job.estimatedMs,
                        "updatedAt", Ui.iso(), "error", ""));
            } catch (Exception failure) {
                boolean uncertain = failure instanceof XfyunClient.UploadUncertainException;
                try { store.patch("transcripts", id, NativeStore.json("status", uncertain ? "interrupted" : "failed",
                        "updatedAt", Ui.iso(), "error", message(failure))); } catch (RuntimeException persistenceFailure) { /* Durable uploading state is recovered on next open. */ }
            } finally { ACTIVE.remove(id); store.endActivity(activityKey); }
        });
        return id;
    }

    static boolean query(Context context, NativeStore store, String id, boolean manual) throws IOException {
        synchronized (store) {
            String activityKey = "query:" + NativeStore.newId();
            store.beginActivity(activityKey);
            try {
                boolean started = queryTracked(context, store, id, manual, activityKey);
                if (!started) store.endActivity(activityKey);
                return started;
            } catch (IOException | RuntimeException error) { store.endActivity(activityKey); throw error; }
        }
    }

    private static boolean queryTracked(Context context, NativeStore store, String id, boolean manual, String activityKey) throws IOException {
        JSONObject value = store.get("transcripts", id);
        if (value == null || !"pending".equals(value.optString("status"))) return false;
        if (!XfyunSettings.isConfigured(context)) { if (manual) throw new IOException("请先配置讯飞凭据再继续查询"); return false; }
        long now = System.currentTimeMillis(), previous = value.optLong("lastQueryAt");
        if (now >= previous && now - previous < XfyunClient.MIN_QUERY_INTERVAL_MS) {
            if (manual) throw new IOException("查询间隔至少 15 秒，请稍候");
            return false;
        }
        if (!manual && value.optInt("queryCount") >= 100) return false;
        XfyunClient.Job job = XfyunClient.Job.fromJson(value);
        XfyunClient.Cancellation operation = new XfyunClient.Cancellation();
        if (ACTIVE.putIfAbsent(id, operation) != null) return false;
        try { store.patch("transcripts", id, NativeStore.json("lastQueryAt", now, "queryCount", value.optInt("queryCount") + 1)); }
        catch (RuntimeException failure) { ACTIVE.remove(id); throw failure; }
        Context application = context.getApplicationContext();
        WORK.execute(() -> {
            try {
                XfyunClient.QueryResult result = XfyunClient.query(job, XfyunSettings.read(application), operation);
                JSONObject patch = NativeStore.json("status", result.status, "updatedAt", Ui.iso(), "error", result.message,
                        "estimatedMs", result.estimatedMs);
                if ("complete".equals(result.status)) {
                    JSONArray segments = SubtitleUtils.validate(result.segments);
                    JSONObject recording = store.get("recordings", value.optString("recordingId"));
                    if (recording == null) throw new IOException("关联录音不存在");
                    long limit = recording.optLong("durationMs") + 1000;
                    for (int i=0;i<segments.length();i++) if(segments.optJSONObject(i).optLong("endMs")>limit)
                        throw new IOException("字幕时间超过本地录音长度，请核对讯飞订单或联系支持；原录音保留");
                    patch.put("segments", segments);
                    if (segments.length() == 0) patch.put("error", "本次未识别出有效语音，请对照原录音检查");
                }
                store.patch("transcripts", id, patch);
            } catch (Exception failure) {
                // A query failure must not discard an accepted remote order or trigger an upload.
                try { store.patch("transcripts", id, NativeStore.json("updatedAt", Ui.iso(), "error", message(failure))); } catch (RuntimeException persistenceFailure) { /* Existing order remains durable; query again after freeing storage. */ }
            } finally { ACTIVE.remove(id); store.endActivity(activityKey); }
        });
        return true;
    }
    private static java.util.List<JSONObject> records(NativeStore store) {
        java.util.List<JSONObject> values = new java.util.ArrayList<>();JSONArray all = store.all("transcripts");
        for (int i = 0; i < all.length(); i++) if (all.optJSONObject(i) != null) values.add(all.optJSONObject(i));
        return values;
    }
    private static String message(Exception error) { String text = error.getMessage();return text == null || text.isEmpty() ? "处理未完成，请检查网络或讯飞服务权限；现有资料保留" : text; }
}
