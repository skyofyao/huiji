"""Packaged-runtime diagnostic. Synthetic media only; never reads account credentials."""
import copy
import hashlib
import json
from pathlib import Path
import time
import uuid
import wave

from .archive import Project
from .controller import Processor, now


def run(output):
    output = Path(output).resolve()
    output.mkdir(parents=True, exist_ok=True)
    work = output / ("run-" + uuid.uuid4().hex[:10])
    work.mkdir()
    report = {"success": False, "cloudCalls": 0, "realCredentialsRead": False, "checks": []}
    try:
        fixture = Path(__file__).resolve().parent.parent / "resources" / "demo.zip"
        p = Project.import_zip(fixture, work / "projects")
        original = {r["file"]: hashlib.sha256(p.media_path(r).read_bytes()).hexdigest()
                    for kind in ("slides", "recordings") for r in p.manifest[kind]}
        proc = Processor(p)
        recording, slide = p.manifest["recordings"][0], p.manifest["slides"][0]
        rid, sid, tid = recording["id"], slide["id"], slide["talkId"]
        offset = slide["audioOffsetMs"]
        proc.enhance(rid)
        report["checks"].append("bundled NumPy WAV enhancement")
        detection = proc.detect_crop(sid)
        if not detection["detected"]:
            raise ValueError("Synthetic page was not detected")
        proc.apply_crop(sid, detection["points"], True)
        report["checks"].append("bundled OpenCV/Pillow perspective crop")
        import cv2
        cv2.SIFT_create(nfeatures=100)
        report["checks"].append("bundled scale-invariant scene matcher")
        from .playback import AudioPlayer
        with AudioPlayer() as player:
            player.open(proc.project.media_path(proc.find("recordings", rid)["file"]))
            player.seek(1200)
            if abs(player.position_ms - 1200) > 20 or player.duration_ms != 4000:
                raise ValueError("Packaged Windows seekable playback failed")
            # The demo recording can contain a test tone. Exercise actual PCM
            # output using zeros so the frozen-runtime check stays inaudible.
            silent = work / "Windows native playback · 静音验证.wav"
            with wave.open(str(silent), "wb") as output_wave:
                output_wave.setnchannels(1)
                output_wave.setsampwidth(2)
                output_wave.setframerate(16000)
                output_wave.writeframes(b"\0\0" * 64000)
            player.open(silent)
            player.play(1200)
            time.sleep(0.08)
            if not player.is_playing or not 1200 <= player.position_ms < 2000:
                raise ValueError("Packaged Windows native PCM playback failed")
            player.pause()
            player.seek(2000)
            if player.is_playing or abs(player.position_ms - 2000) > 20:
                raise ValueError("Packaged Windows pause/seek failed")
            player.stop()
        report["checks"].append("Windows native silent playback, pause and seek on long project paths")
        at = now()
        p.manifest["transcripts"].append({"id": "packaged-selftest-caption", "meetingId": recording["meetingId"],
            "talkId": tid, "recordingId": rid, "provider": "xfyun-file-llm", "source": "original", "status": "complete",
            "createdAt": at, "updatedAt": at,
            "segments": [{"startMs": 250, "endMs": 1550, "text": "离线自检字幕，非真实云识别。", "speaker": ""}]})
        p.save()
        reopened = Project.load(p.root)
        export = reopened.export_report(tid, work / "processed-report.zip")
        again = Project.import_zip(export, work / "roundtrip")
        for name, digest in original.items():
            if hashlib.sha256(again.media_path(name).read_bytes()).hexdigest() != digest:
                raise ValueError("Original bytes changed")
        if again.manifest["slides"][0]["audioOffsetMs"] != offset:
            raise ValueError("Audio alignment changed")
        report["checks"].append("v3 export/reimport, originals and audio offsets preserved")
        from .photo_import import new_report, inspect_photo, add_photos, capture_label
        photos, photo_tid = new_report(work / "photo-projects", "无录音照片报告")
        imported = add_photos(photos, photo_tid, [inspect_photo(p.media_path(slide["file"]))])
        if imported["added"] != 1 or photos.manifest["slides"][0]["recordingId"] is not None:
            raise ValueError("Photo-only report import failed")
        photo_export = photos.export_report(photo_tid, work / "photo-only.zip")
        photo_again = Project.import_zip(photo_export, work / "photo-roundtrip")
        if photo_again.manifest["recordings"] or not capture_label(photo_again.manifest["slides"][0]):
            raise ValueError("Photo-only report roundtrip failed")
        report["checks"].append("photo-only report creation/import/export, capture-time labels and no inferred audio")
        from .gui import App
        app = App()
        try:
            app.withdraw()
            app.auto_query.set(False)
            app.set_project(again)
            app.update_idletasks()
            if len(app.photo_tree.get_children()) != 1 or len(app.sub_tree.get_children()) != 1:
                raise ValueError("Packaged GUI did not render synthetic records")
            if not hasattr(app, "audio_playback") or not hasattr(app, "subtitle_playback"):
                raise ValueError("Packaged playback controls missing")
            app.preview_timeline(rid, 1600)
            if app.timeline_slide_id != sid:
                raise ValueError("Packaged photo/audio timeline did not match")
            app.set_project(photo_again)
            if "capture" not in app.photo_tree["columns"] or not hasattr(app, "paste_photos"):
                raise ValueError("Packaged photo import UI missing")
        finally:
            app.destroy()
        report["checks"].append("bundled Tcl/Tk and image previews")
        from .credentials import _api
        _api()  # Bind the native functions without reading or writing any entry.
        report["checks"].append("Windows credential API binding, no credential read")
        report["success"] = True
    except Exception as error:
        report["error"] = str(error)
    (output / "result.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0 if report["success"] else 1
