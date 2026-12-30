"""Seekable playback tests: deterministic backend plus silent real WinMM WAV."""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import re
import struct
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
import wave

from huiji.playback import AudioPlayer, PlaybackError


def scratch():
    root = Path(__file__).resolve().parents[1] / "build-tmp"
    root.mkdir(exist_ok=True)
    return tempfile.TemporaryDirectory(prefix="playback-test-", dir=root)


def silent_wav(path, milliseconds=4000):
    with wave.open(str(path), "wb") as target:
        target.setnchannels(1)
        target.setsampwidth(2)
        target.setframerate(16000)
        target.writeframes(b"\0\0" * (16000 * milliseconds // 1000))


class FakeMci:
    def __init__(self):
        self.commands = []
        self.devices = {}
        self.fail_prefix = None
        self.fail_once = True

    def send(self, command, operation):
        self.commands.append(command)
        if self.fail_prefix and command.startswith(self.fail_prefix):
            if self.fail_once:
                self.fail_prefix = None
            raise PlaybackError("模拟音频错误。")
        if command.startswith("open "):
            matched = re.fullmatch(r'open "([^"]+)" type waveaudio alias (huiji_[a-f0-9]+)', command)
            if not matched:
                raise AssertionError(f"unsafe/unexpected open: {command}")
            path, alias = matched.groups()
            with wave.open(path, "rb") as source:
                duration = source.getnframes() * 1000 // source.getframerate()
            self.devices[alias] = dict(path=path, position=0, duration=duration, mode="stopped")
            return ""
        words = command.split()
        action, alias = words[:2]
        device = self.devices[alias]
        if action == "close":
            del self.devices[alias]
        elif action == "set":
            assert words[2:] == ["time", "format", "milliseconds"]
        elif action == "status":
            return str(device[{"length": "duration", "position": "position", "mode": "mode"}[words[2]]])
        elif action == "play":
            assert words[2] == "from"
            device.update(position=int(words[3]), mode="playing")
        elif action == "seek":
            assert words[2] == "to"
            device.update(position=0 if words[3] == "start" else int(words[3]), mode="stopped")
        elif action == "pause":
            device["mode"] = "paused"
        elif action == "stop":
            device["mode"] = "stopped"
        else:
            raise AssertionError(command)
        return ""

    def advance(self, milliseconds):
        for device in self.devices.values():
            if device["mode"] == "playing":
                device["position"] = min(device["duration"], device["position"] + milliseconds)
                if device["position"] == device["duration"]:
                    device["mode"] = "stopped"


class PlaybackTest(unittest.TestCase):
    def setUp(self):
        self.temp = scratch()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.wav = self.root / "现场 会议；原声.wav"
        self.enhanced = self.root / "现场 会议；增强.wav"
        silent_wav(self.wav)
        silent_wav(self.enhanced)
        self.backend = FakeMci()
        self.player = AudioPlayer(backend=self.backend)
        self.addCleanup(self.player.close)

    def test_open_play_pause_seek_stop_close_whole_file(self):
        before = hashlib.sha256(self.wav.read_bytes()).hexdigest()
        self.assertEqual((self.player.position_ms, self.player.duration_ms, self.player.is_playing), (0, 0, False))
        self.player.open(self.wav)
        self.assertEqual(self.player.path, self.wav.resolve())
        self.assertEqual(self.player.duration_ms, 4000)
        self.player.play(500)
        self.assertTrue(self.player.is_playing)
        self.backend.advance(700)
        self.assertEqual(self.player.position_ms, 1200)
        self.player.pause()
        self.assertFalse(self.player.is_playing)
        self.player.seek(2000.4)
        self.assertEqual(self.player.position_ms, 2000)
        self.assertFalse(self.player.is_playing)
        self.player.play()
        self.assertTrue(self.player.is_playing)
        self.player.seek(3000)
        self.assertTrue(self.player.is_playing)
        self.assertEqual(self.player.position_ms, 3000)
        self.player.stop()
        self.assertFalse(self.player.is_playing)
        self.assertEqual(self.player.position_ms, 0)
        self.player.close()
        self.assertEqual(len(self.backend.devices), 0)
        self.assertIsNone(self.player.path)
        self.assertEqual(before, hashlib.sha256(self.wav.read_bytes()).hexdigest())
        self.assertEqual(sorted(p.name for p in self.root.iterdir()), sorted([self.wav.name, self.enhanced.name]))

    def test_switch_version_keeps_position_and_state(self):
        self.player.open(self.wav)
        self.player.play(1350)
        self.player.open(self.enhanced, preserve_position=True)
        self.assertEqual(self.player.position_ms, 1350)
        self.assertTrue(self.player.is_playing)
        self.assertEqual(len(self.backend.devices), 1)
        self.player.pause()
        self.player.open(self.wav, preserve_position=True)
        self.assertEqual(self.player.position_ms, 1350)
        self.assertFalse(self.player.is_playing)
        self.assertEqual(len(self.backend.devices), 1)
        commands_before = list(self.backend.commands)
        self.player.open(self.wav)
        self.assertEqual(commands_before, self.backend.commands)

    def test_new_file_resets_without_preservation_and_clamps_shorter(self):
        self.player.open(self.wav)
        self.player.play(3500)
        self.player.open(self.enhanced)
        self.assertEqual((self.player.position_ms, self.player.is_playing), (0, False))
        self.player.play(3500)
        shorter = self.root / "短录音.wav"
        silent_wav(shorter, 2000)
        self.player.open(shorter, preserve_position=True)
        self.assertEqual((self.player.position_ms, self.player.is_playing), (2000, False))

    def test_end_and_out_of_range_positions(self):
        self.player.open(self.wav)
        self.player.play(-100)
        self.assertEqual(self.player.position_ms, 0)
        self.player.seek(90000)
        self.assertEqual((self.player.position_ms, self.player.is_playing), (4000, False))
        self.player.play()
        self.assertEqual((self.player.position_ms, self.player.is_playing), (0, True))
        self.backend.advance(4000)
        self.assertEqual((self.player.position_ms, self.player.is_playing), (4000, False))
        self.player.play(4000)
        self.assertFalse(self.player.is_playing)
        self.player.seek(-3)
        self.assertEqual(self.player.position_ms, 0)

    def test_missing_unsafe_or_unsupported_input_never_reaches_native(self):
        invalid = [self.root / "missing.wav", self.root, 'C:\\private" close all.wav',
                   'C:\\bad\nplay.wav', b"bytes.wav", None]
        for path in invalid:
            with self.subTest(path=repr(path)), self.assertRaises(PlaybackError):
                self.player.open(path)
        other = self.root / "voice.mp3"
        other.write_bytes(b"not audio")
        with self.assertRaisesRegex(PlaybackError, "WAV"):
            self.player.open(other)
        self.assertEqual(self.backend.commands, [])

    def test_invalid_time_never_emits_native_numeric_command(self):
        self.player.open(self.wav)
        for value in [float("nan"), float("inf"), float("-inf"), None, True, "bad"]:
            count = len(self.backend.commands)
            with self.subTest(value=value), self.assertRaises(PlaybackError):
                self.player.seek(value)
            self.assertEqual(count, len(self.backend.commands))

    def test_replacement_open_failure_preserves_previous_device(self):
        self.player.open(self.wav)
        self.player.play(600)
        self.backend.fail_prefix = "set "
        with self.assertRaises(PlaybackError):
            self.player.open(self.enhanced, preserve_position=True)
        self.assertEqual(self.player.path, self.wav.resolve())
        self.assertEqual((self.player.position_ms, self.player.is_playing), (600, True))
        self.assertEqual(len(self.backend.devices), 1)

    def test_thread_ownership_and_unopened_controls(self):
        for call in [self.player.play, self.player.pause, lambda: self.player.seek(0)]:
            with self.assertRaisesRegex(PlaybackError, "先选择"):
                call()
        errors = []
        def other_thread():
            try:
                self.player.open(self.wav)
            except Exception as exc:
                errors.append(exc)
        worker = threading.Thread(target=other_thread)
        worker.start()
        worker.join(timeout=2)
        self.assertFalse(worker.is_alive())
        self.assertEqual(len(errors), 1)
        self.assertIsInstance(errors[0], PlaybackError)
        self.assertIn("界面线程", str(errors[0]))
        self.assertEqual(self.backend.commands, [])

    def test_native_error_does_not_echo_path_or_command(self):
        class BadBackend:
            def send(self, command, operation):
                raise OSError('sensitive C:\\private " path ' + command)
        player = AudioPlayer(backend=BadBackend())
        with self.assertRaises(PlaybackError) as caught:
            player.open(self.wav)
        self.assertNotIn(str(self.wav), str(caught.exception))
        self.assertNotIn("sensitive", str(caught.exception))
        self.assertNotIn("open ", str(caught.exception))


@unittest.skipUnless(os.name == "nt", "real WinMM is Windows-only")
class WindowsPlaybackTest(unittest.TestCase):
    def test_timed_out_open_reclaims_late_device_and_exits_worker(self):
        release, closed = threading.Event(), threading.Event()
        class SlowDevice:
            def __init__(self, *_):
                self.mode = "stopped"
                release.wait(2)
            def update(self):
                pass
            def close(self):
                closed.set()
        from huiji.playback import _WaveOutBackend
        backend = _WaveOutBackend()
        backend._response_timeout = 0.03
        alias = "huiji_" + "0" * 32
        with patch("huiji.playback._WaveDevice", SlowDevice):
            with self.assertRaisesRegex(PlaybackError, "超时"):
                backend.send(f'open "test.wav" type waveaudio alias {alias}', "打开录音")
            release.set()
            self.assertTrue(closed.wait(1))
            deadline = time.monotonic() + 1
            while backend._worker is not None and time.monotonic() < deadline:
                time.sleep(0.01)
        self.assertEqual(backend.devices, {})
        self.assertIsNone(backend._worker)

    def test_timed_out_play_does_not_start_audio_later(self):
        release, stopped = threading.Event(), threading.Event()
        class SlowDevice:
            def __init__(self, *_):
                self.mode, self.position, self.rate = "stopped", 0, 16000
            def update(self):
                pass
            def play(self, _position):
                release.wait(2)
                self.mode = "playing"
            def seek(self, _position):
                self.mode = "stopped"
                stopped.set()
            def close(self):
                pass
        from huiji.playback import _WaveOutBackend
        backend = _WaveOutBackend()
        backend._response_timeout = 0.03
        alias = "huiji_" + "0" * 32
        with patch("huiji.playback._WaveDevice", SlowDevice):
            backend.send(f'open "test.wav" type waveaudio alias {alias}', "打开录音")
            with self.assertRaisesRegex(PlaybackError, "超时"):
                backend.send(f"play {alias} from 0", "播放录音")
            release.set()
            self.assertTrue(stopped.wait(1))
            self.assertEqual(backend.send(f"status {alias} mode", "读取播放状态"), "stopped")
            backend.send(f"close {alias}", "关闭录音")
        self.assertIsNone(backend._worker)

    @unittest.skipUnless(os.environ.get("HUIJI_TEST_AUDIO") == "1", "set HUIJI_TEST_AUDIO=1 for a silent native output test")
    def test_autonomous_output_without_progress_polls_and_bounded_29min_stream(self):
        with scratch() as directory:
            source = Path(directory) / "29 分钟静音.wav"
            frames = 16000 * 29 * 60
            size = frames * 2
            # A sparse fixture has the same canonical WAV layout as an actual
            # 29-minute report without spending time generating megabytes.
            with source.open("wb") as target:
                target.write(struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF", size + 36,
                                         b"WAVE", b"fmt ", 16, 1, 1, 16000,
                                         32000, 2, 16, b"data", size))
                target.seek(44 + size - 1)
                target.write(b"\0")
            backend = None
            with AudioPlayer() as player:
                player.open(source)
                self.assertEqual(player.duration_ms, 29 * 60 * 1000)
                player.play(0)
                # No status/position calls: the native thread must replenish
                # past the initial one-second queue independently of the GUI.
                time.sleep(1.4)
                self.assertGreaterEqual(player.position_ms, 1250)
                player.pause()
                frozen = player.position_ms
                time.sleep(0.075)
                self.assertAlmostEqual(player.position_ms, frozen, delta=20)
                device = next(iter(player._backend.devices.values()))
                self.assertLessEqual(len(device.buffers), 4)
                self.assertLessEqual(sum(len(data) for data, _header in device.buffers), 32004)
                for start in [5000, 25000, 700000, 20000, 1000]:
                    player.play(start)
                    player.seek(start + 500)
                    self.assertTrue(player.is_playing)
                    self.assertLessEqual(len(device.buffers), 4)
                player.play(player.duration_ms - 150)
                time.sleep(0.35)  # Natural completion must also need no polling.
                self.assertFalse(player.is_playing)
                self.assertEqual(player.position_ms, player.duration_ms)
                backend = player._backend
            self.assertEqual(backend.devices, {})
            self.assertIsNone(backend._worker)
            source.unlink()

    def test_background_output_error_surfaces_and_worker_exits_after_close(self):
        class BrokenDevice:
            def __init__(self, *_):
                self.duration, self.mode, self.position, self.rate = 4000, "stopped", 0, 16000
            def update(self):
                raise PlaybackError("合成后台输出错误。")
            def _reset(self):
                pass
            def close(self):
                pass
        from huiji.playback import _WaveOutBackend
        backend = _WaveOutBackend()
        alias = "huiji_" + "0" * 32
        with patch("huiji.playback._WaveDevice", BrokenDevice):
            backend.send(f'open "test.wav" type waveaudio alias {alias}', "打开录音")
            with self.assertRaisesRegex(PlaybackError, "合成后台"):
                backend.send(f"status {alias} mode", "读取播放状态")
            backend.send(f"close {alias}", "关闭录音")
        self.assertEqual(backend.devices, {})
        self.assertEqual(backend.errors, {})
        self.assertIsNone(backend._worker)

    @unittest.skipUnless(os.environ.get("HUIJI_TEST_AUDIO") == "1", "set HUIJI_TEST_AUDIO=1 for a silent native output test")
    def test_long_nested_chinese_path_streams_beyond_initial_buffers(self):
        """Old MCI waveaudio rejects this kind of deep project path with 304.

        waveOut receives PCM memory, so disabled 8.3 names and native filename
        parser limits cannot prevent playback of a valid project recording.
        """
        with scratch() as directory:
            nested = (Path(directory) / "run-a812c748df" / "projects" /
                      "示例会议 · 本机处理测试（保持原始路径）-2026-10-20" /
                      "media" / "recordings")
            nested.mkdir(parents=True)
            source = nested / ("71612d7265636f7264696e67" * 2 + ".wav")
            self.assertGreater(len(str(source.resolve())), 166)
            silent_wav(source, 2600)
            before = hashlib.sha256(source.read_bytes()).hexdigest()
            with AudioPlayer() as player:
                player.open(source)
                self.assertEqual(player.duration_ms, 2600)
                player.seek(1200)
                self.assertAlmostEqual(player.position_ms, 1200, delta=10)
                player.play(0)
                deadline = time.monotonic() + 4
                positions = []
                while player.is_playing and time.monotonic() < deadline:
                    positions.append(player.position_ms)
                    # Four queued 250-ms buffers must stay bounded while the
                    # dedicated output worker continuously replenishes them.
                    device = next(iter(player._backend.devices.values()))
                    self.assertLessEqual(len(device.buffers), 4)
                    time.sleep(0.075)
                self.assertFalse(player.is_playing)
                self.assertEqual(player.position_ms, 2600)
                self.assertTrue(any(1500 < n < 2500 for n in positions))
                self.assertEqual(sorted(positions), positions)
                player.play(2000)
                time.sleep(0.05)
                player.pause()
                player.seek(500)
                self.assertAlmostEqual(player.position_ms, 500, delta=10)
                self.assertFalse(player.is_playing)
            self.assertEqual(before, hashlib.sha256(source.read_bytes()).hexdigest())
            source.unlink()

    @unittest.skipUnless(os.environ.get("HUIJI_TEST_AUDIO") == "1", "set HUIJI_TEST_AUDIO=1 for a silent native output test")
    def test_silent_unicode_wav_seek_pause_switch_and_release(self):
        """An actual output device plays zeros: no user recording or sound."""
        with scratch() as directory:
            source = Path(directory) / "真实 WinMM 静音 原声.wav"
            enhanced = Path(directory) / "真实 WinMM 静音 增强.wav"
            silent_wav(source)
            silent_wav(enhanced)
            before = hashlib.sha256(source.read_bytes()).hexdigest()
            with AudioPlayer() as player:
                player.open(source)
                self.assertAlmostEqual(player.duration_ms, 4000, delta=10)
                player.play(600)
                time.sleep(0.20)
                self.assertTrue(player.is_playing)
                self.assertGreaterEqual(player.position_ms, 650)
                player.pause()
                paused = player.position_ms
                time.sleep(0.05)
                self.assertAlmostEqual(player.position_ms, paused, delta=20)
                player.seek(2000)
                self.assertAlmostEqual(player.position_ms, 2000, delta=10)
                self.assertFalse(player.is_playing)
                player.open(enhanced, preserve_position=True)
                self.assertAlmostEqual(player.position_ms, 2000, delta=10)
                self.assertFalse(player.is_playing)
                player.play()
                player.seek(2500)
                self.assertTrue(player.is_playing)
                self.assertAlmostEqual(player.position_ms, 2500, delta=100)
                player.stop()
                self.assertEqual(player.position_ms, 0)
            self.assertEqual(before, hashlib.sha256(source.read_bytes()).hexdigest())
            # Windows file deletion proves that the device has released its file.
            source.unlink()
            enhanced.unlink()


if __name__ == "__main__":
    unittest.main()
