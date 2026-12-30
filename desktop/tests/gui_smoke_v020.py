"""Version 0.2 own-window GUI regression; synthetic files, no real credentials/cloud.

Run from project root with .venv/Scripts/python.exe tests/gui_smoke_v020.py.
Audio output is replaced by a deterministic player so seek callbacks can be
asserted without producing sound or touching another application's playback.
"""
from __future__ import annotations

import argparse
import copy
from contextlib import ExitStack
import io
import json
import os
from pathlib import Path
import socket
import sys
import traceback
from types import SimpleNamespace
from unittest.mock import patch
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tests"))

from PIL import Image, ImageDraw
from huiji import gui
from huiji.archive import Project, _write_stored_zip, media_path, subtitle_path, subtitle_text
from gui_smoke import make_fixture, drain, assert_visible, descendants, sha


def screenshot(window, path):
    """Render only this process's Tk HWND; never capture the desktop compositor.

    ImageGrab of a screen rectangle can capture another foreground window over
    the test app. PrintWindow requests the owned window's client rendering even
    while an unrelated full-screen application covers it.
    """
    import ctypes
    from ctypes import wintypes
    window.update_idletasks()
    user = ctypes.WinDLL("user32", use_last_error=True)
    gdi = ctypes.WinDLL("gdi32", use_last_error=True)
    user.GetAncestor.argtypes = [wintypes.HWND,wintypes.UINT]
    user.GetAncestor.restype = wintypes.HWND
    user.GetWindowThreadProcessId.argtypes = [wintypes.HWND,ctypes.POINTER(wintypes.DWORD)]
    user.GetClientRect.argtypes = [wintypes.HWND,ctypes.POINTER(wintypes.RECT)]
    user.GetDC.argtypes = [wintypes.HWND]
    user.GetDC.restype = wintypes.HDC
    user.ReleaseDC.argtypes = [wintypes.HWND,wintypes.HDC]
    user.PrintWindow.argtypes = [wintypes.HWND,wintypes.HDC,wintypes.UINT]
    gdi.CreateCompatibleDC.argtypes = [wintypes.HDC]
    gdi.CreateCompatibleDC.restype = wintypes.HDC
    gdi.CreateCompatibleBitmap.argtypes = [wintypes.HDC,ctypes.c_int,ctypes.c_int]
    gdi.CreateCompatibleBitmap.restype = wintypes.HBITMAP
    gdi.SelectObject.argtypes = [wintypes.HDC,wintypes.HANDLE]
    gdi.SelectObject.restype = wintypes.HANDLE
    gdi.DeleteDC.argtypes = [wintypes.HDC]
    gdi.DeleteObject.argtypes = [wintypes.HANDLE]
    gdi.GetDIBits.argtypes = [wintypes.HDC,wintypes.HBITMAP,wintypes.UINT,wintypes.UINT,
                             ctypes.c_void_p,ctypes.c_void_p,wintypes.UINT]
    hwnd = user.GetAncestor(window.winfo_id(),2)
    process = wintypes.DWORD()
    user.GetWindowThreadProcessId(hwnd,ctypes.byref(process))
    assert process.value == os.getpid(), "Refuse to capture a window outside the QA process"
    rect = wintypes.RECT()
    assert user.GetClientRect(hwnd,ctypes.byref(rect))
    width,height = rect.right-rect.left,rect.bottom-rect.top
    hdc = user.GetDC(hwnd)
    memory = gdi.CreateCompatibleDC(hdc)
    bitmap = gdi.CreateCompatibleBitmap(hdc,width,height)
    previous = gdi.SelectObject(memory,bitmap)
    try:
        assert user.PrintWindow(hwnd,memory,3), "Owned window did not support PrintWindow"
        info = ctypes.create_string_buffer(40)
        import struct
        struct.pack_into("<IiiHHIIiiII",info,0,40,width,-height,1,32,0,width*height*4,0,0,0,0)
        buffer = ctypes.create_string_buffer(width*height*4)
        assert gdi.GetDIBits(memory,bitmap,0,height,buffer,info,0) == height
        image = Image.frombuffer("RGB",(width,height),buffer.raw,"raw","BGRX",0,1)
        extrema = image.convert("L").getextrema()
        assert extrema[1]-extrema[0] >= 10, "Owned-window rendering is blank"
        image.save(path)
        return {"saved":True,"path":str(path),"size":[width,height],"capture":"owned HWND PrintWindow; no screen capture"}
    finally:
        gdi.SelectObject(memory,previous)
        gdi.DeleteObject(bitmap)
        gdi.DeleteDC(memory)
        user.ReleaseDC(hwnd,hdc)


