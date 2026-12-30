"""Regression tests use real PCM WAV and perspective-distorted JPEG/PNG media."""
from __future__ import annotations

import hashlib
import math
import os
from pathlib import Path
import struct
import tempfile
import threading
import unittest
import wave

import numpy as np
from PIL import Image, ImageDraw

from huiji.media import (
    MediaError, ProcessingCancelled, crop_image, crop_page, detect_page,
    enhance_audio, read_upright, valid_points,
)


def scratch():
    # Keep generated fixtures under this project rather than the system temporary directory.
    root = Path(__file__).resolve().parents[1] / "build-tmp"
    root.mkdir(exist_ok=True)
    return tempfile.TemporaryDirectory(prefix="media-test-", dir=root)


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def wav(path, samples, rate=16000):
    with wave.open(str(path), "wb") as target:
        target.setnchannels(1)
        target.setsampwidth(2)
        target.setframerate(rate)
        target.writeframes(np.rint(np.clip(samples, -1, 1) * 32767).astype("<i2").tobytes())


def samples(path):
    with wave.open(str(path), "rb") as source:
        result = (source.getnframes(), source.getframerate(), source.getnchannels(), source.getsampwidth())
        return np.frombuffer(source.readframes(source.getnframes()), dtype="<i2").astype(np.float64) / 32768, result


