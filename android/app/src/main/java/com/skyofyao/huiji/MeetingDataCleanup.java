package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Confirmed, app-private cleanup. No paths supplied by meeting metadata are followed.
 * Metadata removal and the durable deletion queue share one AtomicFile commit.
 * An IO failure therefore leaves either a complete live report, or unreferenced
 * files recorded in the queue for the next confirmed cleanup; never broken live media.
 */
public final class MeetingDataCleanup {
    private static final String QUEUE = "_cleanupPending";
    private static final List<String> COLLECTIONS = Arrays.asList(
            "meetings", "talks", "slides", "recordings", "videos", "marks", "transcripts");
    private MeetingDataCleanup() {}

    public static final class Plan {
        public final boolean all;
        public final String talkId;
        public final int talkCount, mediaCount, fileCount;
        public final long bytes;
        public final List<String> paths, warnings;
        private final NativeStore store;
        private final long revision;
        private final JSONObject next;
        private final Map<String, File> roots;
        private final List<Entry> inventory, targets;
        private boolean used;
        private Plan(NativeStore store, boolean all, String talkId, int talks, int media,
                     JSONObject next, Map<String, File> roots, List<Entry> inventory,
                     List<Entry> targets, List<String> warnings) {
            this.store = store; this.all = all; this.talkId = talkId;
            this.talkCount = talks; this.mediaCount = media; this.next = next;
            this.revision = store.cleanupRevision(); this.roots = roots;
            this.inventory = inventory; this.targets = targets;
            this.fileCount = targets.size();
            long total = 0; List<String> visible = new ArrayList<>();
            for (Entry entry : targets) { total += entry.size; visible.add(file(roots, entry).getAbsolutePath()); }
            this.bytes = total; this.paths = Collections.unmodifiableList(visible);
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        }
    }

    public static final class Result {
        /** Bytes belonging to successfully unlinked files; open sharing handles may delay reclamation. */
        public final long releasedBytes;
        public final int deletedTalks, deletedFiles;
        public final List<String> failures;
        private Result(long bytes, int talks, int files, List<String> failures) {
            releasedBytes = bytes; deletedTalks = talks; deletedFiles = files;
            this.failures = Collections.unmodifiableList(new ArrayList<>(failures));
        }
    }

    public static Plan planTalk(NativeStore store, String talkId) throws IOException {
        return plan(store, false, talkId, null, null);
    }

    public static Plan planAll(NativeStore store, File filesDir, File cacheDir) throws IOException {
        return plan(store, true, null, filesDir, cacheDir);
    }

    public static Plan planAll(NativeStore store) throws IOException {
        return planAll(store, store.cleanupFilesRoot(), store.cleanupCacheRoot());
    }