class FakePlayer:
    """Match the real AudioPlayer public API and record explicit seeks."""

    def __init__(self, *args, **kwargs):
        self.path = None
        self.position_ms = 0
        self.duration_ms = 0
        self.is_playing = False
        self.calls = []

    def open(self, path, *, preserve_position=False):
        path = Path(path).resolve()
        self.calls.append(("open", str(path), preserve_position))
        if path == self.path:
            return
        self.path = path
        self.duration_ms = 4000
        if not preserve_position:
            self.position_ms = 0
            self.is_playing = False

    def play(self, start_ms=None):
        self.calls.append(("play", start_ms))
        if start_ms is not None:
            self.position_ms = max(0, min(self.duration_ms, int(start_ms)))
        elif self.position_ms >= self.duration_ms:
            self.position_ms = 0
        self.is_playing = self.position_ms < self.duration_ms

    def pause(self):
        self.calls.append(("pause",))
        self.is_playing = False

    def seek(self, milliseconds):
        self.position_ms = max(0, min(self.duration_ms, int(milliseconds)))
        self.calls.append(("seek", self.position_ms))

    def stop(self):
        self.calls.append(("stop",))
        self.position_ms = 0
        self.is_playing = False

    def close(self):
        self.calls.append(("close",))
        self.path = None
        self.position_ms = self.duration_ms = 0
        self.is_playing = False


def make_timeline_fixture(path):
    """Wrong wall clocks ensure GUI must use recording id plus audio offset."""
    base = path.with_name("base-fixture.zip")
    manifest = make_fixture(base)
    with zipfile.ZipFile(base) as archive:
        files = {name: archive.read(name) for name in archive.namelist()
                 if name not in ("manifest.json", "index.html", "summary.md")}
    base.unlink()
    manifest["version"] = 3
    manifest["videos"] = []
    r1 = manifest["recordings"][0]
    r2 = {**r1, "id": "qa-recording-B", "name": "另一段录音 · 不串页"}
    r2["file"] = media_path("recordings", r2)
    manifest["recordings"].append(r2)
    files[r2["file"]] = files[r1["file"]]
    first = manifest["slides"][0]
    first.update(filename="A-第一页.jpg", note="A 第一页，1200ms 后可见", capturedAt="2026-01-01T00:00:00Z")
    specs = [
        ("qa-slide-later", "A-第二页.jpg", 2, r1["id"], 2800, "#9acbe6"),
        ("qa-unlinked", "未关联照片.jpg", 3, None, None, "#e3a0a0"),
        ("qa-slide-B", "B-专属页面.jpg", 4, r2["id"], 0, "#a5d3ac"),
    ]
    for sid, filename, order, rid, offset, color in specs:
        row = {**first, "id": sid, "filename": filename, "note": filename,
               "order": order, "recordingId": rid, "audioOffsetMs": offset,
               "capturedAt": "2030-01-01T00:00:00Z"}
        row["file"] = media_path("slides", row)
        manifest["slides"].append(row)
        image = Image.new("RGB", (1200, 800), color)
        draw = ImageDraw.Draw(image)
        draw.text((100, 250), sid, fill="#203c32", font_size=65)
        stream = io.BytesIO()
        image.save(stream, "JPEG", quality=94)
        image.close()
        files[row["file"]] = stream.getvalue()
    manifest["transcripts"] = []
    for sid, recording, times in (
        ("qa-subtitle-A", r1, [(200, 900, "首图前：应明确显示暂无对应图片"),
                               (1300, 1800, "第一张 PPT 的讲解"),
                               (3000, 3800, "第二张 PPT 的讲解")]),
        ("qa-subtitle-B", r2, [(1000, 1800, "另一录音的专属页面")]),
    ):
        row = {"id": sid, "meetingId": manifest["meeting"]["id"],
               "talkId": manifest["talks"][0]["id"], "recordingId": recording["id"],
               "provider": "xfyun-file-llm", "source": "original", "status": "complete",
               "createdAt": "2026-10-20T01:00:00Z", "updatedAt": "2026-10-20T01:00:00Z",
               "segments": [{"startMs": start, "endMs": end, "text": text, "speaker": "1"}
                            for start, end, text in times],
               "files": {fmt: subtitle_path(sid, fmt) for fmt in ("srt", "vtt", "txt")}}
        manifest["transcripts"].append(row)
        for fmt, name in row["files"].items():
            files[name] = subtitle_text(row["segments"], fmt).encode("utf-8")
    entries = [("manifest.json", json.dumps(manifest, ensure_ascii=False).encode("utf-8")),
               ("index.html", b"<!doctype html><title>local fixture</title>"),
               ("summary.md", b"Synthetic timeline GUI regression")]
    _write_stored_zip(path, entries + list(files.items()))
    return manifest


