package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/** Read-only playback matching using only the photo's explicitly saved audio link. */
public final class SlidePlaybackTimeline {
    private SlidePlaybackTimeline() { }

    public static final class Result {
        /** Detached, including nested crop/annotation objects; never store-owned JSON. */
        public final JSONObject slide;
        /** One-based position among all distinct photos in this report, including unlinked photos. */
        public final int pageNumber, totalPages;
        public final long offsetMs;

        private Result(JSONObject slide, int pageNumber, int totalPages, long offsetMs) {
            this.slide = slide;
            this.pageNumber = pageNumber;
            this.totalPages = totalPages;
            this.offsetMs = offsetMs;
        }
    }

    private static final class Page {
        final JSONObject value;
        final String id;
        final Long order;
        private String stableJson;
        Page(JSONObject value, String id) {
            this.value = value;
            this.id = id;
            this.order = integer(value.opt("order"), false);
        }
        String stableJson() {
            if (stableJson == null) stableJson = canonical(value);
            return stableJson;
        }
    }

    private static final Comparator<Page> PAGE_ORDER = new Comparator<Page>() {
        @Override public int compare(Page a, Page b) {
            // Missing/corrupt order is placed after valid persisted order values.
            int compared = a.order == null ? (b.order == null ? 0 : 1)
                    : b.order == null ? -1 : Long.compare(a.order, b.order);
            if (compared != 0) return compared;
            compared = a.id.compareTo(b.id);
            if (compared != 0) return compared;
            // Corrupt/repeated imports with the same id must not depend on array/key order.
            return a.stableJson().compareTo(b.stableJson());
        }
    };

    /**
     * A photo applies from its saved offset until the next photo of this recording.
     * Before the first linked photo there is no match. No wall clock, EXIF, order,
     * or photo from another report is used to infer a missing audio association.
     */
    public static Result find(JSONArray slides, String meetingId, String talkId,
                              String recordingId, long positionMs) {
        if (slides == null || !validId(meetingId) || !validId(talkId)
                || !validId(recordingId) || positionMs < 0) return null;
        List<Page> pages = new ArrayList<>();
        for (int i = 0; i < slides.length(); i++) {
            JSONObject slide = slides.optJSONObject(i);
            if (slide == null || !same(slide.opt("meetingId"), meetingId)
                    || !same(slide.opt("talkId"), talkId)) continue;
            Object id = slide.opt("id");
            if (!(id instanceof String) || !validId((String) id)) continue;
            pages.add(new Page(slide, (String) id));
        }
        Collections.sort(pages, PAGE_ORDER);

        Set<String> seen = new HashSet<>();
        Page selected = null;
        long selectedOffset = -1;
        int selectedPage = 0, total = 0;
        for (Page page : pages) {
            // NativeStore normally guarantees unique ids; avoid phantom pages if an
            // imported array nevertheless contains repeated copies of the same record.
            if (!seen.add(page.id)) continue;
            total++;
            if (!same(page.value.opt("recordingId"), recordingId)) continue;
            Long offset = integer(page.value.opt("audioOffsetMs"), true);
            if (offset == null || offset > positionMs || offset <= selectedOffset) continue;
            selected = page;
            selectedOffset = offset;
            selectedPage = total;
        }
        if (selected == null) return null;
        try {
            return new Result(new JSONObject(selected.value.toString()), selectedPage, total, selectedOffset);
        } catch (Exception invalidJson) {
            // Unserializable/corrupt metadata must not escape as shared mutable state.
            return null;
        }
    }

    private static boolean same(Object value, String expected) {
        return value instanceof String && expected.equals(value);
    }

    private static boolean validId(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** optLong accepts strings and truncates decimals; playback links must do neither. */
    private static Long integer(Object value, boolean nonnegative) {
        if (!(value instanceof Number)) return null;
        try {
            long result = new BigDecimal(value.toString()).longValueExact();
            return nonnegative && result < 0 ? null : result;
        } catch (NumberFormatException | ArithmeticException invalid) {
            return null;
        }
    }

    /** Stable tie-break only; sorting object keys avoids import serialization order. */
    private static String canonical(Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            List<String> keys = new ArrayList<>();
            Iterator<String> iterator = object.keys();
            while (iterator.hasNext()) keys.add(iterator.next());
            Collections.sort(keys);
            StringBuilder text = new StringBuilder("{");
            for (String key : keys) text.append(JSONObject.quote(key)).append(':')
                    .append(canonical(object.opt(key))).append(',');
            return text.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            StringBuilder text = new StringBuilder("[");
            for (int i = 0; i < array.length(); i++) text.append(canonical(array.opt(i))).append(',');
            return text.append(']').toString();
        }
        if (value instanceof String) return JSONObject.quote((String) value);
        return value == null ? "null" : value.toString();
    }
}