    private static Plan plan(NativeStore store, boolean all, String talkId,
                             File suppliedFiles, File suppliedCache) throws IOException {
        synchronized (store) {
            store.assertCleanupIdle();
            JSONObject snapshot = store.cleanupSnapshot(), next = NativeStore.copyObject(snapshot);
            Map<String, File> roots = roots(store, suppliedFiles, suppliedCache);
            JSONObject selected = all ? null : store.get("talks", talkId);
            if (!all && selected == null) throw new IOException("所选演讲已不存在，请刷新后重试");
            Set<String> recordings = ids(snapshot.optJSONArray("recordings"), all, talkId);
            if (!all) rejectCrossTalkReferences(snapshot, talkId, recordings);
            int talks = all ? snapshot.optJSONArray("talks").length() : 1, media = 0;
            Set<String> wanted = new HashSet<>();
            for (String collection : COLLECTIONS) {
                JSONArray rows = snapshot.optJSONArray(collection), kept = new JSONArray();
                for (int i = 0; rows != null && i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) throw new IOException("本地记录格式异常，未执行删除");
                    boolean remove = all || ("talks".equals(collection) ? talkId.equals(row.optString("id"))
                            : !"meetings".equals(collection) && talkId.equals(row.optString("talkId")));
                    if (!remove) { kept.put(row); continue; }
                    if (Arrays.asList("slides", "recordings", "videos").contains(collection)) {
                        media++;
                        String id = row.optString("id"), hex;
                        try { hex = NativeStore.hexId(id); } catch (RuntimeException e) { throw new IOException("媒体记录 ID 无效", e); }
                        if ("slides".equals(collection)) {
                            wanted.add("data:media/slides/" + hex + "." + NativeStore.extension(row.optString("mime", "image/jpeg")));
                            wanted.add("data:media/slides/" + hex + ".ppt.jpg");
                        } else if ("recordings".equals(collection)) {
                            wanted.add("data:media/recordings/" + hex + "." + NativeStore.extension(row.optString("mime", "audio/wav")));
                            wanted.add("data:media/recordings/" + hex + ".enhanced.wav");
                        } else wanted.add("data:media/videos/" + hex + ".mp4");
                    }
                }
                try { next.put(collection, kept); } catch (JSONException e) { throw new IOException(e); }
            }
            // Remove an empty meeting, including its notes; keep meetings used by another talk.
            if (!all) {
                Set<String> remainingMeetings = new HashSet<>();
                JSONArray remaining = next.optJSONArray("talks");
                for (int i = 0; i < remaining.length(); i++) remainingMeetings.add(remaining.optJSONObject(i).optString("meetingId"));
                JSONArray kept = new JSONArray(), meetings = next.optJSONArray("meetings");
                String selectedMeeting = selected.optString("meetingId");
                for (int i = 0; i < meetings.length(); i++) {
                    JSONObject meeting = meetings.optJSONObject(i);
                    if (!selectedMeeting.equals(meeting.optString("id")) || remainingMeetings.contains(selectedMeeting)) kept.put(meeting);
                }
                try { next.put("meetings", kept); } catch (JSONException e) { throw new IOException(e); }
            }
            List<Entry> inventory = inventory(roots, all), targets = new ArrayList<>();
            for (Entry entry : inventory) {
                if (entry.directory) continue;
                if (all || matchesOwnedVariant(entry.key(), wanted)) targets.add(entry);
            }
            List<String> warnings = new ArrayList<>();
            if (!all) warnings.add("仅删除这一场演讲。内部分享 ZIP 不按演讲映射，继续保留；系统相册和外部 ZIP 不变。");
            else warnings.add("包含 APP 内部分享 ZIP 和临时缓存。请确认网盘等应用已完成上传；正在读取的文件可能延迟释放空间。");
            warnings.add("本机讯飞配置、Android 密钥库、系统相册和手机外部已导出的 ZIP 将保留。");
            // A previous partial cleanup is retried only by a newly confirmed all-data plan.
            if (!all && snapshot.optJSONArray(QUEUE) != null && snapshot.optJSONArray(QUEUE).length() > 0)
                warnings.add("存在先前未清理完的文件；使用‘清空全部会议资料’可重试。");
            return new Plan(store, all, talkId, talks, media, next, roots, inventory, targets, warnings);
        }
    }

    /** Caller must obtain explicit permanent-delete confirmation for this exact plan. */
    public static Result execute(Plan plan) throws IOException {
        return execute(plan, target -> Files.delete(target.toPath()));
    }
    interface Deleter { void delete(File target) throws IOException; }
    /** IO boundary lets host regression tests exercise a real failed unlink safely. */
    static Result execute(Plan plan, Deleter deleter) throws IOException {
        synchronized (plan.store) {
            if (plan.used) throw new IOException("这个删除计划已经执行，请重新确认");
            plan.store.assertCleanupIdle();
            if (plan.store.cleanupRevision() != plan.revision || !same(plan.inventory, inventory(plan.roots, plan.all)))
                throw new IOException("资料已在预览后变化，请重新打开删除确认");
            JSONArray queue = new JSONArray(), previousPending = new JSONArray(), selectedEntries = new JSONArray();
            Set<String> selectedPaths = new HashSet<>();
            for (Entry entry : plan.targets) selectedPaths.add(entry.key());
            if (!plan.all) {
                JSONArray previous = plan.next.optJSONArray(QUEUE);
                if (previous != null) for (int i = 0; i < previous.length(); i++) {
                    JSONObject item = previous.optJSONObject(i);
                    String key = item == null ? "" : item.optString("scope") + ":" + item.optString("relative");
                    if (!selectedPaths.contains(key)) { queue.put(previous.opt(i)); previousPending.put(previous.opt(i)); }
                }
            }
            for (Entry entry : plan.targets) { queue.put(entry.json()); selectedEntries.put(entry.json()); }
            JSONObject committed = NativeStore.copyObject(plan.next);
            try { committed.put(QUEUE, queue); } catch (JSONException e) { throw new IOException(e); }
            // The only destructive commit happens before unlink; a failed commit leaves every byte intact.
            plan.store.commitCleanup(committed);
            plan.used = true;
            long bytes = 0; int count = 0;
            List<String> failures = new ArrayList<>(); JSONArray pending = previousPending;
            Set<String> currentLive = liveMedia(committed);
            // A single-talk confirmation never authorizes retrying another talk's old queue.
            for (int i = 0; i < selectedEntries.length(); i++) {
                JSONObject item = selectedEntries.optJSONObject(i);
                try {
                    Entry entry = Entry.from(item);
                    if (currentLive.contains(entry.key())) throw new IOException("文件仍被其他演讲使用");
                    File target = checkedFile(plan.roots, entry.scope, entry.relative);
                    if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
                    Entry actual = inspect(entry.scope, entry.relative, target);
                    if (actual.directory || !entry.same(actual)) throw new IOException("文件已变化，保留供复核");
                    deleter.delete(target);
                    bytes += entry.size; count++;
                } catch (Exception failure) {
                    pending.put(item);
                    String name = item == null ? "未知文件" : item.optString("scope") + ":" + item.optString("relative");
                    failures.add(name + "：" + message(failure));
                }
            }
            try {
                committed.put(QUEUE, pending);
                plan.store.commitCleanup(committed);
            } catch (RuntimeException | JSONException failure) {
                // The original durable queue remains valid. Missing paths are idempotent on retry.
                failures.add("清理状态保存未完成；已删文件不会恢复，下次清空可安全重试：" + message(failure));
            }
            return new Result(bytes, plan.talkCount, count, failures);
        }
    }

    private static Set<String> ids(JSONArray rows, boolean all, String talkId) {
        Set<String> result = new HashSet<>();
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && (all || talkId.equals(row.optString("talkId")))) result.add(row.optString("id"));
        }
        return result;
    }
    private static void rejectCrossTalkReferences(JSONObject state, String talk, Set<String> recordings) throws IOException {
        for (String collection : Arrays.asList("slides", "videos", "marks", "transcripts")) {
            JSONArray rows = state.optJSONArray(collection);
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && !talk.equals(row.optString("talkId")) && recordings.contains(row.optString("recordingId")))
                    throw new IOException("其他演讲仍关联这场演讲的录音，请先解除关联再删除");
            }
        }
    }
    private static Set<String> liveMedia(JSONObject state) throws IOException {
        Set<String> result = new HashSet<>();
        for (String collection : Arrays.asList("slides", "recordings", "videos")) {
            JSONArray rows = state.optJSONArray(collection);
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i); if (row == null) continue;
                String hex = NativeStore.hexId(row.optString("id"));
                if ("slides".equals(collection)) {
                    result.add("data:media/slides/" + hex + "." + NativeStore.extension(row.optString("mime", "image/jpeg")));
                    result.add("data:media/slides/" + hex + ".ppt.jpg");
                } else if ("recordings".equals(collection)) {
                    result.add("data:media/recordings/" + hex + "." + NativeStore.extension(row.optString("mime", "audio/wav")));
                    result.add("data:media/recordings/" + hex + ".enhanced.wav");
                } else result.add("data:media/videos/" + hex + ".mp4");
            }
        }
        return result;
    }
    private static boolean matchesOwnedVariant(String path, Set<String> wanted) {
        if (wanted.contains(path)) return true;
        for (String base : wanted) if (path.startsWith(base + ".")) {
            String suffix = path.substring(base.length() + 1);
            if (suffix.matches("(?:pending|previous)(?:-[0-9a-fA-F-]{36})?")
                    || suffix.matches("[0-9a-fA-F-]{36}\\.(?:pending|previous)")
                    || suffix.matches("(?:audio|mux)-[0-9a-fA-F-]{36}\\.pending")) return true;
        }
        return false;
    }
    private static Map<String, File> roots(NativeStore store, File suppliedFiles, File suppliedCache) throws IOException {
        File files = store.cleanupFilesRoot().getCanonicalFile(), cache = store.cleanupCacheRoot().getCanonicalFile();
        File expectedFiles = new File(store.cleanupFilesRoot().getParentFile().getCanonicalFile(), store.cleanupFilesRoot().getName());
        File expectedCache = new File(store.cleanupCacheRoot().getParentFile().getCanonicalFile(), store.cleanupCacheRoot().getName());
        if (!expectedFiles.equals(files) || !expectedCache.equals(cache)) throw new IOException("APP 内部根目录含链接，停止清理");
        if (suppliedFiles != null && !files.equals(suppliedFiles.getCanonicalFile())
                || suppliedCache != null && !cache.equals(suppliedCache.getCanonicalFile()))
            throw new IOException("只能清理本 APP 的内部目录");
        Map<String, File> result = new LinkedHashMap<>();
        File data = new File(files, "meeting-data"), share = new File(files, "shared-exports");
        if (!data.equals(data.getCanonicalFile()) || !share.equals(share.getCanonicalFile())) throw new IOException("APP 数据目录含链接，停止清理");
        if (!store.dataRoot().getCanonicalFile().equals(data)) throw new IOException("数据根目录不匹配");
        result.put("data", data); result.put("share", share); result.put("cache", cache);
        return result;
    }
    private static List<Entry> inventory(Map<String, File> roots, boolean all) throws IOException {
        List<Entry> result = new ArrayList<>();
        File data = roots.get("data");
        walk(roots, "data", "media", result);
        if (all) {
            File[] children = data.listFiles();
            if (children == null) throw new IOException("无法读取会记数据目录");
            for (File child : children) if (child.getName().matches("\\.(?:import|export)-[0-9a-fA-F-]{36}"))
                walk(roots, "data", child.getName(), result);
            walk(roots, "share", "", result); walk(roots, "cache", "", result);
        }
        Collections.sort(result, (a,b) -> a.key().compareTo(b.key()));
        return result;
    }
    private static void walk(Map<String, File> roots, String scope, String relative, List<Entry> result) throws IOException {
        File value = checkedFile(roots, scope, relative);
        if (!Files.exists(value.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        Entry entry = inspect(scope, relative, value); result.add(entry);
        if (result.size() > 100000) throw new IOException("内部文件数量异常，请先检查存储");
        if (entry.directory) {
            File[] children = value.listFiles(); if (children == null) throw new IOException("无法读取内部文件目录");
            for (File child : children) walk(roots, scope, relative.isEmpty() ? child.getName() : relative + "/" + child.getName(), result);
        }
    }
    private static File file(Map<String, File> roots, Entry entry) { return new File(roots.get(entry.scope), entry.relative); }
    private static File checkedFile(Map<String, File> roots, String scope, String relative) throws IOException {
        File root = roots.get(scope);
        if (root == null || relative == null || relative.startsWith("/") || relative.contains("\\") || relative.indexOf('\0') >= 0)
            throw new IOException("清理路径无效");
        for (String part : relative.split("/", -1)) if ("..".equals(part) || ".".equals(part)) throw new IOException("清理路径越界");
        if ("data".equals(scope) && !(relative.equals("media") || relative.startsWith("media/")
                || relative.matches("\\.(?:import|export)-[0-9a-fA-F-]{36}(?:/.*)?"))) throw new IOException("不允许清理此内部路径");
        File target = relative.isEmpty() ? root : new File(root, relative);
        if (!root.equals(root.getCanonicalFile()) || !target.getAbsoluteFile().equals(target.getCanonicalFile())
                || !(target.equals(root) || target.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator)))
            throw new IOException("文件路径含链接或超出允许范围");
        // Windows host tests also cover junctions, which isSymbolicLink may not classify.
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
                && !target.getAbsoluteFile().equals(target.toPath().toRealPath().toFile()))
            throw new IOException("文件路径含重定向链接，停止清理");
        File cursor = target;
        while (cursor != null && !cursor.equals(root.getParentFile())) {
            if (Files.isSymbolicLink(cursor.toPath())) throw new IOException("不跟随符号链接删除");
            cursor = cursor.getParentFile();
        }
        return target;
    }
    private static Entry inspect(String scope, String relative, File value) throws IOException {
        BasicFileAttributes attr = Files.readAttributes(value.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attr.isSymbolicLink() || !(attr.isRegularFile() || attr.isDirectory())) throw new IOException("内部路径不是普通文件或目录");
        return new Entry(scope, relative, attr.isDirectory(), attr.size(), attr.lastModifiedTime().toMillis(), String.valueOf(attr.fileKey()));
    }
    private static boolean same(List<Entry> a, List<Entry> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).same(b.get(i))) return false;
        return true;
    }
    private static String message(Throwable error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }
    private static final class Entry {
        final String scope, relative, identity;
        final boolean directory;
        final long size, modified;
        Entry(String scope, String relative, boolean directory, long size, long modified, String identity) {
            this.scope = scope; this.relative = relative; this.directory = directory;
            this.size = size; this.modified = modified; this.identity = identity;
        }
        String key() { return scope + ":" + relative; }
        boolean same(Entry other) { return key().equals(other.key()) && directory == other.directory && size == other.size && modified == other.modified && identity.equals(other.identity); }
        JSONObject json() { return NativeStore.json("scope",scope,"relative",relative,"directory",directory,"size",size,"modified",modified,"identity",identity); }
        static Entry from(JSONObject json) throws IOException {
            if (json == null || json.optBoolean("directory", true) || json.optLong("size", -1) < 0) throw new IOException("待清理条目无效");
            return new Entry(json.optString("scope"), json.optString("relative"), false, json.optLong("size"), json.optLong("modified"), json.optString("identity"));
        }
    }
}
