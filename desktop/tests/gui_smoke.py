"""Own-window Tk integration QA; uses synthetic media, fake secrets and no network.

Run from the project root:
  .venv\Scripts\python.exe tests\gui_smoke.py

The produced ZIPs, workspace, screenshots and JSON report remain under build-tmp.
This script deliberately cannot inspect other applications or the real credential
store. Cloud query results are fixture data, not evidence of live recognition.
"""
from __future__ import annotations

import argparse
from contextlib import ExitStack
import hashlib
import io
import json
from pathlib import Path
import socket
import struct
import sys
import time
import traceback
from types import SimpleNamespace
from unittest.mock import patch
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import numpy as np
from PIL import Image, ImageDraw, ImageGrab
from huiji import gui, xfyun
from huiji.archive import Project, _write_stored_zip, media_path
from huiji.credentials import Credentials

AT = "2026-10-19T04:00:00.000Z"


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def make_fixture(path):
    """Create a real photographed-page analogue and a finalized 4s noisy PCM WAV."""
    meeting = {"id": "qa-meeting", "title": "示例会议 · 本机处理测试", "date": "2026-10-19",
               "location": "合成测试场景", "createdAt": AT, "updatedAt": AT}
    talk = {"id": "qa-talk", "meetingId": meeting["id"], "title": "会议记录整理演示",
            "speaker": "测试讲者", "tags": "本机 QA", "notes": "合成资料，无真实会议内容。", "createdAt": AT}
    recording = {"id": "qa-recording", "meetingId": meeting["id"], "talkId": talk["id"],
                 "name": "示例会场录音 · 4 秒", "mime": "audio/wav", "startedAt": AT, "endedAt": AT,
                 "durationMs": 4000, "status": "complete", "chunkCount": 1, "sampleRate": 16000,
                 "channels": 1, "bitsPerSample": 16, "frames": 64000}
    recording["file"] = media_path("recordings", recording)
    slide = {"id": "qa-slide", "meetingId": meeting["id"], "talkId": talk["id"],
             "createdAt": AT, "capturedAt": AT, "filename": "会议现场-PPT.jpg", "mime": "image/jpeg",
             "note": "拍摄页保留原图，裁剪后与 00:00:01.200 讲解对应。", "important": True,
             "question": False, "order": 1, "rotation": 0, "source": "camera",
             "recordingId": recording["id"], "audioOffsetMs": 1200}
    slide["file"] = media_path("slides", slide)
    manifest = {"format": "meeting-capture", "version": 1, "meeting": meeting, "talks": [talk],
                "recordings": [recording], "slides": [slide], "marks": []}
    image = Image.new("RGB", (1280, 900), (37, 43, 48))
    draw = ImageDraw.Draw(image)
    draw.polygon([(210, 135), (1090, 205), (1030, 750), (160, 690)], fill=(242, 243, 245))
    draw.text((350, 285), "CONFERENCE NOTEBOOK 2026", fill=(22, 53, 44), font_size=29)
    draw.text((350, 350), "1. Capture slides and keep originals", fill=(40, 55, 48), font_size=23)
    draw.text((350, 400), "2. Reduce stationary audio noise", fill=(40, 55, 48), font_size=23)
    draw.text((350, 450), "3. Review subtitles on the timeline", fill=(40, 55, 48), font_size=23)
    draw.rectangle((350, 520, 880, 565), fill=(90, 143, 120))
    buf = io.BytesIO()
    image.save(buf, "JPEG", quality=94)
    t = np.arange(64000) / 16000
    sound = .10 * np.sin(2 * np.pi * 900 * t) + .08 * np.sin(2 * np.pi * 40 * t)
    sound += np.random.default_rng(2).normal(0, .008, len(t))
    pcm = np.rint(sound * 32767).astype("<i2").tobytes()
    wav = struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF", 36+len(pcm), b"WAVE", b"fmt ",
                      16, 1, 1, 16000, 32000, 2, 16, b"data", len(pcm)) + pcm
    _write_stored_zip(path, [("manifest.json", json.dumps(manifest, ensure_ascii=False).encode("utf-8")),
                              ("summary.md", b"Synthetic GUI QA fixture"),
                              ("index.html", b"<!doctype html><title>synthetic fixture</title>"),
                              (recording["file"], wav), (slide["file"], buf.getvalue())])
    return manifest


def drain(app, *, worker=False, timeout=30):
    deadline = time.monotonic() + timeout
    for _ in range(4):
        app.update()
        time.sleep(.02)
    while worker and app.busy:
        if time.monotonic() >= deadline:
            raise TimeoutError("Own-app GUI worker did not complete")
        app.update()
        time.sleep(.02)
    app.update_idletasks()


