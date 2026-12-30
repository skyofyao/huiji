package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.Locale;

/** Subtitle files share the source recording's sample clock; no speech rewriting. */
public final class SubtitleUtils {
    private static final long MAX_TIME_MS = 24L * 60 * 60 * 1000;
    private SubtitleUtils() {}

    /** Reject malformed or out-of-order entries rather than silently dropping words. */
    public static JSONArray validate(JSONArray input) throws IOException {
        if (input == null || input.length() > 100000) throw new IOException("字幕分句数据无效或过大");
        JSONArray clean = new JSONArray();
        long previousStart = -1;
        try {
            for (int i = 0; i < input.length(); i++) {
                JSONObject row = input.getJSONObject(i);
                long start = integer(row.get("startMs")), end = integer(row.get("endMs"));
                if (start < 0 || end <= start || end > MAX_TIME_MS || start < previousStart)
                    throw new IOException("字幕时间无效，请重新查询或检查第 " + (i + 1) + " 句");
                Object textValue = row.get("text");
                if (!(textValue instanceof String)) throw new IOException("字幕文字格式无效");
                String rawText = (String) textValue;
                for (int p = 0; p < rawText.length(); p++) {
                    char c = rawText.charAt(p);
                    if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')
                        throw new IOException("字幕含有无效控制字符");
                }
                String text = rawText.replace("\r\n", "\n").replace('\r', '\n').trim();
                if (text.isEmpty() || text.length() > 20000) throw new IOException("字幕文字为空或过长");
                for (int p = 0; p < text.length(); p++) {
                    char c = text.charAt(p);
                    if ((c < 32 && c != '\n' && c != '\t') || c == 127)
                        throw new IOException("字幕含有无效控制字符");
                }
                String speaker = row.optString("speaker", "");
                if (speaker.length() > 128 || speaker.indexOf('\n') >= 0 || speaker.indexOf('\r') >= 0)
                    throw new IOException("字幕说话人标识无效");
                clean.put(new JSONObject().put("startMs", start).put("endMs", end)
                        .put("text", text).put("speaker", speaker));
                previousStart = start;
            }
            return clean;
        } catch (IOException e) { throw e; }
        catch (Exception e) { throw new IOException("字幕分句结构无效"); }
    }

    private static long integer(Object value) throws IOException {
        if (!(value instanceof Number)) throw new IOException("字幕时间必须是毫秒整数");
        Number n = (Number) value;
        long result = n.longValue();
        if (!Double.isFinite(n.doubleValue()) || n.doubleValue() != (double) result)
            throw new IOException("字幕时间必须是毫秒整数");
        return result;
    }

    public static String toSrt(JSONArray segments) throws IOException {
        return timed(segments, false);
    }
    public static String toVtt(JSONArray segments) throws IOException {
        return timed(segments, true);
    }
    public static String toTxt(JSONArray segments) throws IOException {
        JSONArray clean = validate(segments); StringBuilder out = new StringBuilder();
        for (int i = 0; i < clean.length(); i++) out.append(clean.optJSONObject(i).optString("text")).append('\n');
        return out.toString();
    }
    private static String timed(JSONArray segments, boolean web) throws IOException {
        JSONArray clean = validate(segments);
        StringBuilder out = new StringBuilder(web ? "WEBVTT\n\n" : "");
        for (int i = 0; i < clean.length(); i++) {
            JSONObject row = clean.optJSONObject(i);
            out.append(i + 1).append('\n').append(time(row.optLong("startMs"), web))
                    .append(" --> ").append(time(row.optLong("endMs"), web)).append('\n');
            String text = row.optString("text");
            // VTT text is markup: preserve literal spoken angle brackets and ampersands.
            if (web) text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            // A blank line terminates a cue in both formats.
            while (text.contains("\n\n")) text = text.replace("\n\n", "\n");
            out.append(text).append("\n\n");
        }
        return out.toString();
    }
    private static String time(long ms, boolean web) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d%c%03d", ms / 3600000,
                (ms / 60000) % 60, (ms / 1000) % 60, web ? '.' : ',', ms % 1000);
    }
}
