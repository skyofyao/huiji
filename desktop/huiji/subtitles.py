"""Validation and subtitle encoders shared by UI, archive, and transcription."""
from __future__ import annotations

import html
import unicodedata

MAX_TIME_MS = 24 * 60 * 60 * 1000


class SubtitleError(ValueError):
    pass


def validate_segments(segments: list[dict]) -> list[dict]:
    if not isinstance(segments, list) or len(segments) > 100_000:
        raise SubtitleError("字幕分句数据无效或过大")
    clean = []
    previous_start = -1
    for index, row in enumerate(segments):
        if not isinstance(row, dict):
            raise SubtitleError("字幕分句结构无效")
        start, end = row.get("startMs"), row.get("endMs")
        if (type(start) is not int or type(end) is not int or start < 0 or end <= start
                or end > MAX_TIME_MS or start < previous_start):
            raise SubtitleError(f"第 {index + 1} 句字幕时间无效")
        text = row.get("text")
        if not isinstance(text, str) or any(unicodedata.category(c) == "Cc" and c not in "\r\n\t" for c in text):
            raise SubtitleError("字幕文字含有无效字符")
        text = text.replace("\r\n", "\n").replace("\r", "\n").strip()
        if not text or len(text) > 20_000:
            raise SubtitleError("字幕文字为空或过长")
        speaker = row.get("speaker", "")
        if not isinstance(speaker, str) or len(speaker) > 128 or any(unicodedata.category(c) == "Cc" for c in speaker):
            raise SubtitleError("字幕说话人标识无效")
        clean.append({"startMs": start, "endMs": end, "text": text, "speaker": speaker})
        previous_start = start
    return clean


def _time(ms: int, web: bool) -> str:
    h, rest = divmod(ms, 3_600_000)
    m, rest = divmod(rest, 60_000)
    s, milli = divmod(rest, 1000)
    return f"{h:02d}:{m:02d}:{s:02d}{'.' if web else ','}{milli:03d}"


def _timed(segments, web):
    parts = ["WEBVTT\n\n"] if web else []
    for index, row in enumerate(validate_segments(segments), 1):
        text = row["text"]
        if web:
            text = html.escape(text, quote=False)
        # Blank lines terminate cues. Normalize without discarding spoken words.
        text = "\n".join(line for line in text.splitlines() if line.strip())
        parts.append(f"{index}\n{_time(row['startMs'], web)} --> {_time(row['endMs'], web)}\n{text}\n\n")
    return "".join(parts)


def to_srt(segments: list[dict]) -> str:
    return _timed(segments, False)


def to_vtt(segments: list[dict]) -> str:
    return _timed(segments, True)


def to_txt(segments: list[dict]) -> str:
    return "".join(row["text"] + "\n" for row in validate_segments(segments))
