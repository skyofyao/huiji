"""Portable meeting-capture ZIP files. No account credentials enter this layer.

Original media are immutable: processing writes separate derivatives, and export
checks every original's import digest. Archives are always newly written STORE
ZIPs with UTF-8 flags, as required by both existing Android and web readers.
"""
from __future__ import annotations

import copy
import datetime as dt
import hashlib
import html
import json
import math
import os
from pathlib import Path
import re
import shutil
import struct
import tempfile
import threading
import uuid
import zlib
import zipfile

MAX_ARCHIVE_BYTES = 2 * 1024**3 - 1
MAX_MANIFEST_BYTES = 16 * 1024**2
MAX_FILES = 20_000
MAX_DURATION_MS = 30 * 24 * 3_600_000
COLLECTIONS = ("talks", "recordings", "slides", "videos", "marks", "transcripts")
MIME_EXT = {"image/jpeg":"jpg", "image/png":"png", "image/webp":"webp", "image/gif":"gif",
            "image/avif":"avif", "image/bmp":"bmp", "image/heic":"heic", "image/heif":"heif",
            "audio/webm":"webm", "video/webm":"webm", "audio/ogg":"ogg", "audio/mp4":"m4a",
            "video/mp4":"mp4", "audio/mpeg":"mp3", "audio/wav":"wav", "audio/x-wav":"wav", "audio/aac":"aac"}
_SENSITIVE = {"apikey", "apisecret", "secretkey", "accesskey", "accesskeyid", "accesskeysecret",
              "authorization", "password", "credential", "credentials", "token", "accesstoken",
              "refreshtoken", "xfyuncredentials", "appid"}
_CLOUD_STATE = {"orderid", "signaturerandom", "querycount", "lastqueryat", "estimatedms", "signature"}


class ArchiveError(ValueError):
    """An archive is incomplete, unsafe or incompatible; input is left intact."""


def _ok(condition, message):
    if not condition:
        raise ArchiveError(message)


def now_iso():
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _clean_key(key):
    return re.sub(r"[^a-z0-9]", "", key.lower())


def _sanitize(value, cloud=True, depth=0):
    _ok(depth < 40, "清单嵌套层数过多")
    if isinstance(value, dict):
        return {k: _sanitize(v, cloud, depth + 1) for k, v in value.items()
                if isinstance(k, str) and _clean_key(k) not in _SENSITIVE
                and not (cloud and _clean_key(k) in _CLOUD_STATE)}
    if isinstance(value, list):
        return [_sanitize(v, cloud, depth + 1) for v in value]
    _ok(value is None or isinstance(value, (str, bool, int, float)), "清单含非 JSON 内容")
    if isinstance(value, float):
        _ok(math.isfinite(value), "清单含非有限数字")
    if isinstance(value, str):
        _ok("\0" not in value, "清单含无效空字符")
        try:
            value.encode("utf-8")
        except UnicodeEncodeError as exc:
            raise ArchiveError("清单含无效 Unicode 字符") from exc
    return value


def _object(value, label):
    _ok(isinstance(value, dict), f"{label}不是对象")
    return value


def _text(value, label, maximum=2_000_000):
    _ok(isinstance(value, str) and len(value) <= maximum and "\0" not in value, f"{label}文字格式无效")
    return value


def _number(value, label, minimum=0, maximum=9_007_199_254_740_991, integer=False):
    _ok(type(value) in (int, float) and math.isfinite(value) and minimum <= value <= maximum,
        f"{label}数字无效")
    _ok(not integer or int(value) == value, f"{label}必须为整数")
    return value


def _id(value):
    _text(value, "记录 ID", 256)
    _ok(value and not any(ord(c) < 32 or ord(c) == 127 for c in value), "记录 ID 无效")
    return value


def hex_id(value):
    return _id(value).encode("utf-8").hex()


def safe_path(value):
    _text(value, "归档路径", 1024)
    _ok(bool(re.fullmatch(r"[A-Za-z0-9_./-]+", value)) and not value.startswith("/")
        and not value.endswith("/") and "//" not in value
        and all(c not in (".", "..") for c in value.split("/")), "归档路径不安全")
    # Windows treats some otherwise-legal ASCII paths as device names.
    _ok(not any(re.fullmatch(r"(?i:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\..*)?", p)
                or p.endswith((".", " ")) for p in value.split("/")), "归档路径含保留名称")
    return value


def media_path(kind, record):
    """Return the mandatory interoperable relative path for a media record."""
    _ok(kind in ("slides", "recordings", "videos"), "未知媒体分类")
    raw_mime = _text(record.get("mime"), "媒体格式", 200)
    _ok(not any(c in raw_mime for c in '\r\n<>"\''), "媒体格式含非法字符")
    mime = raw_mime.split(";", 1)[0].strip().lower()
    _ok(mime in MIME_EXT, "不支持的媒体格式")
    _ok(kind != "slides" or mime.startswith("image/"), "照片格式不匹配")
    _ok(kind != "videos" or mime == "video/mp4", "视频格式不匹配")
    _ok(kind != "recordings" or mime.startswith("audio/") or mime in ("video/mp4", "video/webm"), "录音格式不匹配")
    return f"media/{kind}/{hex_id(record.get('id'))}.{MIME_EXT[mime]}"


def crop_path(slide_id):
    return f"media/slides/{hex_id(slide_id)}.ppt.jpg"


def enhanced_path(recording_id):
    return f"media/recordings/{hex_id(recording_id)}.enhanced.wav"


def subtitle_path(transcript_id, format):
    _ok(format in ("srt", "vtt", "txt"), "字幕格式无效")
    return f"transcripts/{hex_id(transcript_id)}.{format}"