def screenshot(window, path):
    """Capture only this test's own mapped Tk client rectangle."""
    window.lift()
    window.update()
    x, y, w, h = window.winfo_rootx(), window.winfo_rooty(), window.winfo_width(), window.winfo_height()
    if not window.winfo_viewable() or min(w, h) < 20:
        return {"saved": False, "reason": "Tk test window is not visible"}
    try:
        image = ImageGrab.grab(bbox=(x, y, x+w, y+h), all_screens=True)
        extrema = image.convert("L").getextrema()
        if extrema[1] - extrema[0] < 10:
            return {"saved": False, "reason": "Own-window screenshot appears blank"}
        image.save(path)
        return {"saved": True, "path": str(path), "size": [w, h], "bounds": [x, y, x+w, y+h]}
    except Exception as exc:
        return {"saved": False, "reason": str(exc)}


def assert_visible(app, widget, label):
    """Mapped widgets can still be clipped by a packed parent at high DPI."""
    app.update_idletasks()
    assert widget.winfo_ismapped(), label + " is not mapped"
    assert widget.winfo_height() >= widget.winfo_reqheight() - 1, label + " is vertically compressed"
    x = widget.winfo_rootx() - app.winfo_rootx()
    y = widget.winfo_rooty() - app.winfo_rooty()
    assert x >= -1 and y >= -1 and x + widget.winfo_width() <= app.winfo_width() + 1 and y + widget.winfo_height() <= app.winfo_height() + 1, (
        label, (x, y, widget.winfo_width(), widget.winfo_height()), (app.winfo_width(), app.winfo_height()))
    parent_name = widget.winfo_parent()
    while parent_name:
        parent = widget.nametowidget(parent_name)
        px = widget.winfo_rootx() - parent.winfo_rootx()
        py = widget.winfo_rooty() - parent.winfo_rooty()
        assert px >= -1 and py >= -1 and px + widget.winfo_width() <= parent.winfo_width() + 1 and py + widget.winfo_height() <= parent.winfo_height() + 1, label + " is clipped by a parent"
        if parent == app:
            break
        parent_name = parent.winfo_parent()


def descendants(parent):
    for child in parent.winfo_children():
        yield child
        yield from descendants(child)


