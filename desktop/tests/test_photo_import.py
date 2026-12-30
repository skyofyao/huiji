import copy
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import zipfile
import json

from PIL import Image

from huiji.archive import Project, validate_manifest
from huiji.controller import Processor
from huiji.photo_import import new_report, inspect_photo, add_photos, capture_label, photo_sort_key
from huiji.media import ProcessingCancelled


class PhotoImportTests(unittest.TestCase):
    def setUp(self):
        base = Path(__file__).resolve().parents[1] / "build-tmp"
        base.mkdir(exist_ok=True)
        self.tmp = tempfile.TemporaryDirectory(dir=base)
        self.root = Path(self.tmp.name)
        self.project, self.tid = new_report(self.root / "work", "散装PPT测试", "讲者")

    def tearDown(self):
        self.tmp.cleanup()

    def photo(self, name, date=None, offset=None):
        path = self.root / name
        image = Image.new("RGB", (800, 600), "#c6d9ed")
        exif = Image.Exif()
        if date:
            inner = {36867: date, 37521: "123"}
            if offset is not None:
                inner[36881] = offset
            exif[34665] = inner
        image.save(path, "JPEG", exif=exif)
        image.close()
        return path

    def test_nested_exif_offset_local_unknown_and_no_mtime_guess(self):
        aware = inspect_photo(self.photo("带时区.jpg", "2026:10:17 09:03:04", "+08:00"))
        self.assertEqual(aware["capturedAt"], "2026-10-17T09:03:04.123+08:00")
        local = inspect_photo(self.photo("不带时区.jpg", "2026:10:17 10:03:04"))
        self.assertIsNone(local["capturedAt"])
        self.assertIn("时区未记录", capture_label(local))
        unknown = inspect_photo(self.photo("无时间.jpg"))
        self.assertIsNone(unknown["capturedAt"])
        self.assertEqual(capture_label(unknown), "未记录拍摄时间")
        self.assertEqual(sorted([unknown, local, aware], key=photo_sort_key), [aware, local, unknown])
        invalid = inspect_photo(self.photo("坏日期.jpg", "2026:13:50 09:03:04"))
        self.assertIsNone(invalid["capturedAt"])
        self.assertEqual(capture_label(invalid), "未记录拍摄时间")

    def test_photo_only_roundtrip_preserves_bytes_timing_and_no_audio_inference(self):
        path = self.photo("原照.jpg", "2026:10:17 09:03:04", "+08:00")
        before = path.read_bytes()
        result = add_photos(self.project, self.tid, [inspect_photo(path)])
        self.assertEqual(result["added"], 1)
        p = Project.load(self.project.root)
        slide = p.manifest["slides"][0]
        self.assertIsNone(slide["recordingId"])
        self.assertIsNone(slide["audioOffsetMs"])
        self.assertEqual(p.media_path(slide).read_bytes(), before)
        Processor(p).apply_crop(slide["id"], [.05, .05, .95, .05, .95, .95, .05, .95])
        output = p.export_report(self.tid, self.root / "export.zip")
        reread = Project.import_zip(output, self.root / "reread")
        self.assertEqual(reread.media_path(reread.manifest["slides"][0]).read_bytes(), before)
        self.assertFalse(reread.manifest["recordings"])
        self.assertEqual(path.read_bytes(), before)
        validate_manifest(reread.manifest)

    def test_same_bytes_skipped_per_report_but_allowed_in_another_report(self):
        row = inspect_photo(self.photo("重复.jpg"))
        self.assertEqual(add_photos(self.project, self.tid, [row, row])["skipped"], 1)
        self.assertEqual(add_photos(self.project, self.tid, [row])["added"], 0)
        p, tid2 = new_report(self.root, "第二报告", project=self.project)
        self.assertEqual(add_photos(p, tid2, [row])["added"], 1)
        self.assertEqual(len(p.manifest["slides"]), 2)
        self.assertNotEqual(*[r["file"] for r in p.manifest["slides"]])

    def test_failed_save_and_cancellation_leave_project_unchanged(self):
        row = inspect_photo(self.photo("rollback.jpg"))
        before = copy.deepcopy(self.project.manifest)
        persisted = (self.project.root / "project.json").read_bytes()
        with patch.object(self.project, "save", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                add_photos(self.project, self.tid, [row])
        self.assertEqual(before, self.project.manifest)
        self.assertFalse(self.project.original_hashes)
        self.assertFalse(list(self.project.root.glob("media/slides/*")))
        self.assertEqual(persisted, (self.project.root / "project.json").read_bytes())
        event = threading.Event()
        with self.assertRaises(ProcessingCancelled):
            add_photos(self.project, self.tid, [row], cancel=event, progress=lambda x: event.set())
        self.assertEqual(before, self.project.manifest)

    def test_corrupt_file_and_invalid_new_report_fail_without_litter(self):
        bad = self.root / "bad.jpg"
        bad.write_text("not an image")
        with self.assertRaises(Exception):
            inspect_photo(bad)
        with self.assertRaises(Exception):
            new_report(self.root / "bad-work", "日期错", meeting_date="2026-90-99")
        self.assertFalse(list((self.root / "bad-work").iterdir()))
        with patch.object(self.project, "save", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                new_report(self.root, "失败报告", project=self.project)
        self.assertEqual(len(self.project.manifest["talks"]), 1)

    def test_clipboard_png_and_other_supported_formats_without_exif(self):
        rows = []
        for kind in ("PNG", "WEBP", "BMP", "GIF"):
            path = self.root / (kind + ".image")
            image = Image.new("RGB", (32, 25), "#d2b3a7")
            image.save(path, kind)
            image.close()
            row = inspect_photo(path)
            self.assertEqual(capture_label(row), "未记录拍摄时间")
            rows.append(row)
        self.assertEqual(add_photos(self.project, self.tid, rows)["added"], 4)
        Project.load(self.project.root)


if __name__ == "__main__":
    unittest.main()
