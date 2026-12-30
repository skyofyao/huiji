"""Create photo-only reports and append original images without inventing audio/time."""
from __future__ import annotations

import copy
import datetime as dt
import hashlib
import os
from pathlib import Path
import re
import shutil
import tempfile
import uuid

from PIL import Image

from .archive import Project, media_path, now_iso, validate_manifest
from .media import ProcessingCancelled

FORMATS = {"JPEG": "image/jpeg", "PNG": "image/png", "WEBP": "image/webp",
           "BMP": "image/bmp", "GIF": "image/gif"}


def _string(value):
    if isinstance(value, bytes):
        value = value.decode("ascii", errors="replace")
    return str(value or "").strip().strip("\0")


def _capture(exif):
    # DateTimeOriginal and its offset often live in the nested EXIF IFD.
    try:
        inner = exif.get_ifd(34665)
    except (KeyError, ValueError, OSError, SyntaxError, TypeError):
        inner = {}
    get = lambda key: inner.get(key) or exif.get(key)
    raw, sub, offset = (_string(get(key)) for key in (36867, 37521, 36881))
    evidence = {"source": "missing", "confidence": "unknown", "container": "exif",
                "dateTimeOriginal": raw, "subSecTimeOriginal": sub, "offsetTimeOriginal": offset,
                "warning": "未记录可靠拍摄时间；不使用文件修改时间替代。", "reason": "missing_original"}
    if not raw:
        return None, evidence
    try:
        local = dt.datetime.strptime(raw, "%Y:%m:%d %H:%M:%S")
        if re.fullmatch(r"\d{1,9}", sub):
            local = local.replace(microsecond=int(sub[:6].ljust(6, "0")))
        evidence.update(source="exif_original_without_offset", confidence="local_only",
                        precisionMs=1 if sub else 1000, reason="timezone_missing",
                        warning="EXIF记录了本地拍摄时间，但未记录时区；未换算为绝对时间。")
        if offset:
            if not re.fullmatch(r"[+-]\d{2}:\d{2}", offset):
                raise ValueError("invalid offset")
            sign = 1 if offset[0] == "+" else -1
            hours, minutes = int(offset[1:3]), int(offset[4:6])
            if hours > 23 or minutes > 59:
                raise ValueError("invalid offset")
            aware = local.replace(tzinfo=dt.timezone(sign * dt.timedelta(hours=hours, minutes=minutes)))
            epoch = int(aware.timestamp() * 1000)
            if epoch < 0:
                raise ValueError("unsupported date")
            evidence.update(source="exif_original_with_offset", confidence="high", reason="ok",
                            warning="", captureEpochMs=epoch)
            return aware.isoformat(timespec="milliseconds"), evidence
        return None, evidence
    except (ValueError, OverflowError):
        evidence.update(source="invalid_exif", confidence="unknown", reason="invalid_original",
                        warning="EXIF拍摄时间或时区无效，未作为拍摄时间使用。")
        return None, evidence


def inspect_photo(path):
    path = Path(path).resolve()
    if not path.is_file() or not 0 < path.stat().st_size <= 100 * 1024**2:
        raise ValueError(f"图片不存在或超过100MB：{path.name}")
    with Image.open(path) as image:
        mime = FORMATS.get(image.format)
        if not mime:
            raise ValueError(f"暂不支持此图片格式：{path.name}（请使用JPEG、PNG、WebP、BMP或GIF）")
        if image.width * image.height > 100_000_000:
            raise ValueError(f"图片尺寸过大：{path.name}")
        captured, evidence = _capture(image.getexif())
        size = image.size
    # PNG EXIF access may advance the decoder; verification needs a fresh open.
    with Image.open(path) as image:
        image.verify()
    return {"path": str(path), "filename": path.name, "mime": mime, "capturedAt": captured,
            "captureTime": evidence, "size": size}


def capture_label(slide):
    evidence = slide.get("captureTime") or {}
    if evidence.get("source") in ("exif_original_with_offset", "exif_original_without_offset"):
        local = evidence.get("dateTimeOriginal", "").replace(":", "-", 2)
        sub = evidence.get("subSecTimeOriginal", "")
        if sub and sub.isdigit():
            local += "." + sub[:3]
        return local + (" " + evidence["offsetTimeOriginal"] if evidence.get("offsetTimeOriginal") else "（时区未记录）")
    value = slide.get("capturedAt")
    if value:
        try:
            if isinstance(value, (int, float)):
                value = dt.datetime.fromtimestamp(value / 1000, dt.timezone.utc)
            else:
                value = dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
            return value.astimezone().strftime("%Y-%m-%d %H:%M:%S %z")
        except (ValueError, OverflowError, OSError):
            pass
    return "未记录拍摄时间"