def run(output, geometry="1150x790+40+30"):
    # Match gui.main(): otherwise Windows DPI virtualization makes Tk coordinates
    # differ from ImageGrab pixels and a bbox can clip the wrong screen region.
    try:
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        pass
    output.mkdir(parents=True, exist_ok=False)
    report = {"cloud": "fixture query only; no live API calls", "credentialStore": "mocked; never read/written",
              "passed": [], "screenshots": [], "messages": [], "errors": []}
    source = output / "synthetic-meeting.zip"
    fixture = make_fixture(source)
    original_zip_hash = sha(source)
    answer = []
    app = None
    def forbidden(*args, **kwargs):
        raise AssertionError("GUI QA forbids live network and real credential APIs")
    def message(kind):
        def record(title, text, **kwargs):
            report["messages"].append({"kind": kind, "title": title, "text": str(text)})
            return True if kind == "askyesno" else None
        return record
    def savedialog(**kwargs):
        if not answer:
            raise AssertionError("Unexpected save-file dialog")
        return str(answer.pop(0))
    try:
        with ExitStack() as mocks:
            mocks.enter_context(patch("socket.create_connection", forbidden))
            mocks.enter_context(patch.object(socket.socket, "connect", forbidden))
            mocks.enter_context(patch("huiji.credentials._api", forbidden))
            mocks.enter_context(patch("huiji.gui.is_configured", return_value=False))
            mocks.enter_context(patch("huiji.gui.load_credentials", return_value=None))
            mocked_save = mocks.enter_context(patch("huiji.gui.save_credentials"))
            mocks.enter_context(patch("huiji.gui.delete_credentials"))
            mocks.enter_context(patch("huiji.controller.load_credentials", return_value=Credentials("SMOKE_APP", "SMOKE_KEY", "SMOKE_SECRET")))
            mocks.enter_context(patch("huiji.xfyun.submit", forbidden))
            mocked_query = mocks.enter_context(patch("huiji.xfyun.query", return_value=xfyun.QueryResult(
                "complete", [{"startMs": 200, "endMs": 1500, "text": "测试字幕第一句", "speaker": "1"},
                             {"startMs": 1800, "endMs": 3500, "text": "第二句用于校对和导出。", "speaker": "1"}],
                "GUI fixture result", original_duration_ms=4000)))
            for kind in ("showinfo", "showerror", "askyesno"):
                mocks.enter_context(patch.object(gui.messagebox, kind, message(kind)))
            mocks.enter_context(patch.object(gui.filedialog, "asksaveasfilename", savedialog))
            mocks.enter_context(patch.object(gui.webbrowser, "open", forbidden))
            app = gui.App()
            app.geometry(geometry)
            app.auto_query.set(False)
            with patch.object(gui.filedialog, "askdirectory", return_value=str(output / "qa-workspace")):
                app.choose_workspace()
            app.report_callback_exception = lambda typ, exc, tb: report["errors"].append("".join(traceback.format_exception(typ, exc, tb)))
            drain(app)
            app.import_zip(str(source))
            drain(app, worker=True)
            assert app.project is not None
            assert app.talks.size() == 1 and len(app.photo_tree.get_children()) == 1 and len(app.audio_tree.get_children()) == 1
            assert app.original_canvas.find_all() and app.crop_canvas.find_all()
            assert "无法预览" not in app.photo_note.get()
            report["passed"].append("GUI import worker, report tree, original/current preview")
            hashes = {row["file"]: sha(app.project.media_path(row["file"])) for kind in ("slides", "recordings") for row in fixture[kind]}
            report["screenshots"].append(screenshot(app, output / "01-ppt-original.png"))

            dialog = gui.CredentialDialog(app)
            drain(app)
            assert all(not field.get() for field in dialog.fields)
            assert dialog.fields[1].cget("show") and dialog.fields[2].cget("show")
            report["screenshots"].append(screenshot(dialog, output / "01b-credential-dialog-blank.png"))
            credential_save = next(widget for widget in descendants(dialog)
                                   if widget.winfo_class() == "TButton" and widget.cget("text") == "保存")
            assert_visible(dialog, credential_save, "Credential dialog save button")
            for field, value in zip(dialog.fields, ("SMOKE_APP", "SMOKE_KEY", "SMOKE_SECRET")):
                field.insert(0, value)
            dialog.save()
            drain(app)
            mocked_save.assert_called_once_with("SMOKE_APP", "SMOKE_KEY", "SMOKE_SECRET")
            report["passed"].append("Credential dialog masks secret fields and saves through mocked adapter")

            dialog = gui.CropDialog(app, app.processor.find("slides", "qa-slide"))
            drain(app)
            assert dialog.detected, dialog.status.get()
            old = list(dialog.points)
            x, y, w, h = dialog.bounds
            dialog.down(SimpleNamespace(x=x+old[0]*w, y=y+old[1]*h))
            assert dialog.dragging == 0
            dialog.drag(SimpleNamespace(x=x+(old[0]+.004)*w, y=y+(old[1]+.004)*h))
            assert dialog.points != old and not dialog.detected
            dialog.toggle_preview()
            drain(app)
            assert dialog.preview is not None and dialog.preview.width > 300
            report["screenshots"].append(screenshot(dialog, output / "02-crop-preview.png"))
            dialog.toggle_preview()
            assert dialog.preview is None
            dialog.save()
            drain(app, worker=True)
            slide = app.processor.find("slides", "qa-slide")
            assert slide["pptCrop"]["detected"] is False
            assert slide["audioOffsetMs"] == 1200
            assert app.project.media_path(slide["pptCrop"]["file"]).is_file()
            assert "已手动校正" in str(app.photo_tree.item("qa-slide", "values"))
            report["passed"].append("CropDialog detect, corner drag API, perspective preview, save worker, refresh")
            report["screenshots"].append(screenshot(app, output / "03-ppt-corrected.png"))
            preview_ratio = app.original_canvas.winfo_width() / app.crop_canvas.winfo_width()
            report["previewWidthRatio"] = preview_ratio
            assert .8 <= preview_ratio <= 1.25, "Original/current photo previews should have comparable usable widths"

            app.tabs.select(app.audio_tab)
            app.enhance(False)
            drain(app, worker=True)
            rec = app.processor.find("recordings", "qa-recording")
            assert rec["enhancement"]["frames"] == 64000
            assert app.project.media_path(rec["enhancement"]["file"]).is_file()
            assert "已有增强副本" in str(app.audio_tree.item("qa-recording", "values"))
            report["passed"].append("Enhancement GUI confirmation, real worker, refreshed audio state and same-frame derivative")
            report["screenshots"].append(screenshot(app, output / "04-audio-enhanced.png"))

            with patch("huiji.gui.is_configured", return_value=True):
                app.upload_selected()
                drain(app)
                consent = next(w for w in app.winfo_children() if w.winfo_class() == "Toplevel" and w.title() == "上传所选录音至讯飞")
                report["screenshots"].append(screenshot(consent, output / "04b-upload-consent.png"))
                confirm = next(w for w in descendants(consent) if w.winfo_class() == "TButton" and w.cget("text") == "确认上传")
                assert_visible(consent, confirm, "Cloud upload consent confirmation")
                choice = next(w for w in descendants(consent) if w.winfo_class() == "TCombobox")
                assert choice.current() == 0 and len(choice.cget("values")) == 2
                consent.destroy()  # Do not click confirm: live uploads are forbidden.
                drain(app)
            report["passed"].append("Cloud upload consent is visible, defaults to original audio, enhancement is optional")

            app.project.jobs["qa-subtitle"] = {"type": "transcription", "id": "qa-subtitle", "recordingId": "qa-recording",
                "source": "original", "status": "pending", "createdAt": AT, "updatedAt": AT,
                "orderId": "SMOKE_ORDER", "signatureRandom": "1234567890ABCDEF", "queryCount": 0, "lastQueryAt": 0, "error": ""}
            app.project.save()
            app.tabs.select(app.sub_tab)
            app.query_pending()
            drain(app, worker=True)
            mocked_query.assert_called_once()
            assert len(app.sub_tree.get_children()) == 2
            assert app.transcript_id == "qa-subtitle"
            app.sub_tree.selection_set("0")
            app.load_segment()
            app.segment_text.delete("1.0", "end")
            app.segment_text.insert("1.0", "已校对：会议字幕与 PPT 时间轴保持关联。")
            app.start_var.set("0.250")
            app.end_var.set("1.550")
            app.save_segment()
            segment = app.processor.find("transcripts", "qa-subtitle")["segments"][0]
            assert segment["startMs"] == 250 and segment["endMs"] == 1550 and "已校对" in segment["text"]
            for fmt in ("srt", "vtt", "txt"):
                target = output / ("reviewed-subtitles." + fmt)
                answer.append(target)
                app.export_subtitle(fmt)
                drain(app, worker=True)
                assert "已校对" in target.read_text("utf-8")
            report["passed"].append("Fixture-only query worker, subtitle refresh, time/text correction, SRT/VTT/TXT GUI exports")
            report["screenshots"].append(screenshot(app, output / "05-subtitle-review.png"))
            for label in ("更改导入目录", "导出 SRT", "导出 VTT", "导出 TXT", "保存校对"):
                button = next(b for b in app.action_buttons if b.cget("text") == label)
                assert_visible(app, button, label)
            assert_visible(app, app.progress, "bottom progress bar")
            report["passed"].append("All subtitle export/edit, sidebar controls and bottom progress remain inside the high-DPI client")

            target = output / "processed-report.zip"
            answer.append(target)
            app.export_report()
            drain(app, worker=True)
            assert target.is_file()
            reopened = Project.import_zip(target, output / "roundtrip")
            assert len(reopened.manifest["talks"]) == 1
            assert reopened.manifest["slides"][0]["audioOffsetMs"] == 1200
            assert reopened.manifest["recordings"][0]["enhancement"]["frames"] == 64000
            assert "已校对" in reopened.manifest["transcripts"][0]["segments"][0]["text"]
            with zipfile.ZipFile(target) as archive:
                payload = b"".join(archive.read(name) for name in archive.namelist())
                assert b"SMOKE_KEY" not in payload and b"SMOKE_SECRET" not in payload and b"SMOKE_ORDER" not in payload
            assert sha(source) == original_zip_hash
            for path, before in hashes.items():
                assert sha(app.project.media_path(path)) == before
                assert sha(reopened.media_path(path)) == before
            report["passed"].append("Single-report ZIP GUI export/reimport, originals/durations/associations retained, job and fake credentials excluded")
            assert not report["errors"], report["errors"]
            assert not any(row["kind"] == "showerror" for row in report["messages"]), report["messages"]
            report["success"] = True
    except Exception:
        report["success"] = False
        report["failure"] = traceback.format_exc()
    finally:
        if app is not None:
            try:
                app.destroy()
            except Exception:
                pass
        (output / "gui-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), "utf-8")
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "build-tmp" / ("gui-smoke-"+uuid.uuid4().hex[:8]))
    parser.add_argument("--geometry", default="1150x790+40+30")
    args = parser.parse_args()
    result = run(args.output.resolve(), args.geometry)
    print(json.dumps({"success": result.get("success"), "report": str(args.output / "gui-report.json"),
                      "passed": result["passed"], "screenshots": result["screenshots"],
                      "failure": result.get("failure")}, ensure_ascii=False, indent=2))
    raise SystemExit(0 if result.get("success") else 1)