class AudioTest(unittest.TestCase):
    def setUp(self):
        self.temp = scratch()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_real_noisy_wav_preserves_clock_and_original_and_reduces_rumble(self):
        source, output = self.root / "recording.wav", self.root / "enhanced.wav"
        t = np.arange(16000 * 5 + 113) / 16000
        rng = np.random.default_rng(12)
        signal = .10 * np.sin(2 * math.pi * 1000 * t) + .10 * np.sin(2 * math.pi * 35 * t)
        signal += .009 * rng.normal(size=len(t))
        wav(source, signal)
        before = digest(source)
        progress = []
        result = enhance_audio(source, output, progress.append)
        raw, original_format = samples(source)
        clean, clean_format = samples(output)
        self.assertEqual(original_format, clean_format)
        self.assertEqual(result["frames"], len(signal))
        self.assertEqual(result["durationMs"], len(signal) * 1000 // 16000)
        self.assertEqual(before, digest(source))
        self.assertEqual(source.stat().st_size, output.stat().st_size)
        self.assertEqual(progress[-1], 1.0)
        self.assertTrue(all(0 <= value <= 1 for value in progress))
        self.assertTrue(all(a <= b for a, b in zip(progress, progress[1:])))
        self.assertLessEqual(float(abs(clean).max()), .951)
        # The known 35 Hz interference is attenuated relative to the 1 kHz voice band.
        def ratio(data):
            data = data[16000:64000]
            time = np.arange(len(data)) / 16000
            voice = abs(np.dot(data, np.exp(-2j * np.pi * 1000 * time)))
            hum = abs(np.dot(data, np.exp(-2j * np.pi * 35 * time)))
            return hum / voice
        self.assertLess(ratio(clean), ratio(raw) * .25)
        self.assertGreater(float(np.std(clean)), .025)

    def test_tiny_empty_silent_and_non_hop_lengths(self):
        for length in (0, 1, 17, 255, 256, 257, 513, 16003):
            with self.subTest(length=length):
                source, output = self.root / f"{length}.wav", self.root / f"{length}-out.wav"
                wav(source, np.zeros(length))
                result = enhance_audio(source, output)
                clean, format_ = samples(output)
                self.assertEqual(format_[0], length)
                self.assertEqual(result["frames"], length)
                self.assertTrue((clean == 0).all())
                self.assertIn("接近静音", result["warning"])

    def test_peak_and_last_frame_are_kept(self):
        signal = np.ones(16000 + 59) * 0.35
        signal[:30] = -0.98
        signal[-1] = .98
        source, output = self.root / "peaks.wav", self.root / "peaks-out.wav"
        wav(source, signal)
        enhance_audio(source, output)
        clean, _ = samples(output)
        self.assertLessEqual(max(abs(clean)), .951)
        self.assertGreater(abs(clean[-1]), .1)

    def test_no_overwrite_and_failure_cleanup(self):
        source, output = self.root / "input.wav", self.root / "output.wav"
        wav(source, np.ones(1600) * .1)
        before = digest(source)
        with self.assertRaises(MediaError):
            enhance_audio(source, source)
        output.write_bytes(b"existing result")
        with self.assertRaises(FileExistsError):
            enhance_audio(source, output)
        self.assertEqual(output.read_bytes(), b"existing result")
        output.unlink()
        cancel = threading.Event()
        def progress(_):
            cancel.set()
        with self.assertRaises(ProcessingCancelled):
            enhance_audio(source, output, progress, cancel)
        self.assertFalse(output.exists())
        self.assertEqual(digest(source), before)

    def test_reject_incomplete_and_wrong_sample_rate(self):
        output = self.root / "output.wav"
        source = self.root / "unsupported.wav"
        wav(source, np.zeros(800), rate=8000)
        with self.assertRaisesRegex(MediaError, "16 kHz"):
            enhance_audio(source, output)
        wav(source, np.ones(1600) * .1)
        source.write_bytes(source.read_bytes()[:-2])
        with self.assertRaisesRegex(MediaError, "长度"):
            enhance_audio(source, output)
        self.assertFalse(output.exists())

    def test_source_change_is_detected(self):
        source, output = self.root / "changing.wav", self.root / "out.wav"
        wav(source, np.ones(1600) * .1)
        original_stat = source.stat()
        modified = False
        def mutate(_):
            nonlocal modified
            if not modified:
                modified = True
                with source.open("r+b") as stream:
                    stream.seek(44)
                    stream.write(struct.pack("<h", 120))
                # Make the fixture's stat change independent of filesystem
                # timestamp resolution or updates coalesced within one tick.
                os.utime(source, ns=(original_stat.st_atime_ns,
                                     original_stat.st_mtime_ns + 2_000_000_000))
                self.assertNotEqual(source.stat().st_mtime_ns, original_stat.st_mtime_ns)
        with self.assertRaisesRegex(MediaError, "变化"):
            enhance_audio(source, output, mutate)
        self.assertTrue(modified)
        self.assertFalse(output.exists())


class PptTest(unittest.TestCase):
    def setUp(self):
        self.temp = scratch()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def _slide(self, background=(25, 30, 35), points=None):
        image = Image.new("RGB", (1000, 700), background)
        points = points or [(190, 110), (840, 155), (800, 560), (130, 520)]
        draw = ImageDraw.Draw(image)
        draw.polygon(points, fill=(238, 240, 242))
        draw.text((290, 205), "CONFERENCE 2026", fill=(15, 25, 45))
        for i in range(5):
            draw.rectangle((290, 270 + i * 38, 610 + i * 10, 280 + i * 38), fill=(30, 40, 60))
        return image, np.array(points, dtype=np.float64) / [999, 699]

    def test_detect_real_perspective_slide_and_crop_pixels(self):
        image, expected = self._slide()
        source, target = self.root / "camera.jpg", self.root / "ppt.jpg"
        image.save(source, quality=94)
        before = digest(source)
        upright = read_upright(source, 0)
        detected = detect_page(upright)
        self.assertTrue(detected["detected"], detected)
        self.assertGreater(detected["confidence"], .6)
        self.assertTrue(valid_points(detected["points"]))
        actual = np.array(detected["points"]).reshape(4, 2)
        self.assertLess(float(abs(actual - expected).max()), .025)
        result = crop_page(source, target, 0, detected["points"])
        with Image.open(target) as cropped:
            self.assertEqual(cropped.size, (result["width"], result["height"]))
            self.assertGreater(cropped.width, cropped.height)
            self.assertGreater(cropped.getpixel((20, 20))[0], 190)
            self.assertGreater(cropped.getpixel((cropped.width - 20, cropped.height - 20))[0], 190)
            self.assertGreater(float(np.asarray(cropped)[20:-20, 20:-20].mean()), 160)
        self.assertEqual(before, digest(source))

    def test_dark_blurred_and_irregular_scenes_require_manual_selection(self):
        scenes = [Image.new("RGB", (500, 400), (62, 62, 62)),
                  Image.new("RGB", (500, 400), "white")]
        blob = Image.new("RGB", (500, 400), "black")
        ImageDraw.Draw(blob).ellipse((70, 40, 430, 360), fill="white")
        scenes.append(blob)
        for image in scenes:
            with self.subTest(image=image):
                detected = detect_page(image)
                self.assertFalse(detected["detected"])
                self.assertEqual(detected["confidence"], 0)
                self.assertTrue(valid_points(detected["points"]))

    def test_exif_then_clockwise_manual_rotation(self):
        image = Image.new("RGB", (160, 100), "white")
        draw = ImageDraw.Draw(image)
        draw.rectangle((0, 0, 55, 35), fill=(250, 0, 0))
        draw.rectangle((105, 65, 159, 99), fill=(0, 0, 250))
        for orientation in (1, 2, 3, 4, 5, 6, 7, 8):
            path = self.root / f"orientation-{orientation}.jpg"
            exif = Image.Exif()
            exif[274] = orientation
            image.save(path, quality=99, exif=exif)
            upright = read_upright(path, 0)
            reference = {
                1: image, 2: image.transpose(Image.Transpose.FLIP_LEFT_RIGHT),
                3: image.transpose(Image.Transpose.ROTATE_180), 4: image.transpose(Image.Transpose.FLIP_TOP_BOTTOM),
                5: image.transpose(Image.Transpose.TRANSPOSE), 6: image.transpose(Image.Transpose.ROTATE_270),
                7: image.transpose(Image.Transpose.TRANSVERSE), 8: image.transpose(Image.Transpose.ROTATE_90),
            }[orientation]
            self.assertEqual(upright.size, reference.size)
            self.assertLess(float(np.abs(np.asarray(upright).astype(float) - np.asarray(reference)).mean()), 5)
            rotated = read_upright(path, 90)
            expected = reference.transpose(Image.Transpose.ROTATE_270)
            self.assertEqual(rotated.size, expected.size)
            self.assertLess(float(np.abs(np.asarray(rotated).astype(float) - np.asarray(expected)).mean()), 5)

    def test_transparent_image_white_and_bounded_preview(self):
        path = self.root / "transparent.png"
        image = Image.new("RGBA", (3000, 2000), (20, 100, 20, 0))
        image.save(path)
        upright = read_upright(path, 90, 500)
        self.assertEqual(max(upright.size), 500)
        self.assertEqual(upright.mode, "RGB")
        self.assertEqual(upright.getpixel((5, 5)), (255, 255, 255))

    def test_invalid_corners_no_overwrite_and_manual_crop(self):
        image, _ = self._slide()
        source, target = self.root / "photo.png", self.root / "corrected.jpg"
        image.save(source)
        bad = [[0, 0, 1, 1, 1, 0, 0, 1], [0, 0, 0, 0, 0, 0, 0, 0],
               [0, 0, 1, 0, 1, float("nan"), 0, 1], [-.1, 0, 1, 0, 1, 1, 0, 1]]
        for points in bad:
            self.assertFalse(valid_points(points))
            with self.assertRaises(MediaError):
                crop_page(source, target, 0, points)
            self.assertFalse(target.exists())
        full = [0, 0, 1, 0, 1, 1, 0, 1]
        with self.assertRaises(MediaError):
            crop_page(source, source, 0, full)
        target.write_bytes(b"previous crop")
        with self.assertRaises(FileExistsError):
            crop_page(source, target, 0, full)
        self.assertEqual(target.read_bytes(), b"previous crop")
        preview = crop_image(image.resize((500, 350)), full)
        self.assertEqual(preview.size, (499, 349))
        with self.assertRaises(MediaError):
            read_upright(source, 45)


if __name__ == "__main__":
    unittest.main()
