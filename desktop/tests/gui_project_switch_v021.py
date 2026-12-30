"""Own-app regression for importing a new report after viewing another report.

All files are synthesized under build-tmp. Credentials, cloud, browser links and
network are blocked; whole-file audio playback uses a deterministic fake.
"""
from __future__ import annotations

import argparse
from contextlib import ExitStack
import io
import json
from pathlib import Path
import socket
import sys
import traceback
from unittest.mock import patch
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT),str(ROOT / "tests")]

from PIL import Image
from huiji import gui
from huiji.archive import Project,_write_stored_zip,media_path
from gui_smoke import make_fixture,drain,sha
from gui_smoke_v020 import make_timeline_fixture,FakePlayer,forbidden


def no_subtitles_fixture(path, *, same_ids=False):
    base = path.with_name(path.stem+"-base.zip")
    manifest = make_fixture(base)
    with zipfile.ZipFile(base) as archive:
        files = {name:archive.read(name) for name in archive.namelist() if name != "manifest.json"}
    manifest["meeting"]["title"] = "合成项目 C · 同 ID" if same_ids else "合成项目 B · 无字幕"
    if not same_ids:
        manifest["meeting"]["id"] = "meeting-B"
        manifest["talks"][0].update(id="talk-B",meetingId="meeting-B")
        for kind in ("recordings","slides"):
            for row in manifest[kind]:
                old = row["file"]
                row.update(id="recording-B" if kind=="recordings" else "slide-B",meetingId="meeting-B",talkId="talk-B")
                if kind == "slides":
                    row["recordingId"] = "recording-B"
                row["file"] = media_path(kind,row)
                files[row["file"]] = files.pop(old)
    # Different bytes for a same-ID import expose stale photo-cache reuse.
    image = Image.new("RGB",(1280,900),"#dca98b" if same_ids else "#8bb4d8")
    stream = io.BytesIO();image.save(stream,"JPEG",quality=94);image.close()
    files[manifest["slides"][0]["file"]] = stream.getvalue()
    _write_stored_zip(path,[("manifest.json",json.dumps(manifest,ensure_ascii=False).encode("utf-8"))]+list(files.items()))
    return manifest


