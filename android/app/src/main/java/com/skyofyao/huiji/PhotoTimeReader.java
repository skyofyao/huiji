package com.skyofyao.huiji;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;

/** Reads capture evidence from original bytes, never file mtime or import time. */
public final class PhotoTimeReader {
    private static final int MAX_EXIF = 4 * 1024 * 1024;
    private static final DateTimeFormatter EXIF_DATE = DateTimeFormatter
            .ofPattern("uuuu:MM:dd HH:mm:ss", Locale.US).withResolverStyle(ResolverStyle.STRICT);

    public static final class Result {
        public final long captureEpochMs, precisionMs, mediaStoreDateTakenMs;
        public final String source, confidence, warning, reason;
        public final String dateTimeOriginal, subSecTimeOriginal, offsetTimeOriginal, container;
        public Result(long captureEpochMs, long precisionMs, String source, String confidence,
                      String warning, String reason, String date, String subsec, String offset,
                      long mediaStoreDateTakenMs, String container) {
            this.captureEpochMs = captureEpochMs; this.precisionMs = precisionMs;
            this.source = source; this.confidence = confidence;
            this.warning = warning; this.reason = reason;
            this.dateTimeOriginal = date; this.subSecTimeOriginal = subsec;
            this.offsetTimeOriginal = offset; this.mediaStoreDateTakenMs = mediaStoreDateTakenMs;
            this.container = container;
        }
        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            try {
                j.put("captureEpochMs", captureEpochMs < 0 ? JSONObject.NULL : captureEpochMs)
                        .put("precisionMs", precisionMs).put("source", source).put("confidence", confidence)
                        .put("warning", warning).put("reason", reason).put("dateTimeOriginal", dateTimeOriginal)
                        .put("subSecTimeOriginal", subSecTimeOriginal).put("offsetTimeOriginal", offsetTimeOriginal)
                        .put("mediaStoreDateTakenMs", mediaStoreDateTakenMs < 0 ? JSONObject.NULL : mediaStoreDateTakenMs)
                        .put("container", container);
            } catch (Exception ignored) { }
            return j;
        }
    }

    /** Local MediaStore proof must refer to the same original bytes and metadata. */
    private static final class CatalogTime {
        long epochMs = -1;
        boolean originalIdentity;
    }

    public static Result read(Context context, Uri uri, File originalFile) {
        String[] tags = new String[]{"", "", "", ""};
        try (InputStream in = new BufferedInputStream(new FileInputStream(originalFile))) {
            tags = readTags(in);
        } catch (Exception ignored) { }
        CatalogTime catalog = readCatalog(context, uri, originalFile);
        return parse(tags[0], tags[1], tags[2], tags[3], catalog.epochMs, catalog.originalIdentity);
    }

    /** Public pure-Java entry point for fixture tests and explicit provenance checks. */
    public static Result parse(String date, String subsec, String offset, String container,
                               long catalogMs, boolean sameOriginalMediaStoreItem) {
        date = clean(date); subsec = clean(subsec); offset = clean(offset);
        String source = "exif_datetime_original";
        long precision = subsec.matches("[0-9]+") ? (subsec.length() == 1 ? 100 : subsec.length() == 2 ? 10 : 1) : 1000;
        try {
            if (date.isEmpty()) return result(-1, 0, "none", "missing", "照片缺少原始拍摄时间，请手动关联", "missing_capture_metadata",
                    date, subsec, offset, catalogMs, container);
            LocalDateTime local = LocalDateTime.parse(date, EXIF_DATE);
            if (local.getYear() < 2000 || local.getYear() > 2100) throw new IllegalArgumentException();
            int fractionMs = subsec.matches("[0-9]+") ? Integer.parseInt((subsec + "000").substring(0, 3)) : 0;
            if (!subsec.isEmpty() && !subsec.matches("[0-9]{1,9}"))
                return result(-1, 0, source, "missing", "原图的小数秒格式无效，请手动校准", "invalid_subsecond",
                        date, subsec, offset, catalogMs, container);
            if (offset.isEmpty()) {
                // A catalog value alone cannot prove which timezone the camera used. A same-byte
                // local MediaStore item plus matching wall components gives a reviewable candidate.
                long localAsUtc = local.toInstant(ZoneOffset.UTC).toEpochMilli() + fractionMs;
                long inferred = localAsUtc - catalogMs;
                long minute = Math.round(inferred / 60000.0) * 60000L;
                boolean plausible = catalogMs > 0 && sameOriginalMediaStoreItem
                        && minute >= -12 * 3600000L && minute <= 14 * 3600000L
                        && Math.abs(inferred - minute) < Math.max(1000, precision);
                return result(plausible ? catalogMs : -1, precision,
                        plausible ? "mediastore_exif_validated_timezone_unconfirmed" : source,
                        plausible ? "confirm" : "missing", "原图没有拍摄时区，请确认拍摄时间后手动关联",
                        plausible ? "timezone_needs_confirmation" : "missing_capture_timezone",
                        date, subsec, offset, catalogMs, container);
            }
            if (!offset.matches("[+-][0-9]{2}:[0-9]{2}")) throw new IllegalArgumentException();
            ZoneOffset zone = ZoneOffset.of(offset);
            long epoch = local.toInstant(zone).toEpochMilli() + fractionMs;
            boolean conflict = sameOriginalMediaStoreItem && catalogMs > 0 && Math.abs(catalogMs - epoch) > Math.max(1000, precision);
            return result(epoch, precision, "exif_original_with_offset", conflict ? "confirm" : "high",
                    conflict ? "原图拍摄时间与系统相册记录不一致，请手动校准" : precision >= 1000 ? "拍摄时间精度为 1 秒" : "",
                    conflict ? "conflicting_capture_metadata" : "ok", date, subsec, offset, catalogMs, container);
        } catch (Exception ignored) {
            return result(-1, 0, source, "missing", "原图拍摄时间格式无效，请手动校准", "invalid_capture_metadata",
                    date, subsec, offset, catalogMs, container);
        }
    }

    private static Result result(long epoch, long precision, String source, String confidence,
                                  String warning, String reason, String date, String subsec,
                                  String offset, long catalog, String container) {
        return new Result(epoch, precision, source, confidence, warning, reason, date, subsec, offset, catalog, container);
    }
    private static String clean(String s) { return s == null ? "" : s.replace("\u0000", "").trim(); }

    private static CatalogTime readCatalog(Context context, Uri uri, File file) {
        CatalogTime result = new CatalogTime();
        if (uri == null || !"content".equals(uri.getScheme()) || !"media".equals(uri.getAuthority())) return result;
        // Picker/cloud/documents URIs do not prove an original MediaStore row. Do not trust
        // their DATE_TAKEN as a substitute for EXIF, even if they return a numeric value.
        if (!uri.getPath().matches("/(external|external_primary|internal)/images/media/[0-9]+")) return result;
        try (Cursor c = context.getContentResolver().query(uri,
                new String[]{"datetaken", "_size", "mime_type", "is_pending"}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                result.epochMs = c.isNull(0) ? -1 : c.getLong(0);
                String mime = c.getString(2);
                result.originalIdentity = c.getLong(1) == file.length() && c.getInt(3) == 0
                        && mime != null && mime.startsWith("image/");
            }
        } catch (Exception ignored) { }
        return result;
    }

    /** JPEG APP1, PNG eXIf, and WebP EXIF contain the same bounded TIFF structure. */
    public static String[] readTags(InputStream source) throws IOException {
        DataInputStream in = new DataInputStream(source);
        byte[] signature = new byte[12]; in.readFully(signature);
        if ((signature[0] & 255) == 0xff && (signature[1] & 255) == 0xd8) {
            InputStream rest = new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(signature, 2, 10), in);
            DataInputStream jpeg = new DataInputStream(rest);
            for (int count = 0; count < 1024; count++) {
                int prefix = jpeg.readUnsignedByte();
                if (prefix != 0xff) throw new IOException("Invalid JPEG marker");
                int marker; do { marker = jpeg.readUnsignedByte(); } while (marker == 0xff);
                if (marker == 0xda || marker == 0xd9) break;
                if (marker == 0x01 || marker >= 0xd0 && marker <= 0xd7) continue;
                int size = jpeg.readUnsignedShort() - 2;
                if (size < 0) throw new IOException("Invalid JPEG segment");
                if (marker == 0xe1 && size <= MAX_EXIF) {
                    byte[] bytes = new byte[size]; jpeg.readFully(bytes);
                    if (bytes.length >= 6 && new String(bytes, 0, 6, StandardCharsets.US_ASCII).equals("Exif\u0000\u0000"))
                        return tiff(bytes, 6, "jpeg_exif");
                } else skipFully(jpeg, size);
            }
        } else if ((signature[0] & 255) == 137 && signature[1] == 'P' && signature[2] == 'N' && signature[3] == 'G') {
            InputStream rest = new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(signature, 8, 4), in);
            DataInputStream png = new DataInputStream(rest);
            for (int count = 0; count < 4096; count++) {
                long size = ((long) png.readInt()) & 0xffffffffL;
                byte[] type = new byte[4]; png.readFully(type);
                String name = new String(type, StandardCharsets.US_ASCII);
                if ("eXIf".equals(name) && size <= MAX_EXIF) {
                    byte[] bytes = new byte[(int) size]; png.readFully(bytes);
                    return tiff(bytes, 0, "png_exif");
                }
                if ("IEND".equals(name)) break;
                skipFully(png, size + 4);
            }
        } else if (new String(signature, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                && new String(signature, 8, 4, StandardCharsets.US_ASCII).equals("WEBP")) {
            for (int count = 0; count < 4096; count++) {
                byte[] type = new byte[4]; in.readFully(type);
                long size = Integer.reverseBytes(in.readInt()) & 0xffffffffL;
                if (new String(type, StandardCharsets.US_ASCII).equals("EXIF") && size <= MAX_EXIF) {
                    byte[] bytes = new byte[(int) size]; in.readFully(bytes);
                    int base = bytes.length >= 6 && bytes[0] == 'E' && bytes[1] == 'x' && bytes[2] == 'i' && bytes[3] == 'f' ? 6 : 0;
                    return tiff(bytes, base, "webp_exif");
                }
                skipFully(in, size + (size & 1));
            }
        }
        return new String[]{"", "", "", ""};
    }
    private static void skipFully(InputStream in, long bytes) throws IOException {
        while (bytes > 0) { long skipped = in.skip(bytes); if (skipped == 0) { if (in.read() < 0) throw new EOFException(); skipped = 1; } bytes -= skipped; }
    }
    private static String[] tiff(byte[] data, int base, String container) throws IOException {
        String[] tags = {"", "", "", container};
        if (data.length < base + 8) return tags;
        boolean little = data[base] == 'I' && data[base + 1] == 'I';
        if (!little && !(data[base] == 'M' && data[base + 1] == 'M')) return tags;
        if (u16(data, base + 2, little) != 42) return tags;
        long first = u32(data, base + 4, little);
        long exif = scanIfd(data, base, first, little, tags, false);
        if (exif > 0) scanIfd(data, base, exif, little, tags, true);
        return tags;
    }
    private static long scanIfd(byte[] d, int base, long offset, boolean little, String[] tags, boolean exif) throws IOException {
        if (offset < 8 || offset > d.length - base - 2) return 0;
        int start = base + (int) offset, count = u16(d, start, little);
        if (count > 4096 || (long) start + 2 + count * 12L > d.length) return 0;
        long pointer = 0;
        for (int i = 0; i < count; i++) {
            int p = start + 2 + i * 12, tag = u16(d, p, little), type = u16(d, p + 2, little);
            long size = u32(d, p + 4, little);
            if (!exif && tag == 0x8769 && type == 4 && size == 1) pointer = u32(d, p + 8, little);
            int index = tag == 0x9003 ? 0 : tag == 0x9291 ? 1 : tag == 0x9011 ? 2 : -1;
            if (index < 0 || type != 2 || size < 1 || size > 128) continue;
            long from = size <= 4 ? p + 8 : base + u32(d, p + 8, little);
            if (from < base || from + size > d.length) continue;
            tags[index] = clean(new String(d, (int) from, (int) size, StandardCharsets.US_ASCII));
        }
        return pointer;
    }
    private static int u16(byte[] d, int p, boolean little) throws IOException {
        if (p < 0 || p + 2 > d.length) throw new EOFException();
        return little ? (d[p] & 255) | (d[p + 1] & 255) << 8 : (d[p] & 255) << 8 | (d[p + 1] & 255);
    }
    private static long u32(byte[] d, int p, boolean little) throws IOException {
        if (p < 0 || p + 4 > d.length) throw new EOFException();
        return little ? (u16(d, p, true) | (long) u16(d, p + 2, true) << 16)
                : ((long) u16(d, p, false) << 16 | u16(d, p + 2, false));
    }
}
