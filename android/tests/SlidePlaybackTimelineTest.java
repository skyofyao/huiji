package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;

/** Synthetic host-JVM boundary checks; no audio, device, credentials or cloud calls. */
public final class SlidePlaybackTimelineTest {
    private static int checks;
    private static void check(boolean value, String label) {
        checks++;
        if (!value) throw new AssertionError(label);
    }
    private static JSONObject photo(String id, int order, Object recording, Object offset) throws Exception {
        return new JSONObject().put("id", id).put("meetingId", "meeting").put("talkId", "talk")
                .put("order", order).put("recordingId", recording).put("audioOffsetMs", offset);
    }
    private static SlidePlaybackTimeline.Result at(JSONArray slides, long position) {
        return SlidePlaybackTimeline.find(slides, "meeting", "talk", "audio", position);
    }
    private static void selected(JSONArray slides, long position, String id, int page, int total) {
        SlidePlaybackTimeline.Result result = at(slides, position);
        check(result != null, "match exists at " + position);
        check(id.equals(result.slide.optString("id")), "selected " + id + " at " + position);
        check(result.pageNumber == page, "all-photo page number at " + position);
        check(result.totalPages == total, "all-photo total at " + position);
    }
    public static void main(String[] arguments) throws Exception {
        JSONArray pages = new JSONArray()
                .put(photo("last", 8, "audio", 5000))
                .put(photo("other-recording", 5, "audio-2", 0))
                .put(photo("unlinked", 2, JSONObject.NULL, JSONObject.NULL))
                .put(photo("first", 3, "audio", 1000))
                .put(photo("second", 7, "audio", 3000))
                .put(photo("before", 1, "audio-2", 200));
        String original = pages.toString();
        check(at(pages, -1) == null, "negative playhead");
        check(at(pages, 0) == null, "blank interval at recording start");
        check(at(pages, 999) == null, "one millisecond before first photo");
        selected(pages, 1000, "first", 3, 6);
        selected(pages, 1001, "first", 3, 6);
        selected(pages, 2999, "first", 3, 6);
        selected(pages, 3000, "second", 5, 6);
        selected(pages, 4999, "second", 5, 6);
        selected(pages, 5000, "last", 6, 6);
        selected(pages, Long.MAX_VALUE, "last", 6, 6);
        check(pages.toString().equals(original), "lookup does not mutate input");
        SlidePlaybackTimeline.Result otherAudio = SlidePlaybackTimeline.find(pages, "meeting", "talk", "audio-2", 0);
        check(otherAudio != null && otherAudio.slide.optString("id").equals("other-recording"), "explicit second recording");

        JSONArray isolated = new JSONArray()
                .put(photo("same-talk-wrong-meeting", 1, "audio", 0).put("meetingId", "other"))
                .put(photo("same-meeting-wrong-talk", 2, "audio", 0).put("talkId", "other"))
                .put(photo("wrong-recording", 3, "other", 0))
                .put(photo("valid", 4, "audio", 100));
        check(at(isolated, 99) == null, "never cross meeting, talk or recording before first photo");
        selected(isolated, 100, "valid", 2, 2);
        check(SlidePlaybackTimeline.find(isolated, "other", "talk", "audio", 0).slide.optString("id").equals("same-talk-wrong-meeting"), "explicit other meeting");
        check(SlidePlaybackTimeline.find(isolated, "meeting", "other", "audio", 0).slide.optString("id").equals("same-meeting-wrong-talk"), "explicit other report");

        for (String value : new String[]{null, "", " ", "\t"}) {
            check(SlidePlaybackTimeline.find(pages, value, "talk", "audio", 2000) == null, "bad requested meeting");
            check(SlidePlaybackTimeline.find(pages, "meeting", value, "audio", 2000) == null, "bad requested talk");
            check(SlidePlaybackTimeline.find(pages, "meeting", "talk", value, 2000) == null, "bad requested recording");
        }
        check(at(null, 1000) == null && at(new JSONArray(), 1000) == null, "null and empty collections");
        check(at(new JSONArray("[null,4,\"not a page\",{},[]]"), 1000) == null, "malformed collection members ignored");

        Object[] invalidOffsets = {JSONObject.NULL, "", "0", "1000", "unknown", -1, -0.01,
                1.5, Boolean.TRUE, new JSONObject(), new JSONArray(), 1e40};
        for (Object offset : invalidOffsets) {
            JSONArray invalid = new JSONArray().put(photo("invalid", 0, "audio", offset));
            check(at(invalid, Long.MAX_VALUE) == null, "reject bad offset " + offset);
        }
        JSONObject missingOffset = photo("missing", 0, "audio", 0);
        missingOffset.remove("audioOffsetMs");
        check(at(new JSONArray().put(missingOffset), 0) == null, "missing offset");
        // JSONObject rejects non-finite numbers during normal persistence. A damaged
        // in-memory value is still rejected before any conversion can clamp it to zero.
        for (final double nonfinite : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            JSONObject damaged = new JSONObject(photo("damaged", 0, "audio", 0).toString()) {
                @Override public Object opt(String key) {
                    return "audioOffsetMs".equals(key) ? nonfinite : super.opt(key);
                }
            };
            check(at(new JSONArray().put(damaged), 1000) == null, "reject non-finite offset");
        }
        for (Object badRid : new Object[]{JSONObject.NULL, "", " ", 123, Boolean.TRUE}) {
            check(at(new JSONArray().put(photo("bad-rid", 0, badRid, 0)), 0) == null, "reject invalid saved recording id");
        }
        check(at(new JSONArray().put(photo("bad-meeting", 0, "audio", 0).put("meetingId", 123)), 0) == null, "meeting id never coerced");
        check(at(new JSONArray().put(photo("bad-talk", 0, "audio", 0).put("talkId", JSONObject.NULL)), 0) == null, "null talk never coerced");
        check(SlidePlaybackTimeline.find(new JSONArray().put(photo("bad-rid", 0, 123, 0)), "meeting", "talk", "123", 0) == null, "numeric recording id never coerced");
        check(at(new JSONArray().put(photo(" ", 0, "audio", 0)), 0) == null, "blank slide id ignored");

        selected(new JSONArray().put(photo("zero", 0, "audio", 0)), 0, "zero", 1, 1);
        selected(new JSONArray().put(photo("double-integer", 0, "audio", 1000.0)), 1000, "double-integer", 1, 1);
        SlidePlaybackTimeline.Result max = at(new JSONArray().put(photo("max", 0, "audio", Long.MAX_VALUE)), Long.MAX_VALUE);
        check(max != null && max.offsetMs == Long.MAX_VALUE, "exact long maximum retained");
        check(at(new JSONArray().put(photo("overflow", 0, "audio", 9223372036854775808.0)), Long.MAX_VALUE) == null, "double outside long range rejected");

        JSONArray ties = new JSONArray().put(photo("z", 8, "audio", 1000))
                .put(photo("b", 2, "audio", 1000)).put(photo("a", 2, "audio", 1000))
                .put(photo("earlier", 0, "audio", 999));
        selected(ties, 1000, "a", 2, 4);
        JSONArray reversed = new JSONArray();
        for (int i = ties.length() - 1; i >= 0; i--) reversed.put(ties.get(i));
        selected(reversed, 1000, "a", 2, 4);
        JSONObject duplicate = photo("a", 2, "audio", 1000).put("note", "z");
        JSONObject preferred = photo("a", 2, "audio", 1000).put("note", "a");
        JSONArray duplicates = new JSONArray().put(duplicate).put(photo("other", 3, JSONObject.NULL, JSONObject.NULL))
                .put(preferred).put(new JSONObject(preferred.toString()));
        SlidePlaybackTimeline.Result first = at(duplicates, 1000);
        check(first != null && first.totalPages == 2 && first.pageNumber == 1, "same ids counted once");
        check(first.slide.optString("note").equals("a"), "conflicting duplicate deterministic content");
        JSONArray dupReverse = new JSONArray().put(preferred).put(duplicate).put(duplicates.get(1));
        check(at(dupReverse, 1000).slide.toString().equals(first.slide.toString()), "duplicate outcome independent of insertion order");
        JSONObject shuffledKeys = new JSONObject().put("note", "a").put("audioOffsetMs", 1000).put("id", "a")
                .put("recordingId", "audio").put("order", 2).put("talkId", "talk").put("meetingId", "meeting");
        check(at(new JSONArray().put(duplicate).put(shuffledKeys), 1000).slide.optString("note").equals("a"), "duplicate outcome independent of key order");

        JSONObject nested = photo("nested", 1, "audio", 1000)
                .put("crop", new JSONObject().put("points", new JSONArray().put(10).put(20)));
        JSONArray nestedPages = new JSONArray().put(nested);
        SlidePlaybackTimeline.Result detached = at(nestedPages, 1500);
        detached.slide.put("note", "edited");
        detached.slide.getJSONObject("crop").getJSONArray("points").put(0, 999);
        check(!nested.has("note") && nested.getJSONObject("crop").getJSONArray("points").getInt(0) == 10, "returned nested JSON fully detached");
        check(at(nestedPages, 1500).slide.getJSONObject("crop").getJSONArray("points").getInt(0) == 10, "new lookup unaffected by previous result mutation");
        nested.put("audioOffsetMs", 2500);
        check(at(nestedPages, 2000) == null, "manual reassociation reflected immediately without stale cache");
        nested.put("recordingId", "other");
        check(at(nestedPages, 3000) == null, "manual recording change respected");
        check(detached.offsetMs == 1000, "prior result remains a detached snapshot");

        JSONArray misleading = new JSONArray().put(photo("wall-clock-only", 1, JSONObject.NULL, JSONObject.NULL)
                .put("capturedAt", "2026-10-27T10:00:01Z").put("createdAt", "2026-10-27T10:00:01Z")
                .put("timeMatch", new JSONObject().put("audioOffsetMs", 1000).put("recordingId", "audio")));
        check(at(misleading, 2000) == null, "never infer from timestamps or nested stale match evidence");
        System.out.println("SlidePlaybackTimelineTest: " + checks + " checks passed (synthetic host logic only)");
    }
}
