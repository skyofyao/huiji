package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** JVM checks use persisted JSON and actual image-container EXIF bytes, no fake wall clock. */
public final class PhotoRecordingTimeTest {
    private static final long EPOCH = Instant.parse("2026-10-17T02:00:00Z").toEpochMilli();
    private static final long BOOT = 20_000_000_000L;
    private static int checks;
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
    private static PhotoTimeReader.Result photo(long ms, long precision) {
        return new PhotoTimeReader.Result(EPOCH + ms, precision, "exif_original_with_offset", "high", "", "ok", "", "", "+08:00", -1, "jpeg_exif");
    }
    private static JSONObject segment(long fromMs, long untilMs, long baseFrame) throws Exception {
        long begin = BOOT + fromMs * 1_000_000L, end = BOOT + untilMs * 1_000_000L;
        return new JSONObject().put("baseFrame", baseFrame).put("startBootTimeNs", begin)
                .put("endBootTimeNs", end).put("frames", (untilMs - fromMs) * 16)
                .put("anchorFrame", 0).put("anchorBootTimeNs", begin)
                .put("timestampSource", "audio_hardware_boottime").put("clockDiscontinuity", false)
                .put("wallClockAnchors", new JSONArray()
                        .put(new JSONObject().put("bootTimeNs", begin).put("epochMs", EPOCH + fromMs).put("frame", baseFrame))
                        .put(new JSONObject().put("bootTimeNs", end).put("epochMs", EPOCH + untilMs).put("frame", baseFrame + (untilMs - fromMs) * 16)));
    }
    private static JSONObject recording() throws Exception {
        return new JSONObject().put("id", "r1").put("talkId", "talk1").put("sampleRate", 16000).put("timingVersion", 2)
                .put("frames", 320000).put("durationMs", 20000).put("chunkCount", 1)
                .put("segments", new JSONArray().put(segment(0, 10000, 0)).put(segment(20000, 30000, 160000)));
    }
    private static void reason(RecordingTimeMatcher.Result r, String expected) { check(!r.matched && expected.equals(r.reason), "expected " + expected + ", got " + r.reason); }
    public static void main(String[] args) throws Exception {
        PhotoTimeReader.Result exact = PhotoTimeReader.parse("2026:10:17 10:00:01", "123", "+08:00", "jpeg_exif", -1, false);
        check(exact.captureEpochMs == EPOCH + 1123 && exact.precisionMs == 1 && "high".equals(exact.confidence), "explicit offset and milliseconds");
        PhotoTimeReader.Result tenths = PhotoTimeReader.parse("2026:10:17 10:00:01", "1", "+08:00", "jpeg_exif", -1, false);
        check(tenths.captureEpochMs == EPOCH + 1100 && tenths.precisionMs == 100, "subseconds preserve precision");
        PhotoTimeReader.Result noZone = PhotoTimeReader.parse("2026:10:17 10:00:01", "", "", "jpeg_exif", EPOCH + 1000, false);
        check(noZone.captureEpochMs < 0 && "missing_capture_timezone".equals(noZone.reason), "untrusted catalog cannot infer timezone");
        PhotoTimeReader.Result catalog = PhotoTimeReader.parse("2026:10:17 10:00:01", "", "", "jpeg_exif", EPOCH + 1000, true);
        check(catalog.captureEpochMs == EPOCH + 1000 && "confirm".equals(catalog.confidence), "same-byte catalog yields explicit review candidate");
        reason(RecordingTimeMatcher.match(catalog, new JSONArray().put(recording())), "timezone_needs_confirmation");
        check(PhotoTimeReader.parse("", "", "", "", EPOCH, true).captureEpochMs < 0, "bare DATE_TAKEN cannot masquerade as capture metadata");
        check("invalid_capture_metadata".equals(PhotoTimeReader.parse("2026:02:30 10:00:00", "", "+08:00", "", -1, false).reason), "invalid calendar date rejected");
        check("conflicting_capture_metadata".equals(PhotoTimeReader.parse("2026:10:17 10:00:01", "", "+08:00", "", EPOCH + 60000, true).reason), "metadata conflicts require confirmation");
        for (String kind : new String[]{"jpeg", "png", "webp"}) {
            String[] tags = PhotoTimeReader.readTags(new ByteArrayInputStream(image(kind, tiff())));
            check("2026:10:17 10:00:01".equals(tags[0]) && "123".equals(tags[1]) && "+08:00".equals(tags[2]), kind + " original EXIF decoded");
        }
        JSONObject rec = recording(); JSONArray records = new JSONArray().put(rec);
        RecordingTimeMatcher.Result first = RecordingTimeMatcher.match(photo(1123, 1), records, "talk1");
        check(first.matched && first.audioOffsetMs == 1123, "first segment frame offset");
        RecordingTimeMatcher.Result resumed = RecordingTimeMatcher.match(photo(22000, 1000), records, "talk1");
        check(resumed.matched && resumed.audioOffsetMs == 12500, "resume skips pause and centers one-second precision");
        reason(RecordingTimeMatcher.match(photo(15000, 1000), records), "paused_or_interrupted");
        reason(RecordingTimeMatcher.match(photo(9500, 1000), records), "time_precision_boundary");
        reason(RecordingTimeMatcher.match(photo(19500, 1000), records), "time_precision_boundary");
        reason(RecordingTimeMatcher.match(photo(31000, 1), records), "outside_recording");
        reason(RecordingTimeMatcher.match(photo(5000, 1), records, "different_talk"), "no_recordings");
        reason(RecordingTimeMatcher.match(photo(5000, 1), new JSONArray().put(rec).put(recording().put("id", "r2"))), "overlapping_recordings");
        reason(RecordingTimeMatcher.match(photo(5000, 1), new JSONArray().put(rec).put(recording().put("talkId", "other"))), "mixed_talks");
        JSONObject reopened = new JSONObject(rec.toString()); // no process-local service or clock required
        check(RecordingTimeMatcher.match(photo(22000, 1000), new JSONArray().put(reopened)).matched, "JSON restart reconstruction");
        JSONObject old = recording().put("timingVersion", 1);
        reason(RecordingTimeMatcher.match(photo(5000, 1), new JSONArray().put(old)), "missing_recording_clock_evidence");
        JSONObject changed = recording();
        changed.getJSONArray("segments").getJSONObject(0).getJSONArray("wallClockAnchors").getJSONObject(1).put("epochMs", EPOCH + 3600000);
        reason(RecordingTimeMatcher.match(photo(5000, 1), new JSONArray().put(changed)), "system_clock_changed");
        JSONObject open = recording(); JSONObject openSegment = open.getJSONArray("segments").getJSONObject(0);
        open.put("segments", new JSONArray().put(openSegment)); openSegment.put("endBootTimeNs", JSONObject.NULL).put("frames", 48000);
        reason(RecordingTimeMatcher.match(photo(5000, 1), new JSONArray().put(open)), "outside_acquired_audio");
        check(RecordingTimeMatcher.match(photo(2000, 1), new JSONArray().put(open)).matched, "active snapshot only uses acquired frames");
        JSONObject recoveredShort = recording().put("frames", 16000).put("durationMs", 1000);
        reason(RecordingTimeMatcher.match(photo(5000, 1), new JSONArray().put(recoveredShort)), "outside_acquired_audio");
        reason(RecordingTimeMatcher.match(photo(5000, 1), new JSONArray().put(recording().put("chunkCount", 0))), "no_audio_data");
        JSONObject stringNs = recording();
        for (int i = 0; i < stringNs.getJSONArray("segments").length(); i++) {
            JSONObject s = stringNs.getJSONArray("segments").getJSONObject(i);
            for (String key : new String[]{"startBootTimeNs", "endBootTimeNs", "anchorBootTimeNs"}) s.put(key, s.get(key).toString());
            for (int a = 0; a < s.getJSONArray("wallClockAnchors").length(); a++) {
                JSONObject anchor = s.getJSONArray("wallClockAnchors").getJSONObject(a);
                anchor.put("bootTimeNs", anchor.get("bootTimeNs").toString());
            }
        }
        check(RecordingTimeMatcher.match(photo(22000, 1000), new JSONArray().put(stringNs)).matched, "archive decimal nanoseconds accepted");
        AudioTimeline timeline = new AudioTimeline(); timeline.begin(BOOT, EPOCH); timeline.appendFrames(16000);
        timeline.sampleClock(BOOT + 1000000000L, EPOCH + 1000);
        timeline.sampleClock(BOOT + 2000000000L, EPOCH - 3600000);
        check(Boolean.TRUE.equals(timeline.segments().get(0).get("clockDiscontinuity")), "wall clock adjustment persisted");
        AudioTimeline pausedClock = new AudioTimeline(); pausedClock.begin(BOOT, EPOCH); pausedClock.appendFrames(16000);
        pausedClock.end(BOOT + 1000000000L, EPOCH + 1000);
        pausedClock.begin(BOOT + 20000000000L, EPOCH + 3620000);
        check(Boolean.TRUE.equals(pausedClock.segments().get(1).get("clockDiscontinuity")), "clock change during pause remains explicit on resume");
        System.out.println("PhotoRecordingTime: " + checks + " metadata, container, pause, boundary, clock, restart and snapshot checks passed");
    }
    private static byte[] tiff() {
        byte[] date = "2026:10:17 10:00:01\0".getBytes(StandardCharsets.US_ASCII), subsec = "123\0".getBytes(StandardCharsets.US_ASCII), offset = "+08:00\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer b = ByteBuffer.allocate(100).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        b.putShort((short) 1); entry(b, 0x8769, 4, 1, 26); b.putInt(0);
        b.position(26); b.putShort((short) 3); entry(b, 0x9003, 2, date.length, 68);
        entry(b, 0x9291, 2, subsec.length, 0x00333231); entry(b, 0x9011, 2, offset.length, 88); b.putInt(0);
        b.position(68); b.put(date); b.position(88); b.put(offset);
        return b.array();
    }
    private static void entry(ByteBuffer b, int tag, int type, int count, int value) { b.putShort((short) tag).putShort((short) type).putInt(count).putInt(value); }
    private static byte[] image(String kind, byte[] tiff) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(bytes);
        if ("jpeg".equals(kind)) {
            out.writeShort(0xffd8); out.writeShort(0xffe1); out.writeShort(tiff.length + 8); out.write("Exif\0\0".getBytes(StandardCharsets.US_ASCII)); out.write(tiff); out.writeShort(0xffd9);
        } else if ("png".equals(kind)) {
            out.write(new byte[]{(byte) 137, 'P', 'N', 'G', 13, 10, 26, 10}); out.writeInt(tiff.length); out.writeBytes("eXIf"); out.write(tiff); out.writeInt(0);
        } else {
            out.writeBytes("RIFF"); out.writeInt(Integer.reverseBytes(tiff.length + 12)); out.writeBytes("WEBP"); out.writeBytes("EXIF"); out.writeInt(Integer.reverseBytes(tiff.length)); out.write(tiff);
        }
        return bytes.toByteArray();
    }
}