def run(output):
    output.mkdir(parents=True,exist_ok=False)
    sources = {name:output/(name+".zip") for name in ("A","B","C")}
    make_timeline_fixture(sources["A"])
    no_subtitles_fixture(sources["B"])
    no_subtitles_fixture(sources["C"],same_ids=True)
    hashes = {name:sha(path) for name,path in sources.items()}
    report = {"passed":[],"errors":[],"messages":[],"credentials":"blocked","network":"blocked",
              "fixtures":"synthetic A with subtitles; B without subtitles/different IDs; C without subtitles/same IDs"}
    app = None

    def message(kind):
        def show(title,text,**kwargs):
            report["messages"].append({"kind":kind,"title":title,"text":str(text)})
            return kind=="askyesno"
        return show

    def import_source(name):
        app.import_zip(str(sources[name]))
        drain(app,worker=True)
        assert not [row for row in report["messages"] if row["kind"]=="showerror"],report["messages"]
        assert not report["errors"],report["errors"]

    def load_a_segment(index=1):
        app.tabs.select(app.sub_tab)
        app.version.current(app.subtitle_ids.index("qa-subtitle-A"))
        app.version.event_generate("<<ComboboxSelected>>")
        app.sub_tree.selection_set(str(index))
        app.sub_tree.event_generate("<<TreeviewSelect>>")
        drain(app)

    try:
        with ExitStack() as mocks:
            mocks.enter_context(patch("socket.create_connection",forbidden))
            mocks.enter_context(patch.object(socket.socket,"connect",forbidden))
            for target in ("huiji.credentials._api","huiji.gui.is_configured","huiji.gui.load_credentials",
                           "huiji.gui.save_credentials","huiji.gui.delete_credentials","huiji.controller.load_credentials",
                           "huiji.xfyun.submit","huiji.xfyun.query","huiji.gui.webbrowser.open"):
                mocks.enter_context(patch(target,forbidden))
            mocks.enter_context(patch.object(gui,"AudioPlayer",FakePlayer))
            for kind in ("showinfo","showerror","askyesno"):
                mocks.enter_context(patch.object(gui.messagebox,kind,message(kind)))
            app = gui.App()
            app.geometry("1150x790+40+30")
            app.workspace = output/"workspace"
            app.auto_query.set(False)
            app.report_callback_exception = lambda typ,exc,tb:report["errors"].append("".join(traceback.format_exception(typ,exc,tb)))
            import_source("A")
            a_root = app.project.root
            load_a_segment()
            app.play_segment()
            app.player.seek(1500)
            app.sync_playback_controls()
            assert app.timeline_slide_id == "qa-slide" and app._timeline_photo is not None
            edited = "项目 A 的草稿必须在导入项目 B 之前保存。"
            app.segment_text.delete("1.0","end");app.segment_text.insert("1.0",edited)
            drain(app)
            assert app.editor_dirty
            # Exercise the user's exact path: import worker, not a bare model load.
            import_source("B")
            b_project = app.project
            assert Project.load(a_root).manifest["transcripts"][0]["segments"][1]["text"] == edited
            assert app.project.manifest["meeting"]["id"] == "meeting-B"
            assert app.transcript_id is None and app.loaded_segment is None and app.subtitle_ids == []
            assert not app.sub_tree.get_children() and not app.segment_text.get("1.0","end").strip()
            assert not app.start_var.get() and not app.end_var.get() and not app.editor_dirty
            assert app._player_recording_id is None and app.player.path is None
            assert not app._player_enhanced and not app._audio_enhanced_choice and not app.playback_positions
            assert app.timeline_slide_id is None and app._timeline_photo is None and app.timeline_position_ms == 0
            assert app.timeline_recording_id in (None,"recording-B")
            assert app._playing_segment is None
            assert app.selected(app.photo_tree) == "slide-B" and app.selected(app.audio_tree) == "recording-B"
            assert app.tabs.select() == str(app.photo_tab)
            report["passed"].append("Import A-with-subtitles to B-without-subtitles saves A draft and clears old audio/editor/timeline/cache/selection state")

            # Old reports without subtitles can still have an active timeline.
            app.play_audio(False);app.player.seek(3000);app.preview_timeline("recording-B",3000)
            assert app.timeline_slide_id == "slide-B"
            import_source("A")
            assert app.project.root != a_root
            assert app.selected(app.photo_tree) == "qa-slide" and app.selected(app.audio_tree) == "qa-recording"
            assert app.timeline_slide_id != "slide-B" and app._player_recording_id is None and app.player.path is None
            report["passed"].append("Import from an old no-subtitle report also clears its nonempty picture and playback cursor")

            load_a_segment()
            app.play_segment();app.player.seek(3200);app.sync_playback_controls()
            assert app.timeline_slide_id == "qa-slide-later"
            app._audio_enhanced_choice = True
            import_source("C")
            assert app.project.manifest["meeting"]["title"] == "合成项目 C · 同 ID"
            assert app.selected(app.photo_tree) == "qa-slide" and app.selected(app.audio_tree) == "qa-recording"
            assert not app.playback_positions and not app._audio_enhanced_choice
            assert app.timeline_slide_id is None and app._timeline_photo is None and app.timeline_position_ms == 0
            assert app._player_recording_id is None and app.player.path is None
            assert not app.transcript_id and not app.loaded_segment and not app.sub_tree.get_children()
            report["passed"].append("Same record IDs in a different project do not reuse old seek position, enhancement choice, subtitle IDs or image cache")

            # Direct set_project is also safe: preparation may fail before reset.
            app.set_project(Project.load(a_root));load_a_segment()
            old_project,old_processor = app.project,app.processor
            app.play_segment();app.player.seek(1500);app.sync_playback_controls()
            invalid_draft = "非法时间的草稿仍然保留在原项目编辑框。"
            app.segment_text.delete("1.0","end");app.segment_text.insert("1.0",invalid_draft)
            app.start_var.set("nan");drain(app)
            try:app.set_project(b_project)
            except ValueError:pass
            else:raise AssertionError("Invalid draft must block project switching")
            assert app.project is old_project and app.processor is old_processor
            assert app.editor_dirty and app.start_var.get()=="nan" and app.segment_text.get("1.0","end").strip()==invalid_draft
            assert app.timeline_slide_id=="qa-slide" and app.player.is_playing
            report["passed"].append("Invalid draft time rejects switching before changing the old project, playback or editor")

            app.start_var.set("1.300")
            with patch.object(old_processor,"edit_segment",side_effect=OSError("Synthetic draft save failure")):
                try:app.set_project(b_project)
                except OSError:pass
                else:raise AssertionError("Failed save must block project switching")
            assert app.project is old_project and app.processor is old_processor and app.editor_dirty
            assert app.segment_text.get("1.0","end").strip()==invalid_draft
            report["passed"].append("Draft-save failure leaves the current project and editable text intact")

            with patch.object(gui.Processor,"recover_jobs",side_effect=OSError("Synthetic job recovery failure")):
                try:app.set_project(b_project)
                except OSError:pass
                else:raise AssertionError("Failed new-project preparation must not half-switch")
            assert app.project is old_project and app.processor is old_processor
            assert app.player.is_playing and app.timeline_slide_id=="qa-slide"
            assert Project.load(a_root).manifest["transcripts"][0]["segments"][1]["text"]==invalid_draft
            report["passed"].append("New-project job recovery happens before view replacement, so failed preparation keeps the old project usable")

            app.set_project(b_project);drain(app)
            app.timeline_slide_id = "missing-stale-slide"
            app.render_timeline_image(force=True)
            assert app.timeline_slide_id is None and app._timeline_photo is None
            assert "尚无" in app.timeline_caption.get()
            report["passed"].append("Timeline renderer defensively clears a removed or foreign slide instead of raising a missing-record error")
            for name,path in sources.items():
                assert sha(path)==hashes[name]
            assert not report["errors"],report["errors"]
            assert not [row for row in report["messages"] if row["kind"]=="showerror"],report["messages"]
            report["passed"].append("Synthetic source ZIP hashes remain unchanged; no real projects, credentials or cloud are accessed")
            report["success"] = True
    except Exception:
        report["success"] = False
        report["failure"] = traceback.format_exc()
    finally:
        if app is not None:
            try:app.destroy()
            except Exception:pass
        (output/"project-switch.json").write_text(json.dumps(report,ensure_ascii=False,indent=2),"utf-8")
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output",type=Path,default=ROOT/"build-tmp"/("project-switch-v021-"+uuid.uuid4().hex[:8]))
    args = parser.parse_args()
    report = run(args.output.resolve())
    print(json.dumps(report,ensure_ascii=False,indent=2))
    raise SystemExit(0 if report.get("success") else 1)