def button(parent, text):
    return next(w for w in descendants(parent)
                if w.winfo_class() == "TButton" and w.cget("text") == text)


def assert_inside(app, widget, label):
    """Resizable content may be shorter than its requested number of text rows."""
    app.update_idletasks()
    assert widget.winfo_ismapped(), label + " is not mapped"
    parent_name = widget.winfo_parent()
    while parent_name:
        parent = widget.nametowidget(parent_name)
        x,y = widget.winfo_rootx()-parent.winfo_rootx(),widget.winfo_rooty()-parent.winfo_rooty()
        assert x >= -1 and y >= -1 and x+widget.winfo_width() <= parent.winfo_width()+1 and y+widget.winfo_height() <= parent.winfo_height()+1, label + " is clipped by a parent"
        if parent == app:
            break
        parent_name = parent.winfo_parent()


def forbidden(*args, **kwargs):
    raise AssertionError("GUI QA forbids live network and real credential APIs")


def run(output, geometry="1150x790+40+30"):
    try:
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        pass
    output.mkdir(parents=True, exist_ok=False)
    report = {"cloud": "blocked", "credentialStore": "blocked",
              "passed": [], "screenshots": [], "errors": [], "messages": []}
    source = output / "timeline-fixture.zip"
    original = make_timeline_fixture(source)
    original_hash = sha(source)
    app = None

    def message(kind):
        def show(title, text, **kwargs):
            report["messages"].append({"kind": kind, "title": title, "text": str(text)})
            return kind == "askyesno"
        return show

    try:
        with ExitStack() as mocks:
            mocks.enter_context(patch("socket.create_connection", forbidden))
            mocks.enter_context(patch.object(socket.socket, "connect", forbidden))
            mocks.enter_context(patch("huiji.credentials._api", forbidden))
            for name in ("is_configured", "load_credentials", "save_credentials", "delete_credentials"):
                mocks.enter_context(patch("huiji.gui." + name, forbidden))
            mocks.enter_context(patch("huiji.controller.load_credentials", forbidden))
            mocks.enter_context(patch("huiji.xfyun.submit", forbidden))
            mocks.enter_context(patch("huiji.xfyun.query", forbidden))
            mocks.enter_context(patch("huiji.gui.webbrowser.open", forbidden))
            for kind in ("showinfo", "showerror", "askyesno"):
                mocks.enter_context(patch.object(gui.messagebox, kind, message(kind)))
            # Set below after integration: patch the class imported by the GUI.
            mocks.enter_context(patch.object(gui, "AudioPlayer", FakePlayer))
            app = gui.App()
            app.geometry(geometry)
            report["display"] = {"screen": [app.winfo_screenwidth(), app.winfo_screenheight()],
                                 "tkScaling": float(app.tk.call("tk", "scaling")),
                                 "pixelsPerInch": app.winfo_fpixels("1i"), "geometry": geometry}
            app.auto_query.set(False)
            app.report_callback_exception = lambda typ, exc, tb: report["errors"].append(
                "".join(traceback.format_exception(typ, exc, tb)))
            app.workspace = output / "workspace"
            app.import_zip(str(source))
            drain(app, worker=True)
            assert app.project is not None
            assert len(app.photo_tree.get_children()) == 4
            assert "未关联" in str(app.photo_tree.item("qa-unlinked", "values"))
            before = {row["file"]: sha(app.project.media_path(row["file"]))
                      for kind in ("slides", "recordings") for row in original[kind]}
            report["passed"].append("Two recordings, linked and unlinked pages import without timeline reconstruction")

            # Integration-specific interactions are added once the GUI lands.
            exercise_v020(app, output, report)

            target = output / "roundtrip.zip"
            app.flush_editor()
            app.project.export_report(app.talk_id, target)
            reopened = Project.import_zip(target, output / "roundtrip")
            for path, digest in before.items():
                assert sha(app.project.media_path(path)) == digest
                assert sha(reopened.media_path(path)) == digest
            for kind in ("slides", "recordings"):
                old = {r["id"]: r for r in original[kind]}
                for row in reopened.manifest[kind]:
                    if kind == "slides":
                        assert row.get("recordingId") == old[row["id"]].get("recordingId")
                        assert row.get("audioOffsetMs") == old[row["id"]].get("audioOffsetMs")
                    else:
                        for key in ("durationMs", "frames", "segments", "events"):
                            assert row.get(key) == old[row["id"]].get(key)
            assert sha(source) == original_hash
            report["passed"].append("Original bytes, source ZIP, audio timing and per-page recording offsets survive export/reimport")
            assert not report["errors"], report["errors"]
            assert not [m for m in report["messages"] if m["kind"] == "showerror"], report["messages"]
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