def _timestamp(value, label, nullable=False):
    if value is None and nullable:
        return
    if type(value) in (int, float):
        _number(value, label, 0, 8_640_000_000_000_000)
        return
    _text(value, label, 64)
    _ok(bool(re.fullmatch(r"\d{4}-\d{2}-\d{2}", value) or re.fullmatch(
        r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})", value)), f"{label}时间格式无效")
    try:
        dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ArchiveError(f"{label}时间无效") from exc


def _postprocess_timestamp(value, label):
    _timestamp(value, label)
    if type(value) in (int, float):
        _number(value, label, 0, 8_640_000_000_000_000, True)
    _ok(not isinstance(value, str) or "T" in value, f"{label}必须包含完整时间和时区")


def _nano(value, label, nullable=False):
    if value is None and nullable:
        return None
    _ok(type(value) in (str, int) and re.fullmatch(r"[0-9]{1,19}", str(value)) is not None
        and int(value) <= 9_223_372_036_854_775_807, f"{label}时钟无效")
    return int(value)


def _list(value, label, maximum):
    _ok(isinstance(value, list) and len(value) <= maximum, f"{label}数量或格式无效")
    return value


def validate_segments(segments, maximum=24 * 3_600_000):
    previous = -1
    result = []
    for row in _list(segments, "字幕", 100_000):
        _object(row, "字幕分段")
        start = _number(row.get("startMs"), "字幕起点", 0, maximum, True)
        end = _number(row.get("endMs"), "字幕终点", 0, maximum, True)
        text = _text(row.get("text"), "字幕", 20_000).replace("\r\n", "\n").replace("\r", "\n").strip()
        speaker = _text(row.get("speaker", ""), "说话人", 128)
        _ok(start >= previous and end > start and text, "字幕时间顺序或文字无效")
        _ok(not any(ord(c) < 32 and c not in "\n\t" or 127 <= ord(c) <= 159 for c in text), "字幕含控制字符")
        _ok(not any(c in "\r\n" or ord(c) < 32 or 127 <= ord(c) <= 159 for c in speaker), "说话人格式无效")
        result.append({**row, "startMs": int(start), "endMs": int(end), "text": text, "speaker": speaker})
        previous = start
    return result


def subtitle_text(segments, format):
    clean = validate_segments(segments)
    if format == "txt":
        return "".join(row["text"] + "\n" for row in clean)
    _ok(format in ("srt", "vtt"), "字幕格式无效")
    web = format == "vtt"
    result = "WEBVTT\n\n" if web else ""
    def clock(ms):
        return f"{ms // 3_600_000:02}:{ms // 60_000 % 60:02}:{ms // 1000 % 60:02}{'.' if web else ','}{ms % 1000:03}"
    for i, row in enumerate(clean, 1):
        text = row["text"]
        if web:
            text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        while "\n\n" in text:
            text = text.replace("\n\n", "\n")
        result += f"{i}\n{clock(row['startMs'])} --> {clock(row['endMs'])}\n{text}\n\n"
    return result


def _audio_reference(record, recordings):
    rid = record.get("recordingId")
    offset = record.get("audioOffsetMs")
    if rid is None:
        _ok(offset is None, "未关联录音的记录不能含音频位置")
    else:
        _id(rid)
        _ok(rid in recordings and recordings[rid]["talkId"] == record["talkId"], "录音引用不属于此报告")
        if offset is not None:
            _number(offset, "音频位置", 0, MAX_DURATION_MS)


def _rotation(value):
    _number(value, "旋转角度", 0, 270, True)
    _ok(value % 90 == 0, "旋转角度无效")


def _validate_crop(value, slide_id):
    _object(value, "PPT 裁剪")
    _ok(value.get("version") == 1, "PPT 裁剪版本无效")
    points = _list(value.get("points"), "PPT 四角", 8)
    _ok(len(points) == 8, "PPT 裁剪需要四个角点")
    for p in points:
        _number(p, "PPT 四角坐标", 0, 1)
    sign, area = 0, 0
    for i in range(4):
        a, b, c = i * 2, (i + 1) % 4 * 2, (i + 2) % 4 * 2
        cross = (points[b] - points[a]) * (points[c + 1] - points[b + 1]) - (points[b + 1] - points[a + 1]) * (points[c] - points[b])
        _ok(abs(cross) > .000001 and (not sign or math.copysign(1, cross) == sign), "PPT 四角必须依次组成凸四边形")
        sign = math.copysign(1, cross)
        area += points[a] * points[b + 1] - points[b] * points[a + 1]
    _ok(abs(area) / 2 > .0001, "PPT 裁剪区域过小")
    _rotation(value.get("baseRotation"))
    _ok(type(value.get("detected")) is bool, "PPT 检测标记无效")
    _postprocess_timestamp(value.get("updatedAt"), "PPT 裁剪时间")
    _ok(value.get("file") == crop_path(slide_id), "PPT 裁剪文件路径不匹配")


def validate_manifest(raw, *, allow_pending=False):
    """Validate documented fields, retaining harmless extension fields unchanged."""
    _object(raw, "会议清单")
    source = _sanitize(copy.deepcopy(raw))
    _ok(source.get("format") == "meeting-capture" and type(source.get("version")) in (int, float)
        and source["version"] in (1, 2, 3), "不支持此会议 ZIP 格式或版本")
    source["version"] = int(source["version"])
    version = source["version"]
    meeting = _object(source.get("meeting"), "会议")
    mid = _id(meeting.get("id"))
    for field, limit in (("title", 1000), ("date", 64), ("location", 2000)):
        _text(meeting.get(field), field, limit)
    if meeting["date"]:
        _timestamp(meeting["date"], "会议日期")
    for field in ("createdAt", "updatedAt"):
        _timestamp(meeting.get(field), field)
    ids = {mid}
    for kind in COLLECTIONS:
        if kind in ("videos", "transcripts") and kind not in source:
            _ok(kind != "videos" or version == 1, "清单缺少视频列表")
            source[kind] = []
        _list(source.get(kind), kind, 15_000 if kind in ("slides", "marks") else 2000)
        for record in source[kind]:
            _object(record, kind)
            rid = _id(record.get("id"))
            _ok(rid not in ids, "清单存在重复记录 ID")
            ids.add(rid)
            _ok(record.get("meetingId") == mid, "记录属于其他会议")
    talks = {v["id"] for v in source["talks"]}
    for kind in COLLECTIONS[1:]:
        for record in source[kind]:
            _ok(record.get("talkId") in talks, "记录引用不存在的报告")
    for talk in source["talks"]:
        for f, n in (("title",2000), ("speaker",1000), ("tags",10000), ("notes",2_000_000)):
            _text(talk.get(f), f, n)
        _timestamp(talk.get("createdAt"), "报告时间")
    recordings = {r["id"]: r for r in source["recordings"]}
    for record in source["recordings"]:
        _text(record.get("name"), "录音名称", 2000)
        _timestamp(record.get("startedAt"), "录音开始时间")
        _timestamp(record.get("endedAt"), "录音结束时间", True)
        _number(record.get("durationMs"), "录音时长", 0, MAX_DURATION_MS)
        _ok(record.get("status") in ("recording", "paused", "complete", "interrupted"), "录音状态无效")
        _number(record.get("chunkCount"), "录音块数", 0, 1, True)
        _ok(record["chunkCount"] or record["status"] == "interrupted", "无音频的录音应标记为中断")
        for f in ("sampleRate", "channels", "bitsPerSample"):
            if record.get(f) is not None:
                _number(record[f], f, 1, 384000 if f == "sampleRate" else 64, True)
        for f in ("frames", "persistedFrames", "persistedMs", "elapsedMs"):
            if record.get(f) is not None:
                _number(record[f], f, integer=True)
        if record.get("timingVersion") is not None:
            _number(record["timingVersion"], "录音时间版本", 1, 2, True)
        if record.get("timingClock") is not None:
            _ok(record["timingClock"] == "utc_boottime_frames", "录音时间基准无效")
        _validate_recording_timing(record)
        if record.get("enhancement") is not None:
            _ok(version >= 3 and record["chunkCount"] > 0, "增强音频缺少原音或版本无效")
            e = _object(record["enhancement"], "增强音频")
            _ok(e.get("version") == 1 and e.get("method") == "local-conservative-v1", "音频增强方式无效")
            _postprocess_timestamp(e.get("createdAt"), "增强时间")
            _number(e.get("frames"), "增强帧数", integer=True)
            _number(e.get("durationMs"), "增强时长", 0, MAX_DURATION_MS, True)
            _text(e.get("warning"), "增强说明", 2000)
            _ok(e.get("file") == enhanced_path(record["id"]), "增强音频文件路径不匹配")
    _ok(version >= 2 or not source["videos"], "版本 1 不能包含视频")
    for video in source["videos"]:
        _ok(video.get("mime") == "video/mp4", "视频格式必须为 video/mp4")
        _text(video.get("filename"), "视频名称", 2000)
        for f in ("createdAt", "startedAt"):
            _timestamp(video.get(f), f)
        _timestamp(video.get("endedAt"), "视频结束时间", True)
        _number(video.get("durationMs"), "视频时长", 0, MAX_DURATION_MS)
        for f in ("width", "height"):
            _number(video.get(f), f, 0, 16384, True)
        _rotation(video.get("rotation"))
        _ok(video.get("status") in ("complete", "interrupted") and video.get("muxStatus") in ("embedded", "failed", "silent"), "视频尚未保存完成")
        _ok(type(video.get("hasAudio")) is bool and video["hasAudio"] == (video["muxStatus"] == "embedded"), "视频声音状态无效")
        _audio_reference(video, recordings)
        start = _nano(video.get("videoStartBootTimeNs"), "视频开始时钟")
        end = _nano(video.get("videoEndBootTimeNs"), "视频结束时钟", True)
        _ok(end is None or end >= start, "视频时间顺序无效")
        _ok(video.get("alignmentSource") == "start_estimate", "视频对齐来源无效")
        _text(video.get("error"), "视频说明", 2000)
        _text(video.get("note"), "视频笔记")
        if video.get("audioHasGaps") is not None:
            _ok(type(video["audioHasGaps"]) is bool, "视频音频间断标记无效")
    for slide in source["slides"]:
        _timestamp(slide.get("createdAt"), "照片创建时间")
        _timestamp(slide.get("capturedAt"), "照片拍摄时间", True)
        _text(slide.get("filename"), "照片名称", 2000)
        _text(slide.get("note"), "照片笔记")
        for f in ("important", "question"):
            _ok(type(slide.get(f)) is bool, "照片标记无效")
        _number(slide.get("order"), "照片顺序", -1_000_000_000, 1_000_000_000)
        _rotation(slide.get("rotation"))
        _audio_reference(slide, recordings)
        if slide.get("captureBootTimeNs") is not None:
            _nano(slide["captureBootTimeNs"], "照片时钟")
        if slide.get("source") is not None:
            _ok(slide["source"] in ("camera", "gallery"), "照片来源无效")
        if slide.get("alignmentSource") is not None:
            _ok(slide["alignmentSource"] in ("sensor_timestamp", "shutter_estimate", "photo_exif", "photo_exif_offset", "media_store", "system_photo_time", "manual"), "照片对齐来源无效")
        if slide.get("timeMatch") is not None:
            match = _object(slide["timeMatch"], "照片时间匹配")
            _ok(type(match.get("matched")) is bool, "照片匹配标记无效")
            _audio_reference({**match, "talkId":slide["talkId"]}, recordings)
            _ok(not match["matched"] or match.get("recordingId") is not None and match.get("audioOffsetMs") is not None, "照片匹配缺少录音")
            for f in ("reason", "warning"):
                _text(match.get(f), f, 2000)
            if match.get("precisionMs") is not None:
                _number(match["precisionMs"], "照片匹配精度", 0, MAX_DURATION_MS, True)
        if slide.get("captureTime") is not None:
            capture = _object(slide["captureTime"], "照片拍摄时间证据")
            for f in ("captureEpochMs", "mediaStoreDateTakenMs"):
                if capture.get(f) is not None:
                    _number(capture[f], f, 0, 8_640_000_000_000_000, True)
            if capture.get("precisionMs") is not None:
                _number(capture["precisionMs"], "拍摄时间精度", 0, MAX_DURATION_MS, True)
            for f in ("source", "confidence", "container", "dateTimeOriginal", "subSecTimeOriginal", "offsetTimeOriginal", "warning", "reason"):
                if capture.get(f) is not None:
                    _text(capture[f], f, 2000 if f in ("warning","reason") else 100)
        if slide.get("audioTimestampSource") is not None:
            _text(slide["audioTimestampSource"], "音频时钟来源", 100)
        if slide.get("pptCrop") is not None:
            _ok(version >= 3, "旧版 ZIP 不能含 PPT 裁剪结果")
            _validate_crop(slide["pptCrop"], slide["id"])
    for mark in source["marks"]:
        _text(mark.get("type"), "标记类型", 100)
        _text(mark.get("text"), "标记内容")
        _timestamp(mark.get("createdAt"), "标记时间")
        _audio_reference(mark, recordings)
    paths = {"manifest.json", "summary.md", "index.html"}
    for kind in ("slides", "recordings", "videos"):
        for record in source[kind]:
            expected = media_path(kind, record)
            _ok(record.get("file") == expected, "媒体文件路径与记录不匹配")
            _add_path(paths, expected)
            feature = "pptCrop" if kind == "slides" else "enhancement" if kind == "recordings" else None
            if feature and record.get(feature) is not None:
                _add_path(paths, record[feature]["file"])
    _ok(version >= 3 or not source["transcripts"], "旧版 ZIP 不能含字幕")
    for transcript in source["transcripts"]:
        status = transcript.get("status")
        if allow_pending and status != "complete":
            continue
        _ok(status == "complete", "会议 ZIP 只能包含已完成字幕")
        rid = transcript.get("recordingId")
        _ok(rid in recordings and recordings[rid]["talkId"] == transcript["talkId"] and recordings[rid]["chunkCount"] > 0, "字幕缺少对应录音")
        _ok(transcript.get("provider") == "xfyun-file-llm" and transcript.get("source") in ("original", "enhanced"), "字幕识别来源无效")
        _ok(transcript["source"] != "enhanced" or recordings[rid].get("enhancement") is not None, "字幕缺少增强音频")
        for f in ("createdAt", "updatedAt"):
            _postprocess_timestamp(transcript.get(f), f)
        transcript["segments"] = validate_segments(transcript.get("segments"), min(24 * 3_600_000, math.ceil(recordings[rid]["durationMs"]) + 1000))
        files = _object(transcript.get("files"), "字幕文件")
        for fmt in ("srt", "vtt", "txt"):
            expected = subtitle_path(transcript["id"], fmt)
            _ok(files.get(fmt) == expected, "字幕文件路径与记录不匹配")
            _add_path(paths, expected)
    _ok(len(paths) <= MAX_FILES, "会议文件数量过多")
    return source


def _add_path(paths, path):
    safe_path(path)
    _ok(path not in paths, "清单含重复媒体路径")
    paths.add(path)


def _validate_recording_timing(record):
    previous_end = -1
    segments = _list(record.get("segments") if record.get("segments") is not None else [], "录音采样片段", 20_000)
    for index, segment in enumerate(segments):
        _object(segment, "采样片段")
        for f in ("baseFrame", "frames", "anchorFrame"):
            _number(segment.get(f), f, integer=True)
        start = _nano(segment.get("startBootTimeNs"), "片段开始时钟")
        end = _nano(segment.get("endBootTimeNs"), "片段结束时钟", True)
        _nano(segment.get("anchorBootTimeNs"), "采样锚点时钟")
        _ok(start >= previous_end and (end is None or end >= start), "录音片段时间顺序无效")
        _ok(end is not None or index == len(segments) - 1, "未结束的录音片段必须位于末尾")
        previous_end = end if end is not None else -1
        _text(segment.get("timestampSource"), "采样时钟来源", 100)
        _ok(segment["timestampSource"] in ("audio_hardware_boottime", "start_estimate"), "录音时间依据无效")
        if segment.get("clockDiscontinuity") is not None:
            _ok(type(segment["clockDiscontinuity"]) is bool, "采样时钟中断标记无效")
        previous_boot = -1
        for anchor in _list(segment.get("wallClockAnchors") if segment.get("wallClockAnchors") is not None else [], "实时时钟锚点", 200_000):
            boot = _nano(anchor.get("bootTimeNs"), "实时时钟锚点")
            _ok(boot >= start and boot > previous_boot and (end is None or boot <= end), "实时时钟锚点顺序无效")
            previous_boot = boot
            _number(anchor.get("epochMs"), "实时时钟", 0, 8_640_000_000_000_000, True)
            _number(anchor.get("frame"), "实时时钟帧", integer=True)
    for event in _list(record.get("events") if record.get("events") is not None else [], "录音事件", 20_000):
        _text(event.get("type"), "事件类型", 100)
        _text(event.get("reason"), "事件原因", 2000)
        _timestamp(event.get("at"), "事件时间")
        _nano(event.get("bootTimeNs"), "事件时钟")
        _number(event.get("offsetMs"), "事件位置", 0, MAX_DURATION_MS)


def _expected_paths(manifest, *, subtitles=True):
    paths = {"manifest.json", "summary.md", "index.html"}
    for kind in ("slides", "recordings", "videos"):
        for record in manifest[kind]:
            paths.add(record["file"])
            feature = "pptCrop" if kind == "slides" else "enhancement" if kind == "recordings" else None
            if feature and record.get(feature) is not None:
                paths.add(record[feature]["file"])
    if subtitles:
        for transcript in manifest["transcripts"]:
            if transcript.get("status") == "complete":
                paths.update(transcript["files"].values())
    return paths


def _json_bytes(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, indent=2).encode("utf-8")


def _json_read(data):
    def pairs(items):
        result = {}
        for key, value in items:
            _ok(key not in result, "JSON 存在重复字段")
            result[key] = value
        return result
    try:
        return json.loads(data.decode("utf-8"), object_pairs_hook=pairs,
                          parse_constant=lambda _: (_ for _ in ()).throw(ArchiveError("JSON 含无效数字")))
    except (UnicodeError, json.JSONDecodeError, RecursionError) as exc:
        raise ArchiveError("会议清单不是有效 UTF-8 JSON") from exc


def _file_hash(path):
    digest = hashlib.sha256()
    with open(path, "rb") as src:
        for chunk in iter(lambda: src.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _atomic_json(path, value):
    data = _json_bytes(value)
    _ok(len(data) <= MAX_MANIFEST_BYTES + 4 * 1024**2, "本地项目元数据过大")
    pending = path.with_name(path.name + ".pending-" + uuid.uuid4().hex)
    try:
        with open(pending, "xb") as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(pending, path)
    finally:
        pending.unlink(missing_ok=True)


class _CheckedZip:
    def __init__(self, path):
        self.path = Path(path)
        self.zip = None

    def __enter__(self):
        _ok(self.path.is_file() and 22 <= self.path.stat().st_size <= MAX_ARCHIVE_BYTES, "请选择小于 2GB 的完整会议 ZIP")
        try:
            self.zip = zipfile.ZipFile(self.path, "r")
            self._validate_structure()
            return self
        except (OSError, zipfile.BadZipFile, NotImplementedError, struct.error) as exc:
            if self.zip:
                self.zip.close()
            raise ArchiveError("ZIP 文件损坏或格式不受支持") from exc
        except Exception:
            if self.zip:
                self.zip.close()
            raise

    def __exit__(self, *args):
        self.zip.close()

    def _validate_structure(self):
        entries = self.zip.infolist()
        _ok(0 < len(entries) <= MAX_FILES and not self.zip.comment, "ZIP 文件数量或备注格式不受支持")
        names, folded, total = set(), set(), 0
        with open(self.path, "rb") as src:
            src.seek(-22, 2)
            end = struct.unpack("<4s4H2IH", src.read(22))
            _ok(end[0] == b"PK\x05\x06" and end[1:3] == (0, 0) and end[3] == end[4] == len(entries)
                and end[7] == 0 and end[5] + end[6] == self.path.stat().st_size - 22,
                "ZIP 分卷、ZIP64 或附加内容不受支持")
            expected = 0
            for info in sorted(entries, key=lambda x: x.header_offset):
                name = safe_path(info.filename)
                _ok(name.isascii() and name not in names and name.lower() not in folded, "ZIP 路径重复或大小写冲突")
                names.add(name); folded.add(name.lower())
                _ok(not info.is_dir() and not info.extra and not info.comment and info.flag_bits in (0, 0x800)
                    and info.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED), "ZIP 条目格式不受支持")
                mode = info.external_attr >> 16
                _ok(mode & 0o170000 != 0o120000, "ZIP 不得包含符号链接")
                _ok(info.header_offset == expected and info.file_size <= MAX_ARCHIVE_BYTES, "ZIP 文件重叠或存在未声明内容")
                total += info.file_size
                _ok(total <= MAX_ARCHIVE_BYTES, "ZIP 解压内容超过 2GB")
                src.seek(info.header_offset)
                local = struct.unpack("<4s5H3I2H", src.read(30))
                _ok(local[0] == b"PK\x03\x04" and local[2] == info.flag_bits and local[3] == info.compress_type
                    and local[6] == info.CRC and local[7] == info.compress_size and local[8] == info.file_size
                    and local[10] == 0, "ZIP 文件头与目录不一致")
                _ok(src.read(local[9]) == name.encode("ascii"), "ZIP 文件名与目录不一致")
                expected = src.tell() + info.compress_size
                _ok(expected <= end[6], "ZIP 文件内容越界")
            _ok(expected == end[6], "ZIP 数据区存在未声明内容")
        self.names = names
        self.sizes = {i.filename: i.file_size for i in entries}
        _ok(self.sizes.get("manifest.json", MAX_MANIFEST_BYTES + 1) <= MAX_MANIFEST_BYTES, "ZIP 缺少有效会议清单")
        _ok(self.sizes.get("summary.md", MAX_MANIFEST_BYTES + 1) <= MAX_MANIFEST_BYTES
            and self.sizes.get("index.html", 64 * 1024**2 + 1) <= 64 * 1024**2, "ZIP 阅读文件缺失或过大")

    def read(self, name, maximum):
        _ok(name in self.names and self.sizes[name] <= maximum, "ZIP 文件缺失或过大")
        try:
            with self.zip.open(name) as src:
                data = src.read(maximum + 1)
                _ok(len(data) == self.sizes[name] and len(data) <= maximum, "ZIP 内容长度不一致")
                return data
        except (zipfile.BadZipFile, EOFError, zlib.error) as exc:
            raise ArchiveError("ZIP 校验失败") from exc

    def extract(self, name, target):
        target.parent.mkdir(parents=True, exist_ok=True)
        digest, count = hashlib.sha256(), 0
        try:
            with self.zip.open(name) as src, open(target, "xb") as out:
                for chunk in iter(lambda: src.read(1024 * 1024), b""):
                    count += len(chunk)
                    _ok(count <= self.sizes[name], "ZIP 解压内容超过声明长度")
                    digest.update(chunk)
                    out.write(chunk)
                out.flush(); os.fsync(out.fileno())
            _ok(count == self.sizes[name], "ZIP 内容被截断")
            return digest.hexdigest()
        except (zipfile.BadZipFile, EOFError, zlib.error) as exc:
            raise ArchiveError("ZIP 文件 CRC 校验失败") from exc


def _wav_info(path):
    with open(path, "rb") as src:
        h = src.read(44)
    _ok(len(h) == 44 and h[:4] == b"RIFF" and h[8:16] == b"WAVEfmt " and h[36:40] == b"data", "增强音频需要标准 PCM WAV 原音")
    length, fmtlen, fmt, channels, rate, byte_rate, align, bits, size = struct.unpack_from("<I4x4xIHHIIHH4xI", h, 4)
    frame = channels * bits // 8
    _ok(fmtlen == 16 and fmt == 1 and 1 <= channels <= 8 and bits in (8,16,24,32)
        and 8000 <= rate <= 384000 and frame > 0 and size % frame == 0
        and align == frame and byte_rate == rate * frame and path.stat().st_size == size + 44
        and length == size + 36, "WAV 采样参数或长度无效")
    return rate, channels, bits, size // frame


def _validate_mp4(path):
    size, position, found, count = path.stat().st_size, 0, set(), 0
    with open(path, "rb") as src:
        while position < size:
            count += 1
            _ok(size - position >= 8 and count <= 100_000, "MP4 结构损坏")
            src.seek(position)
            length, tag = struct.unpack(">I4s", src.read(8))
            header = 8
            if length == 1:
                _ok(size - position >= 16, "MP4 结构损坏")
                length = struct.unpack(">Q", src.read(8))[0]; header = 16
            elif length == 0:
                length = size - position
            _ok(header <= length <= size - position, "MP4 文件被截断")
            if tag == b"ftyp":
                _ok(position == 0 and length >= 16, "MP4 类型无效")
            if tag in (b"moov", b"mdat"):
                _ok(length > header, "MP4 缺少索引或媒体")
            found.add(tag); position += length
    _ok({b"ftyp", b"moov", b"mdat"} <= found, "MP4 未保存完整")


def _validate_media(root, manifest):
    for kind in ("slides", "recordings", "videos"):
        for record in manifest[kind]:
            path = root / record["file"]
            _ok(path.is_file() and not path.is_symlink(), "媒体文件缺失")
            size = path.stat().st_size
            with open(path, "rb") as src:
                h = src.read(32)
            mime = record["mime"].split(";", 1)[0].strip().lower()
            if kind == "slides":
                _ok(0 < size <= 100 * 1024**2 and _image_signature(h, mime), "照片内容与格式不符")
            elif kind == "videos":
                _validate_mp4(path)
            elif record["chunkCount"] == 0:
                _ok(size == 0, "空录音含未声明音频")
            else:
                valid = (mime in ("audio/webm", "video/webm") and h.startswith(b"\x1aE\xdf\xa3")
                         or mime == "audio/ogg" and h.startswith(b"OggS")
                         or mime in ("audio/mp4", "video/mp4") and h[4:8] == b"ftyp"
                         or mime in ("audio/wav", "audio/x-wav") and h[:4] == b"RIFF" and h[8:12] == b"WAVE"
                         or mime == "audio/mpeg" and (h.startswith(b"ID3") or len(h) > 1 and h[0] == 255 and h[1] & 0xe0 == 0xe0)
                         or mime == "audio/aac" and len(h) > 1 and h[0] == 255 and h[1] & 0xf6 == 0xf0)
                _ok(size > 0 and valid, "录音内容与格式不符")
            if kind == "slides" and record.get("pptCrop"):
                derived = root / record["pptCrop"]["file"]
                _ok(derived.is_file() and not derived.is_symlink() and 5 <= derived.stat().st_size <= 100 * 1024**2, "裁剪图缺失或过大")
                with open(derived, "rb") as src:
                    prefix = src.read(3); src.seek(-2, 2); tail = src.read(2)
                _ok(prefix == b"\xff\xd8\xff" and tail == b"\xff\xd9", "裁剪 JPEG 不完整")
            if kind == "recordings" and record.get("enhancement"):
                derived = root / record["enhancement"]["file"]
                _ok(derived.is_file() and not derived.is_symlink(), "增强音频缺失")
                original_info = _wav_info(path)
                _ok(original_info == _wav_info(derived), "增强音频改变了原音的采样格式或帧数")
                rate, channels, bits, frames = original_info
                for field, actual in (("sampleRate",rate), ("channels",channels), ("bitsPerSample",bits), ("frames",frames)):
                    _ok(record.get(field) is None or record[field] == actual, "原音采样参数与清单不符")
                _ok(record["enhancement"]["frames"] == frames and record["enhancement"]["durationMs"] == frames * 1000 // rate, "增强音频时长与实际帧数不符")


def _image_signature(h, mime):
    if mime == "image/jpeg": return h.startswith(b"\xff\xd8\xff")
    if mime == "image/png": return h.startswith(b"\x89PNG\r\n\x1a\n")
    if mime == "image/gif": return h[:6] in (b"GIF87a", b"GIF89a")
    if mime == "image/webp": return h[:4] == b"RIFF" and h[8:12] == b"WEBP"
    if mime == "image/bmp": return h.startswith(b"BM")
    if mime in ("image/avif", "image/heic", "image/heif"):
        brands = (b"avif",b"avis") if mime == "image/avif" else (b"heic",b"heix",b"hevc",b"hevx",b"mif1",b"msf1")
        return h[4:8] == b"ftyp" and any(b in h[8:32] for b in brands)
    return False


class Project:
    """An imported local project; manifest may be edited by processing modules."""
    def __init__(self, root, manifest, *, source=None, original_hashes=None, jobs=None, warnings=None):
        self.root = Path(root).resolve()
        self.manifest = manifest
        self.source = source or {}
        self.original_hashes = original_hashes or {}
        self.jobs = jobs or {}
        self.warnings = warnings or []
        self.lock = threading.RLock()

    def media_path(self, record_or_relative):
        relative = record_or_relative["file"] if isinstance(record_or_relative, dict) else record_or_relative
        relative = safe_path(relative)
        target = self.root / relative
        _ok(target.resolve().is_relative_to(self.root), "本地媒体路径越界")
        return target

    @classmethod
    def import_zip(cls, zip_path, workspace_parent):
        source_path = Path(zip_path).resolve()
        parent = Path(workspace_parent).resolve()
        parent.mkdir(parents=True, exist_ok=True)
        staging = Path(tempfile.mkdtemp(prefix=".import-", dir=parent))
        try:
            with _CheckedZip(source_path) as archive:
                original = _json_read(archive.read("manifest.json", MAX_MANIFEST_BYTES))
                manifest = validate_manifest(original)
                _ok(archive.names == _expected_paths(manifest), "ZIP 缺少媒体文件或包含未声明文件")
                original_hashes = {}
                originals = {r["file"] for kind in ("slides", "recordings", "videos") for r in manifest[kind]}
                for name in sorted(archive.names):
                    # Read-only documents supplied by an archive are never executed or copied.
                    if name in ("manifest.json", "summary.md", "index.html"):
                        archive.read(name, 64 * 1024**2 if name == "index.html" else MAX_MANIFEST_BYTES)
                        continue
                    digest = archive.extract(name, staging / name)
                    if name in originals:
                        original_hashes[name] = digest
                _validate_media(staging, manifest)
                for transcript in manifest["transcripts"]:
                    for fmt, name in transcript["files"].items():
                        _ok((staging / name).read_bytes() == subtitle_text(transcript["segments"], fmt).encode("utf-8"), "字幕文件与清单文字不一致")
            _atomic_json(staging / "original-manifest.json", _sanitize(original))
            title = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", manifest["meeting"]["title"]).strip(" .")[:60] or "会议"
            destination = parent / (title + "-" + uuid.uuid4().hex[:10])
            project = cls(staging, manifest, source={"path":str(source_path), "sha256":_file_hash(source_path)}, original_hashes=original_hashes)
            project.save()
            os.replace(staging, destination)
            project.root = destination
            return project
        except Exception:
            shutil.rmtree(staging, ignore_errors=True)
            raise

    @classmethod
    def load(cls, project_dir):
        root = Path(project_dir).resolve()
        path = root / "project.json"
        _ok(path.is_file() and path.stat().st_size <= MAX_MANIFEST_BYTES + 4 * 1024**2, "本地项目文件缺失或过大")
        data = _json_read(path.read_bytes())
        _ok(data.get("format") == "huiji-desktop-project" and data.get("version") == 1, "本地项目版本不受支持")
        manifest = validate_manifest(data.get("manifest"), allow_pending=True)
        project = cls(root, manifest, source=data.get("source"), original_hashes=data.get("originalHashes"), jobs=data.get("jobs"), warnings=data.get("warnings"))
        for relative in _expected_paths(manifest, subtitles=False) - {"manifest.json", "summary.md", "index.html"}:
            _ok(project.media_path(relative).is_file(), "项目媒体文件缺失")
        _validate_media(root, manifest)
        return project

    def ensure_archive_paths(self):
        """Fill canonical output paths after adding a derivative or subtitle."""
        for kind in ("slides", "recordings", "videos"):
            for record in self.manifest[kind]:
                record["file"] = media_path(kind, record)
                if kind == "slides" and record.get("pptCrop"):
                    record["pptCrop"]["file"] = crop_path(record["id"])
                if kind == "recordings" and record.get("enhancement"):
                    record["enhancement"]["file"] = enhanced_path(record["id"])
        for transcript in self.manifest.get("transcripts", []):
            if transcript.get("status") == "complete":
                transcript["files"] = {fmt:subtitle_path(transcript["id"],fmt) for fmt in ("srt","vtt","txt")}
        self.manifest.setdefault("videos", [])
        self.manifest.setdefault("transcripts", [])
        self.manifest["version"] = 3

    def save(self):
        with self.lock:
            self.ensure_archive_paths()
            self.manifest = _sanitize(self.manifest)
            # Remote order state is deliberately isolated from portable meeting data.
            _atomic_json(self.root / "project.json", {"format":"huiji-desktop-project", "version":1,
                "manifest":self.manifest, "source":self.source, "originalHashes":self.original_hashes,
                "jobs":_sanitize(self.jobs, cloud=False), "warnings":self.warnings, "savedAt":now_iso()})

    def export_report(self, talk_id, zip_path):
        output = Path(zip_path).resolve()
        _ok(output.suffix.lower() == ".zip", "导出文件必须使用 .zip 扩展名")
        _ok(not output.exists(), "导出目标已存在，请选择新文件名")
        _ok(output != Path(self.source.get("path", "__no_source__")).resolve(), "不能覆盖导入的原始 ZIP")
        output.parent.mkdir(parents=True, exist_ok=True)
        with self.lock:
            self.ensure_archive_paths()
            manifest = _sanitize(copy.deepcopy(self.manifest))
            _ok(any(t["id"] == talk_id for t in manifest["talks"]), "请选择一场有效报告")
            manifest["talks"] = [t for t in manifest["talks"] if t["id"] == talk_id]
            for kind in COLLECTIONS[1:]:
                manifest[kind] = [v for v in manifest[kind] if v.get("talkId") == talk_id and (kind != "transcripts" or v.get("status") == "complete")]
            manifest["version"] = 3
            manifest = validate_manifest(manifest)
            _validate_media(self.root, manifest)
            for kind in ("slides", "recordings", "videos"):
                for record in manifest[kind]:
                    expected = self.original_hashes.get(record["file"])
                    _ok(expected is not None and _file_hash(self.media_path(record)) == expected, "原始媒体已发生变化，请重新导入原始 ZIP")
            manifest["exportedAt"] = int(dt.datetime.now(dt.timezone.utc).timestamp() * 1000)
            content = _json_bytes(manifest)
            _ok(len(content) <= MAX_MANIFEST_BYTES, "会议清单超过 16MB")
            entries = [("manifest.json", content), ("summary.md", render_summary(manifest).encode("utf-8")),
                       ("index.html", render_reader(manifest).encode("utf-8"))]
            for name in sorted(_expected_paths(manifest, subtitles=False) - {"manifest.json", "summary.md", "index.html"}):
                entries.append((name, self.media_path(name)))
            for transcript in manifest["transcripts"]:
                for fmt, name in transcript["files"].items():
                    entries.append((name, subtitle_text(transcript["segments"],fmt).encode("utf-8")))
            pending = output.with_name(output.name + ".pending-" + uuid.uuid4().hex)
            created_output = False
            try:
                _write_stored_zip(pending, entries)
                # Reopen and CRC-verify the exact archive before publishing it.
                with _CheckedZip(pending) as verify:
                    _ok(verify.names == _expected_paths(manifest), "导出 ZIP 自检失败")
                    for name in verify.names:
                        with verify.zip.open(name) as src:
                            for _ in iter(lambda: src.read(1024 * 1024), b""):
                                pass
                # Exclusive publication prevents an unexpected concurrent overwrite.
                try:
                    os.link(pending, output)
                    created_output = True
                except FileExistsError:
                    raise
                except OSError:
                    # FAT/external drives need a copy; clean a partial copy on error.
                    with open(output, "xb") as target:
                        created_output = True
                        with open(pending, "rb") as src:
                            shutil.copyfileobj(src, target, 1024 * 1024)
                        target.flush(); os.fsync(target.fileno())
            except Exception:
                # Only remove a file that this export created, never an existing target.
                if created_output:
                    output.unlink()
                raise
            finally:
                pending.unlink(missing_ok=True)
            return output


def _write_stored_zip(path, entries):
    _ok(0 < len(entries) <= MAX_FILES, "导出文件数量过多")
    sizes, checksums = [], []
    total = 22
    for name, content in entries:
        safe_path(name)
        size, crc = 0, 0
        if isinstance(content, bytes):
            size, crc = len(content), zlib.crc32(content)
        else:
            with open(content, "rb") as src:
                for chunk in iter(lambda: src.read(1024 * 1024), b""):
                    size += len(chunk); crc = zlib.crc32(chunk, crc)
        sizes.append(size); checksums.append(crc & 0xffffffff)
        total += 30 + len(name) + size + 46 + len(name)
        _ok(total <= MAX_ARCHIVE_BYTES, "导出 ZIP 超过 2GB，请拆分报告")
    offsets = []
    with open(path, "xb") as out:
        for (name, content), size, crc in zip(entries, sizes, checksums):
            encoded = name.encode("ascii"); offsets.append(out.tell())
            out.write(struct.pack("<4s5H3I2H", b"PK\x03\x04",20,0x800,0,0,0x21,crc,size,size,len(encoded),0))
            out.write(encoded)
            if isinstance(content, bytes): out.write(content)
            else:
                copied, actual_crc = 0, 0
                with open(content, "rb") as src:
                    for chunk in iter(lambda: src.read(1024 * 1024), b""):
                        copied += len(chunk); actual_crc = zlib.crc32(chunk, actual_crc); out.write(chunk)
                _ok(copied == size and actual_crc & 0xffffffff == crc, "导出期间媒体文件发生变化")
        central = out.tell()
        for (name, _), size, crc, offset in zip(entries, sizes, checksums, offsets):
            encoded = name.encode("ascii")
            out.write(struct.pack("<4s6H3I5H2I",b"PK\x01\x02",20,20,0x800,0,0,0x21,crc,size,size,len(encoded),0,0,0,0,0,offset))
            out.write(encoded)
        length = out.tell() - central
        out.write(struct.pack("<4s4H2IH",b"PK\x05\x06",0,0,len(entries),len(entries),length,central,0))
        out.flush(); os.fsync(out.fileno())


def render_summary(manifest):
    lines = ["# " + manifest["meeting"]["title"], "", manifest["meeting"]["date"], ""]
    for talk in manifest["talks"]:
        lines += ["## " + talk["title"], "", "报告人：" + talk["speaker"], "", talk["notes"], ""]
        for slide in sorted((s for s in manifest["slides"] if s["talkId"] == talk["id"]), key=lambda s:s["order"]):
            lines += ["### " + slide["filename"], "", slide["note"], ""]
        for transcript in manifest["transcripts"]:
            if transcript["talkId"] == talk["id"]:
                lines += ["### 自动字幕（请校对）", "", subtitle_text(transcript["segments"],"txt"), ""]
    return "\n".join(lines)


def render_reader(manifest):
    """Self-contained, file:// friendly reader with no archive-supplied HTML/JS."""
    data = json.dumps(manifest, ensure_ascii=False, separators=(",",":"), allow_nan=False).replace("<", "\\u003c").replace("\u2028","\\u2028").replace("\u2029","\\u2029")
    title = html.escape(manifest["meeting"]["title"])
    return '''<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src 'self' file: data:; media-src 'self' file:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; connect-src 'none'">
<title>''' + title + ''' · 会记</title><style>
body{font:16px/1.7 system-ui,sans-serif;margin:0;background:#f3f5f8;color:#172839}main{max-width:1120px;margin:auto;padding:24px}h1,h2,h3{line-height:1.4}section,article{background:white;border:1px solid #dce4eb;border-radius:12px;padding:20px;margin:18px 0}button,select,a{font:inherit}button,select{padding:7px 12px;border:1px solid #b6c9d4;border-radius:7px;background:#edf5f7;color:#12384b;cursor:pointer;margin:4px}a{color:#086979;margin-right:12px}audio,video{width:100%;max-height:650px}img{display:block;max-width:100%;max-height:80vh;margin:18px auto;object-fit:contain}.photo{overflow:hidden}.note{white-space:pre-wrap;color:#415268}.muted{color:#637587;font-size:14px}.cue{display:block;width:100%;text-align:left;background:#f4f8fa}.cue.active{background:#dcefeb}.toolbar{display:flex;gap:6px;flex-wrap:wrap;align-items:center}summary{cursor:pointer;font-weight:600}#player{position:sticky;top:0;z-index:2;background:#edf3f6;padding:12px;border:1px solid #c5d4df;border-radius:9px}small{font-size:13px}
.photo{position:relative;min-height:120px}.photo img{position:absolute;left:50%;top:50%;margin:0;max-width:none;max-height:none}
</style><main><h1>''' + title + '''</h1><p id="meta" class="muted"></p><div id="player" hidden><strong id="playing"></strong><audio id="audio" controls preload="metadata"></audio><span id="playState" class="muted"></span></div><div id="reports"></div><p class="muted">此阅读页完全离线，不调用识别服务。原始媒体完整保留；裁剪、增强及字幕均为独立整理结果。</p></main>
<script id="manifest" type="application/json">''' + data + '''</script><script>
'use strict';const M=JSON.parse(document.getElementById('manifest').textContent),A=document.getElementById('audio'),P=document.getElementById('player');let activeId=null,activeSource='original';
const el=(tag,text,cls)=>{const n=document.createElement(tag);if(text!==undefined)n.textContent=text;if(cls)n.className=cls;return n},add=(p,...n)=>{n.forEach(x=>p.append(x));return p},records=new Map(M.recordings.map(r=>[r.id,r]));
function link(text,path){const n=el('a',text);n.href=path;n.download='';return n}function button(text,click){const n=el('button',text);n.type='button';n.onclick=click;return n}function clock(ms){return new Date(Math.max(0,ms)).toISOString().slice(11,19)}
function play(rid,offset=0,source='original'){const r=records.get(rid);if(!r||!r.chunkCount)return;const file=source==='enhanced'&&r.enhancement?r.enhancement.file:r.file;P.hidden=false;document.getElementById('playing').textContent=r.name+(file===r.file?' · 原音':' · 增强音频');const seek=()=>{A.currentTime=Math.min(Math.max(0,offset/1000),Number.isFinite(A.duration)?A.duration:Infinity);A.play().catch(()=>{document.getElementById('playState').textContent='请点击播放器播放';});};if(activeId===rid&&activeSource===source){seek()}else{activeId=rid;activeSource=source;A.src=file;A.addEventListener('loadedmetadata',seek,{once:true});A.load()} }
A.addEventListener('error',()=>document.getElementById('playState').textContent='浏览器可能不支持此音频格式，请下载原音使用本机播放器。');A.addEventListener('playing',()=>document.getElementById('playState').textContent='');
document.getElementById('meta').textContent=[M.meeting.date,M.meeting.location].filter(Boolean).join(' · ');
function photoTime(slide){const c=slide.captureTime||{};if((c.source==='exif_original_with_offset'||c.source==='exif_original_without_offset')&&c.dateTimeOriginal)return c.dateTimeOriginal+(c.offsetTimeOriginal?' '+c.offsetTimeOriginal:'（时区未记录）');return slide.capturedAt?new Date(slide.capturedAt).toLocaleString():'未记录拍摄时间'}
function fitPhoto(img){const p=img.parentElement;if(!p||!p.classList.contains('photo')||!img.naturalWidth)return;const match=img.style.transform.match(/rotate\((\d+)deg\)/),angle=match?Number(match[1]):0,swapped=angle%180!==0,w=swapped?img.naturalHeight:img.naturalWidth,h=swapped?img.naturalWidth:img.naturalHeight,scale=Math.min(1,p.clientWidth/w,innerHeight*.8/h);if(scale<=0)return;img.style.width=img.naturalWidth*scale+'px';img.style.height=img.naturalHeight*scale+'px';p.style.height=h*scale+'px';img.style.transform='translate(-50%,-50%) rotate('+angle+'deg)'}document.addEventListener('load',event=>{if(event.target.tagName==='IMG')fitPhoto(event.target)},true);window.addEventListener('resize',()=>document.querySelectorAll('.photo img').forEach(fitPhoto));
for(const t of M.talks){const s=el('section');add(s,el('h2',t.title),el('p',t.speaker),el('p',t.notes,'note'));for(const r of M.recordings.filter(v=>v.talkId===t.id)){const card=el('article');add(card,el('h3',r.name),el('p',clock(r.durationMs)+' · 原录音','muted'));if(r.chunkCount){const bar=el('div',undefined,'toolbar');add(bar,button('播放原音',()=>play(r.id)),link('下载原音',r.file));if(r.enhancement)add(bar,button('播放增强音频',()=>play(r.id,activeId===r.id?A.currentTime*1000:0,'enhanced')),link('下载增强音频',r.enhancement.file));add(card,bar)}else add(card,el('p','此记录没有音频文件内容','muted'));if(r.enhancement)add(card,el('p',r.enhancement.warning,'muted'));for(const tr of M.transcripts.filter(v=>v.recordingId===r.id&&v.status==='complete')){const d=el('details'),summary=el('summary','字幕 · '+(tr.source==='enhanced'?'增强音频':'原音')+' · '+tr.createdAt);d.append(summary);const downloads=el('p');for(const fmt of ['srt','vtt','txt'])downloads.append(link(fmt.toUpperCase(),tr.files[fmt]));d.append(downloads);for(const q of tr.segments){const c=button(clock(q.startMs)+'  '+(q.speaker?q.speaker+'：':'')+q.text,()=>play(r.id,q.startMs,tr.source));c.className='cue';c.dataset.recording=r.id;c.dataset.start=q.startMs;c.dataset.end=q.endMs;d.append(c)}card.append(d)}s.append(card)}for(const slide of M.slides.filter(v=>v.talkId===t.id).sort((a,b)=>a.order-b.order)){const card=el('article'),photo=el('div',undefined,'photo'),img=el('img');img.loading='lazy';img.alt=slide.filename;const cropped=slide.pptCrop;let useCrop=!!cropped;function image(){img.src=useCrop?cropped.file:slide.file;img.style.transform='rotate('+(((slide.rotation-(useCrop?cropped.baseRotation:0))%360+360)%360)+'deg)'}image();photo.append(img);add(card,el('h3',slide.filename),el('p','拍摄时间：'+photoTime(slide),'muted'),photo,el('p',slide.note,'note'));const bar=el('div',undefined,'toolbar');if(cropped)bar.append(button('切换原图 / 校正图',()=>{useCrop=!useCrop;image()}));bar.append(link('下载原图',slide.file));if(cropped)bar.append(link('下载校正图',cropped.file));if(slide.recordingId&&slide.audioOffsetMs!=null)bar.append(button('回听此页 '+clock(slide.audioOffsetMs),()=>play(slide.recordingId,slide.audioOffsetMs)));else bar.append(el('small','未关联录音','muted'));card.append(bar);s.append(card)}for(const v of M.videos.filter(v=>v.talkId===t.id)){const card=el('article'),video=el('video');video.src=v.file;video.controls=true;video.preload='metadata';add(card,el('h3',v.filename),video,el('p',v.note,'note'),link('下载视频',v.file));if(v.recordingId&&v.audioOffsetMs!=null)card.append(button('回听对应原音',()=>play(v.recordingId,v.audioOffsetMs)));s.append(card)}for(const m of M.marks.filter(v=>v.talkId===t.id)){const card=el('article');add(card,el('h3',m.type),el('p',m.text,'note'));if(m.recordingId&&m.audioOffsetMs!=null)card.append(button('回听标记',()=>play(m.recordingId,m.audioOffsetMs)));s.append(card)}document.getElementById('reports').append(s)}
A.addEventListener('timeupdate',()=>{for(const cue of document.querySelectorAll('.cue'))cue.classList.toggle('active',cue.dataset.recording===activeId&&Number(cue.dataset.start)<=A.currentTime*1000&&A.currentTime*1000<Number(cue.dataset.end))});
requestAnimationFrame(()=>document.querySelectorAll('.photo img').forEach(fitPhoto));
</script></html>'''
