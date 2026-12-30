"""Photo lookup uses saved audio offsets, never EXIF or wall-clock estimates."""
import math


def slide_at(slides, recording_id, position_ms, talk_id=None):
    if not recording_id or not isinstance(position_ms, (int, float)) or not math.isfinite(position_ms):
        return None
    candidates = []
    for slide in slides:
        offset = slide.get("audioOffsetMs")
        if (slide.get("recordingId") == recording_id and (talk_id is None or slide.get("talkId") == talk_id)
                and type(offset) in (int, float) and math.isfinite(offset) and 0 <= offset <= position_ms):
            candidates.append(slide)
    return max(candidates, key=lambda row: (row["audioOffsetMs"], row.get("order", 0), row.get("id", ""))) if candidates else None
