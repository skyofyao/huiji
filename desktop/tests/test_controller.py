"""Integration regression: real local projects/media, fake credentials/cloud only."""
from __future__ import annotations

import copy
import hashlib
import io
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest import mock
import zipfile

from PIL import Image

from huiji import controller, xfyun
from huiji.archive import Project
from huiji.credentials import Credentials
from test_archive import fixture, write_fixture


class ControllerTests(unittest.TestCase):
    def setUp(self):
        temp_root = Path(__file__).resolve().parents[1] / "build-tmp"
        temp_root.mkdir(exist_ok=True)
        self.tmp = tempfile.TemporaryDirectory(prefix="controller-test-", dir=temp_root)
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        manifest, files = fixture()
        image = Image.new("RGB", (900, 600), "#ddddee")
        png = io.BytesIO()
        image.save(png, "PNG")
        image.close()
        files[manifest["slides"][0]["file"]] = png.getvalue()
        source = write_fixture(self.root / "source.zip", manifest, files)
        self.project = Project.import_zip(source, self.root / "projects")
        self.processor = controller.Processor(self.project)
        self.dummy = Credentials("offline-app", "offline-key", "offline-secret")

    def test_upload_once_and_nonce_restored_without_reupload(self):
        original_job = xfyun.Job("task-123", "Abcdef1234567890", 25000)
        def submit(*args, **kwargs):
            # Check durable intent exists before any upload attempt.
            saved = Project.load(self.project.root)
            self.assertEqual(len(saved.jobs), 1)
            self.assertEqual(next(iter(saved.jobs.values()))["status"], "uploading")
            return original_job
        with mock.patch.object(controller, "load_credentials", return_value=self.dummy), \
                mock.patch.object(xfyun, "submit", side_effect=submit) as uploaded:
            job = self.processor.upload("recording-a", cancel=threading.Event())
            self.assertEqual(job["status"], "pending")
            with self.assertRaises(ValueError):
                self.processor.upload("recording-a")
            self.assertEqual(uploaded.call_count, 1)
        restored = Project.load(self.project.root)
        restored_job = restored.jobs[job["id"]]
        self.assertEqual(restored_job["orderId"], original_job.order_id)
        self.assertEqual(restored_job["signatureRandom"], original_job.signature_random)
        self.assertNotIn("offline-secret", (restored.root / "project.json").read_text("utf-8"))

    def test_resumed_query_creates_subtitle_and_export_excludes_cloud_state(self):
        self.project.jobs["job-test"] = {"type": "transcription", "id": "job-test", "recordingId": "recording-a",
            "status": "uploading", "orderId": "task-123", "signatureRandom": "Abcdef1234567890",
            "estimatedMs": 15000, "queryCount": 0, "lastQueryAt": 0, "source": "original",
            "createdAt": "2026-10-19T02:00:00Z"}
        self.project.save()
        restored = Project.load(self.project.root)
        processor = controller.Processor(restored)
        processor.recover_jobs()
        self.assertEqual(restored.jobs["job-test"]["status"], "pending")
        result = xfyun.QueryResult("complete", [{"startMs": 100, "endMs": 900, "text": "原始发言", "speaker": ""}],
                                  "转写完成", original_duration_ms=1000)
        with mock.patch.object(controller, "load_credentials", return_value=self.dummy), \
                mock.patch.object(xfyun, "query", return_value=result) as queried, \
                mock.patch.object(xfyun, "submit") as uploaded:
            job = processor.query("job-test", manual=True)
            uploaded.assert_not_called()
            self.assertEqual(queried.call_args.args[0].signature_random, "Abcdef1234567890")
            self.assertEqual(job["status"], "complete")
        reopened = Project.load(restored.root)
        self.assertEqual(reopened.manifest["transcripts"][0]["segments"], result.segments)
        exported = reopened.export_report("talk-a", self.root / "processed.zip")
        with zipfile.ZipFile(exported) as archive:
            self.assertFalse(any("job" in name for name in archive.namelist()))
            for name in ("manifest.json", "index.html", "summary.md"):
                data = archive.read(name).decode("utf-8")
                self.assertNotIn("task-123", data)
                self.assertNotIn("Abcdef1234567890", data)
                self.assertNotIn("offline-secret", data)

    def test_uncertain_upload_never_automatically_repeats(self):
        with mock.patch.object(controller, "load_credentials", return_value=self.dummy), \
                mock.patch.object(xfyun, "submit", side_effect=xfyun.UploadUncertainError()) as uploaded:
            with self.assertRaises(xfyun.UploadUncertainError):
                self.processor.upload("recording-a")
            restored = Project.load(self.project.root)
            controller.Processor(restored).recover_jobs()
            self.assertEqual(next(iter(restored.jobs.values()))["status"], "interrupted")
            self.assertEqual(uploaded.call_count, 1)

    def test_intent_save_failure_does_not_upload_or_leave_in_memory_uploading(self):
        with mock.patch.object(controller, "load_credentials", return_value=self.dummy), \
                mock.patch.object(self.project, "save", side_effect=OSError("disk-full")), \
                mock.patch.object(xfyun, "submit") as uploaded:
            with self.assertRaises(OSError):
                self.processor.upload("recording-a")
            uploaded.assert_not_called()
        self.assertFalse(self.project.jobs)

    def test_query_rate_limit_and_manual_after_auto_limit(self):
        self.project.jobs["job-test"] = {"type": "transcription", "id": "job-test", "recordingId": "recording-a",
            "status": "pending", "orderId": "task-123", "signatureRandom": "Abcdef1234567890",
            "queryCount": 100, "lastQueryAt": 0, "source": "original", "estimatedMs": 15000,
            "createdAt": "2026-10-19T02:00:00Z"}
        self.project.save()
        with mock.patch.object(controller, "load_credentials", return_value=self.dummy), \
                mock.patch.object(xfyun, "query", return_value=xfyun.QueryResult("pending", [], "处理中")) as queried:
            self.processor.query("job-test")
            queried.assert_not_called()
            self.processor.query("job-test", manual=True)
            self.assertEqual(queried.call_count, 1)
            with self.assertRaises(ValueError):
                self.processor.query("job-test", manual=True)
            self.assertEqual(queried.call_count, 1)

    def test_real_enhance_and_crop_save_reload_originals_and_timing_unchanged(self):
        paths = [row["file"] for name in ("recordings", "slides") for row in self.project.manifest[name]]
        before = {path: hashlib.sha256(self.project.media_path(path).read_bytes()).hexdigest() for path in paths}
        timing = copy.deepcopy(self.project.manifest["recordings"][0]["segments"])
        metadata = self.processor.enhance("recording-a", cancel=threading.Event())
        self.assertEqual(metadata["frames"], 16000)
        crop = self.processor.apply_crop("slide-中文", [.05, .05, .95, .05, .95, .95, .05, .95])
        self.assertEqual(crop["baseRotation"], 90)
        restored = Project.load(self.project.root)
        for path, digest in before.items():
            self.assertEqual(hashlib.sha256(restored.media_path(path).read_bytes()).hexdigest(), digest)
        self.assertEqual(restored.manifest["recordings"][0]["segments"], timing)
        self.assertEqual(restored.manifest["slides"][0]["audioOffsetMs"], 250)
        self.assertEqual(restored.manifest["recordings"][0]["enhancement"]["frames"], 16000)
        self.assertEqual(restored.manifest["slides"][0]["pptCrop"]["baseRotation"], 90)
        controller.Processor(restored).restore_crop("slide-中文")
        self.assertNotIn("pptCrop", Project.load(restored.root).manifest["slides"][0])

    def test_derivative_and_metadata_roll_back_if_project_save_fails(self):
        target = self.project.root / "media" / "test-derivative.bin"
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(b"previous")
        pending = target.with_suffix(".pending")
        pending.write_bytes(b"replacement")
        before = copy.deepcopy(self.project.manifest)
        with mock.patch.object(self.project, "save", side_effect=OSError("disk-full")):
            with self.assertRaises(OSError):
                self.processor._install(pending, target, lambda: self.project.manifest.update(testMutation=True))
        self.assertEqual(target.read_bytes(), b"previous")
        self.assertEqual(self.project.manifest, before)
        self.assertFalse(pending.exists())
        self.assertFalse(list(target.parent.glob("*.previous")))


if __name__ == "__main__":
    unittest.main()