def exercise_v020(app, output, report):
    app.tabs.select(app.audio_tab)
    app.audio_tree.selection_set("qa-recording")
    drain(app)
    app.enhance(False)
    drain(app, worker=True)
    rec = app.processor.find("recordings", "qa-recording")
    assert rec["enhancement"]["frames"] == 64000
    app.play_audio(False)
    drain(app)
    assert isinstance(app.player, FakePlayer) and app.player.is_playing
    assert app.player.path == app.project.media_path(rec["file"]).resolve()
    assert app.audio_playback.duration == 4000
    assert "00:00:04" in app.audio_playback.time_text.get()
    assert_visible(app, app.audio_playback.scale, "Audio seek scale")
    assert_visible(app, app.audio_playback.toggle_button, "Audio pause/play button")
    scale = app.audio_playback.scale
    def drag_bar(bar, fraction):
        scale = bar.scale
        x = round(8 + fraction * max(1, scale.winfo_width()-16))
        y = scale.winfo_height() // 2
        scale.event_generate("<ButtonPress-1>", x=8, y=y)
        scale.event_generate("<B1-Motion>", x=x, y=y)
        scale.event_generate("<ButtonRelease-1>", x=x, y=y)
        drain(app)
        return round(fraction * bar.duration)
    expected = drag_bar(app.audio_playback, .70)
    assert abs(app.player.position_ms-expected) <= 20, app.player.calls
    assert any(row[0] == "seek" and abs(row[1]-2800) <= 20 for row in app.player.calls)
    assert app.player.is_playing, "Dragging while playing must keep playing"
    app.audio_playback.toggle_button.invoke()
    drain(app)
    assert not app.player.is_playing
    drag_bar(app.audio_playback, .5)
    assert not app.player.is_playing and abs(app.player.position_ms-2000) <= 20
    app.play_audio(True)
    drain(app)
    assert app.player.path == app.project.media_path(rec["enhancement"]["file"]).resolve()
    assert abs(app.player.position_ms-2000) <= 20
    assert app.player.calls[-2][0] == "open" or any(row[:1] == ("open",) and row[2] for row in app.player.calls)
    app.audio_playback.toggle_button.invoke()
    drain(app)
    assert not app.player.is_playing
    report["passed"].append("Real audio seek-scale drag calls whole-file seek; play/pause, duration and original/enhanced position retention")
    report["screenshots"].append(screenshot(app, output / "01-audio-seek.png"))

    # Use a real crop derivative in the picture viewer and subsequent ZIP roundtrip.
    app.processor.apply_crop("qa-slide", [.13,.15,.85,.22,.80,.83,.12,.77], False)
    app.tabs.select(app.sub_tab)
    menu_button = app.transcription_menu_button
    assert_visible(app,menu_button,"Transcription task menu")
    menu = menu_button.nametowidget(menu_button.cget("menu"))
    labels = [menu.entrycget(index,"label") for index in range(menu.index("end")+1)
              if menu.type(index) != "separator"]
    assert labels == ["生成新字幕…","查询待处理订单","自动查询已提交订单","订单与错误详情","打开讯飞控制台"]
    menu.invoke(2)
    assert app.auto_query.get()
    menu.invoke(2)
    assert not app.auto_query.get()
    app.version.current(app.subtitle_ids.index("qa-subtitle-A"))
    app.version.event_generate("<<ComboboxSelected>>")
    drain(app)
    app.stop_audio(reset=True, close=True)
    def choose_segment(index):
        app.sub_tree.selection_set(str(index))
        app.sub_tree.event_generate("<<TreeviewSelect>>")
        drain(app)
    choose_segment(0)
    assert app.timeline_slide_id is None, "Do not infer first image before its saved audio offset"
    assert "尚无" in app.timeline_caption.get()
    choose_segment(1)
    assert app.timeline_recording_id == "qa-recording"
    assert app.timeline_slide_id == "qa-slide", (app.timeline_slide_id,app.timeline_position_ms)
    assert "裁剪版" in app.timeline_caption.get()
    assert app._timeline_photo is not None and app.timeline_canvas.find_all()
    report["subtitleLayoutDefault"] = {
        "listHeight":app.sub_tree.winfo_height(),"editorHeight":app.segment_text.winfo_height(),
        "pictureHeight":app.timeline_canvas.winfo_height(),"sash":app.subtitle_panes.sashpos(0),
        "panesHeight":app.subtitle_panes.winfo_height()}
    report["screenshots"].append(screenshot(app, output / "02a-subtitles-default.png"))
    assert app.sub_tree.winfo_height() >= 65, "Recognition list needs a header and at least one visible row"
    assert_inside(app, app.segment_text, "Subtitle text editor")
    assert app.segment_text.winfo_height() >= 60, "Subtitle editor must remain usable at the minimum window size"
    app.play_segment()
    drain(app)
    assert app.player.path == app.project.media_path(rec["file"]).resolve()
    assert app.player.calls[-1] == ("play", 1000), app.player.calls[-5:]
    assert app.player.position_ms == 1000
    assert not (app.project.root / ".playback").exists(), "Subtitle playback must not create temporary audio slices"
    app.subtitle_playback.commit(1500)
    drain(app)
    assert app.timeline_slide_id == "qa-slide"
    drag_bar(app.subtitle_playback, .8)
    assert abs(app.player.position_ms-3200) <= 20
    assert app.timeline_slide_id == "qa-slide-later"
    app.subtitle_playback.toggle_button.invoke()
    drain(app)
    assert not app.player.is_playing
    report["passed"].append("Subtitle selection, replay and real seek controls select correct PPT by recordingId/audioOffset, including no image before first capture")

    choose_segment(2)
    app.segment_text.delete("1.0", "end")
    edited = "正在校对的文字：播放进度更新不应覆盖这段草稿。"
    app.segment_text.insert("1.0", edited)
    drain(app)
    assert app.editor_dirty
    stored = copy.deepcopy(app.processor.find("transcripts", "qa-subtitle-A")["segments"][2])
    app.player.position_ms = 1500
    app.sync_playback_controls()
    drain(app)
    assert app.timeline_slide_id == "qa-slide"
    assert app.editor_dirty and app.segment_text.get("1.0","end").strip() == edited
    details = app.subtitle_detail_panes
    detail_sash = details.sashpos(0)
    old_image_width = app.timeline_canvas.winfo_width()
    y = details.winfo_height() // 2
    details.event_generate("<ButtonPress-1>",x=detail_sash+2,y=y)
    details.event_generate("<B1-Motion>",x=detail_sash-38,y=y)
    details.event_generate("<ButtonRelease-1>",x=detail_sash-38,y=y)
    drain(app)
    assert abs(details.sashpos(0)-detail_sash) >= 20
    assert abs(app.timeline_canvas.winfo_width()-old_image_width) >= 20
    assert app.segment_text.get("1.0","end").strip() == edited
    assert app.processor.find("transcripts", "qa-subtitle-A")["segments"][2] == stored
    app.start_var.set("nan")
    with patch.object(gui.messagebox,"showerror") as invalid_edit:
        app.version.current(app.subtitle_ids.index("qa-subtitle-B"))
        app.version.event_generate("<<ComboboxSelected>>")
        drain(app)
        invalid_edit.assert_called_once()
    assert app.transcript_id == "qa-subtitle-A" and app.editor_dirty
    assert app.version.current() == app.subtitle_ids.index("qa-subtitle-A")
    assert app.segment_text.get("1.0","end").strip() == edited
    app.start_var.set("3.000")
    report["passed"].append("Playback time, picture and highlighting updates preserve unsaved subtitle edits")

    # Exercise native sash mouse bindings rather than changing geometry only.
    panes = app.subtitle_panes
    old_sash = panes.sashpos(0)
    old_tree_height = app.sub_tree.winfo_height()
    new_sash = old_sash + 35
    x = panes.winfo_width() // 2
    panes.event_generate("<ButtonPress-1>",x=x,y=old_sash+2)
    panes.event_generate("<B1-Motion>",x=x,y=new_sash+2)
    panes.event_generate("<ButtonRelease-1>",x=x,y=new_sash+2)
    drain(app)
    assert abs(panes.sashpos(0)-old_sash) >= 10, (old_sash,panes.sashpos(0))
    assert abs(app.sub_tree.winfo_height()-old_tree_height) >= 10
    assert app.sub_tree.winfo_height() >= 65, "Dragging must preserve at least one visible subtitle row"
    assert app.segment_text.winfo_height() >= 60, "Dragging must preserve a usable subtitle editor"
    assert app.editor_dirty and app.segment_text.get("1.0","end").strip() == edited
    for widget,label in ((app.subtitle_playback.scale,"Subtitle seek scale"),
                         (app.subtitle_playback.toggle_button,"Subtitle play/pause"),
                         (button(app.sub_tab,"保存校对"),"Save correction"),
                         (button(app.sub_tab,"回听这一句"),"Replay sentence"),
                         (button(app.sub_tab,"SRT"),"Export SRT"),
                         (button(app.sub_tab,"VTT"),"Export VTT"),
                         (button(app.sub_tab,"TXT"),"Export TXT"),
                         (app.progress,"Task progress")):
        assert_visible(app,widget,label)
    assert app.timeline_canvas.winfo_width() >= 150 and app.timeline_canvas.winfo_height() >= 50
    report["passed"].append("Native vertical sash dragging resizes recognition list while fixed playback, save/replay and export controls remain visible at 150% DPI")
    report["screenshots"].append(screenshot(app, output / "02-subtitles-resized.png"))

    # Changing subtitle version must flush the draft and show only that recording's image.
    app.version.current(app.subtitle_ids.index("qa-subtitle-B"))
    app.version.event_generate("<<ComboboxSelected>>")
    drain(app)
    assert app.processor.find("transcripts", "qa-subtitle-A")["segments"][2]["text"] == edited
    choose_segment(0)
    assert app.timeline_recording_id == "qa-recording-B"
    assert app.timeline_slide_id == "qa-slide-B", (app.timeline_slide_id,app.timeline_position_ms)
    assert not app.player.is_playing
    app.subtitle_playback.commit(2000)
    drain(app)
    assert app._player_recording_id == "qa-recording-B"
    assert app.timeline_slide_id == "qa-slide-B"
    assert app.timeline_slide_id != "qa-unlinked"
    assert "未关联" in str(app.photo_tree.item("qa-unlinked","values"))
    app.tabs.select(app.audio_tab)
    app.audio_playback.commit(3000)
    drain(app)
    assert app._player_recording_id == "qa-recording"
    assert app.playback_positions["qa-recording-B"] == 2000
    assert app.timeline_recording_id == "qa-recording-B"
    assert app.timeline_slide_id == "qa-slide-B", "An unrelated audio-page selection must not change subtitle recording scope"
    app.tabs.select(app.sub_tab)
    drain(app)
    report["passed"].append("Changing transcript recording preserves corrected text, avoids audio/page cross-linking and keeps unassociated photos explicit")
    report["screenshots"].append(screenshot(app, output / "03-other-recording.png"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "build-tmp" / ("gui-v020-"+uuid.uuid4().hex[:8]))
    parser.add_argument("--geometry", default="1150x790+40+30")
    args = parser.parse_args()
    result = run(args.output.resolve(), args.geometry)
    print(json.dumps({"success": result.get("success"), "report": str(args.output / "gui-report.json"),
                      "passed": result["passed"], "screenshots": result["screenshots"],
                      "failure": result.get("failure")}, ensure_ascii=False, indent=2))
    raise SystemExit(0 if result.get("success") else 1)