def photo_sort_key(row):
    e = row.get("captureTime") or {}
    return (0, e["dateTimeOriginal"], e.get("subSecTimeOriginal", "")) if e.get("source") in (
        "exif_original_with_offset", "exif_original_without_offset") else (1, "", "")


def new_report(workspace, title, speaker="", *, project=None, meeting_title="照片整理", meeting_date=""):
    title = title.strip()
    if not title:
        raise ValueError("请填写报告题目")
    at, mid, tid = now_iso(), str(uuid.uuid4()), str(uuid.uuid4())
    talk = {"id": tid, "meetingId": project.manifest["meeting"]["id"] if project else mid,
            "title": title, "speaker": speaker.strip(), "tags": "", "notes": "", "createdAt": at}
    if project:
        before = copy.deepcopy(project.manifest)
        try:
            project.manifest["talks"].append(talk)
            validate_manifest(project.manifest, allow_pending=True)
            project.save()
        except Exception:
            project.manifest = before
            raise
        return project, tid
    parent = Path(workspace).resolve()
    parent.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix=".new-report-", dir=parent))
    try:
        manifest = {"format": "meeting-capture", "version": 3,
                    "meeting": {"id": mid, "title": meeting_title.strip() or "照片整理", "date": meeting_date.strip(),
                                "location": "", "createdAt": at, "updatedAt": at},
                    "talks": [talk], "slides": [], "recordings": [], "videos": [], "marks": [], "transcripts": []}
        validate_manifest(manifest)
        result = Project(root, manifest, source={"kind": "loose-photos"})
        result.save()
        name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", title).strip(" .")[:50] or "报告"
        destination = parent / (name + "-" + uuid.uuid4().hex[:10])
        os.replace(root, destination)
        result.root = destination
        return result, tid
    except Exception:
        shutil.rmtree(root, ignore_errors=True)
        raise


def add_photos(project, talk_id, rows, *, cancel=None, progress=None):
    """Stage originals, then commit records and hashes together. No audio matching."""
    if not rows or len(rows) > 2000:
        raise ValueError("每次请添加1至2000张图片")
    if not any(t["id"] == talk_id for t in project.manifest["talks"]):
        raise ValueError("请先新建或选择一场报告")
    if len(project.manifest["slides"]) + len(rows) > 15000:
        raise ValueError("项目图片数量超过上限")
    staging = Path(tempfile.mkdtemp(prefix=".photos-", dir=project.root))
    before, hashes = copy.deepcopy(project.manifest), dict(project.original_hashes)
    installed, additions, skipped = [], [], 0
    existing = {hashes.get(s["file"]) for s in project.manifest["slides"] if s["talkId"] == talk_id}
    order = max((s.get("order", 0) for s in project.manifest["slides"]), default=0)
    try:
        for i, row in enumerate(rows):
            if cancel is not None and cancel.is_set():
                raise ProcessingCancelled("已取消添加图片，报告未更改。")
            # Re-inspect the exact staged bytes, not metadata of a file that could change.
            temporary = staging / (uuid.uuid4().hex + ".image")
            shutil.copyfile(row["path"], temporary)
            info = inspect_photo(temporary)
            digest = hashlib.sha256(temporary.read_bytes()).hexdigest()
            if digest in existing:
                skipped += 1
            else:
                existing.add(digest)
                order += 1
                slide = {"id": str(uuid.uuid4()), "meetingId": project.manifest["meeting"]["id"],
                         "talkId": talk_id, "createdAt": now_iso(), "capturedAt": info["capturedAt"],
                         "captureTime": info["captureTime"], "filename": row.get("filename") or Path(row["path"]).name,
                         "mime": info["mime"], "source": "gallery", "note": "", "important": False,
                         "question": False, "order": order, "rotation": 0, "recordingId": None, "audioOffsetMs": None}
                slide["file"] = media_path("slides", slide)
                additions.append((slide, temporary, digest))
            if progress:
                progress((i + 1) / len(rows))
        if cancel is not None and cancel.is_set():
            raise ProcessingCancelled("已取消添加图片，报告未更改。")
        for slide, path, digest in additions:
            target = project.media_path(slide)
            target.parent.mkdir(parents=True, exist_ok=True)
            os.replace(path, target)
            installed.append(target)
            project.manifest["slides"].append(slide)
            project.original_hashes[slide["file"]] = digest
        validate_manifest(project.manifest, allow_pending=True)
        project.save()
        return {"added": len(additions), "skipped": skipped, "ids": [r[0]["id"] for r in additions]}
    except Exception:
        project.manifest, project.original_hashes = before, hashes
        for path in installed:
            path.unlink(missing_ok=True)
        raise
    finally:
        shutil.rmtree(staging, ignore_errors=True)
