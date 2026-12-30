"""Whole-file, seekable WAV playback through the Windows multimedia service.

The player reads existing files without slicing, rewriting, or copying audio.
Create and use it on one thread (normally Tk's main thread). A dedicated native
worker feeds PCM output independently of the UI; progress queries only observe
playback. The small command backend is injectable so state/error behavior is testable
without an audio device.  No third-party playback library is required.
"""
from __future__ import annotations

import ctypes
import math
import os
from pathlib import Path
import queue
import re
import threading
import uuid
import wave


class PlaybackError(RuntimeError):
    """A safe, user-facing failure without command text or file contents."""


class _WaveFormat(ctypes.Structure):
    _pack_ = 1
    _fields_ = [("tag", ctypes.c_ushort), ("channels", ctypes.c_ushort),
                ("rate", ctypes.c_uint), ("bytes_per_second", ctypes.c_uint),
                ("align", ctypes.c_ushort), ("bits", ctypes.c_ushort),
                ("extra", ctypes.c_ushort)]


class _WaveHeader(ctypes.Structure):
    _fields_ = [("data", ctypes.c_void_p), ("length", ctypes.c_uint),
                ("recorded", ctypes.c_uint), ("user", ctypes.c_size_t),
                ("flags", ctypes.c_uint), ("loops", ctypes.c_uint),
                ("next", ctypes.c_void_p), ("reserved", ctypes.c_size_t)]


class _TimeValue(ctypes.Union):
    _fields_ = [("samples", ctypes.c_uint), ("bytes", ctypes.c_uint),
                ("milliseconds", ctypes.c_uint), ("reserved", ctypes.c_ubyte * 8)]


class _WaveTime(ctypes.Structure):
    _fields_ = [("kind", ctypes.c_uint), ("value", _TimeValue)]


class _WaveDevice:
    """Read-only WAV stream and a bounded native PCM output queue."""
    def __init__(self, backend, path):
        self.backend = backend
        try:
            self.reader = wave.open(path, "rb")
        except (OSError, EOFError, wave.Error) as exc:
            raise PlaybackError("无法读取 WAV 录音，请确认文件完整且采用 PCM 格式。") from exc
        self.handle = ctypes.c_void_p()
        self.buffers = []
        self.origin = self.position = 0
        self.mode = "stopped"
        self.eof = False
        try:
            self.rate = self.reader.getframerate()
            self.channels = self.reader.getnchannels()
            self.width = self.reader.getsampwidth()
            self.frames = self.reader.getnframes()
            if (self.reader.getcomptype() != "NONE" or not 1 <= self.channels <= 8
                    or self.width not in (1, 2, 3, 4) or not 8000 <= self.rate <= 192000
                    or self.frames <= 0):
                raise PlaybackError("内置回放需要完整的 PCM WAV 录音。")
            self.duration = self.frames * 1000 // self.rate
            self.align = self.channels * self.width
            self.chunk_frames = max(1, self.rate // 4)
        except Exception:
            self.reader.close()
            raise

    def _call(self, name, *args):
        code = getattr(self.backend.library, name)(*args)
        if code:
            raise PlaybackError(f"音频回放失败（Windows 音频错误 {int(code)}）。")

    def _open_output(self):
        if not self.handle.value:
            format_ = _WaveFormat(1, self.channels, self.rate, self.rate * self.align,
                                  self.align, self.width * 8, 0)
            self._call("waveOutOpen", ctypes.byref(self.handle), 0xFFFFFFFF,
                       ctypes.byref(format_), 0, 0, 0)

    def _collect(self):
        for data, header in list(self.buffers):
            if header.flags & 1:  # WHDR_DONE
                self._call("waveOutUnprepareHeader", self.handle, ctypes.byref(header), ctypes.sizeof(header))
                self.buffers.remove((data, header))

    def _fill(self):
        # At most one second of PCM is held. The native worker replenishes this
        # queue independently of UI timers, file dialogs, and image rendering.
        while self.mode == "playing" and not self.eof and len(self.buffers) < 4:
            data = self.reader.readframes(self.chunk_frames)
            if not data:
                self.eof = True
                break
            memory = ctypes.create_string_buffer(data)
            header = _WaveHeader(ctypes.cast(memory, ctypes.c_void_p), len(data), 0, 0, 0, 0, None, 0)
            self._call("waveOutPrepareHeader", self.handle, ctypes.byref(header), ctypes.sizeof(header))
            # Retain prepared memory even if write fails so close/reset can
            # always unprepare it before Python frees its storage.
            self.buffers.append((memory, header))
            self._call("waveOutWrite", self.handle, ctypes.byref(header), ctypes.sizeof(header))
            if self.reader.tell() >= self.frames:
                self.eof = True

    def update(self):
        if self.handle.value and self.mode in ("playing", "paused"):
            clock = _WaveTime(2, _TimeValue())  # TIME_SAMPLES
            self._call("waveOutGetPosition", self.handle, ctypes.byref(clock), ctypes.sizeof(clock))
            if clock.kind == 2:
                elapsed = clock.value.samples
            elif clock.kind == 4:  # A driver may return TIME_BYTES instead.
                elapsed = clock.value.bytes // self.align
            elif clock.kind == 1:
                elapsed = clock.value.milliseconds * self.rate // 1000
            else:
                raise PlaybackError("声音设备未提供可用的播放时间轴。")
            self.position = min(self.frames, self.origin + elapsed)
            self._collect()
            if self.mode == "playing":
                self._fill()
                if self.eof and not self.buffers:
                    self.position, self.mode = self.frames, "stopped"

    def _reset(self):
        if self.handle.value:
            self._call("waveOutReset", self.handle)
            while self.buffers:
                _data, header = self.buffers[0]
                self._call("waveOutUnprepareHeader", self.handle, ctypes.byref(header), ctypes.sizeof(header))
                self.buffers.pop(0)

    def seek(self, milliseconds):
        self._reset()
        frame = max(0, min(self.frames, int(milliseconds) * self.rate // 1000))
        self.reader.setpos(frame)
        self.origin = self.position = frame
        self.eof, self.mode = frame >= self.frames, "stopped"

    def play(self, milliseconds):
        self.seek(milliseconds)
        if self.position < self.frames:
            self._open_output()
            # waveOutReset resets a previously paused device as well.
            self._call("waveOutRestart", self.handle)
            self.mode = "playing"
            self._fill()

    def pause(self):
        self.update()
        if self.mode == "playing":
            self._call("waveOutPause", self.handle)
            self.mode = "paused"

    def close(self):
        self._reset()
        if self.handle.value:
            self._call("waveOutClose", self.handle)
            self.handle = ctypes.c_void_p()
        self.reader.close()


class _WaveOutBackend:
    """Use WinMM PCM buffers, avoiding MCI's legacy filename-length limit."""
    def __init__(self):
        if os.name != "nt":
            raise PlaybackError("音频回放需要 Windows，请在 Windows 电脑上运行工具。")
        try:
            # Resolve only the Windows system DLL; a frozen app's DLL search
            # directory must not replace the operating system audio service.
            self.library = ctypes.WinDLL("winmm", use_last_error=True, winmode=0x800)
            signatures = {
                "waveOutOpen": [ctypes.POINTER(ctypes.c_void_p), ctypes.c_uint,
                                ctypes.POINTER(_WaveFormat), ctypes.c_size_t, ctypes.c_size_t, ctypes.c_uint],
                "waveOutPrepareHeader": [ctypes.c_void_p, ctypes.POINTER(_WaveHeader), ctypes.c_uint],
                "waveOutUnprepareHeader": [ctypes.c_void_p, ctypes.POINTER(_WaveHeader), ctypes.c_uint],
                "waveOutWrite": [ctypes.c_void_p, ctypes.POINTER(_WaveHeader), ctypes.c_uint],
                "waveOutGetPosition": [ctypes.c_void_p, ctypes.POINTER(_WaveTime), ctypes.c_uint],
                "waveOutPause": [ctypes.c_void_p], "waveOutRestart": [ctypes.c_void_p],
                "waveOutReset": [ctypes.c_void_p], "waveOutClose": [ctypes.c_void_p],
            }
            for name, arguments in signatures.items():
                function = getattr(self.library, name)
                function.argtypes, function.restype = arguments, ctypes.c_uint
            self.devices = {}
            self.errors = {}
            self._lifecycle = threading.Lock()
            self._worker = None
            self._requests = None
            self._response_timeout = 5
        except (AttributeError, OSError) as exc:
            raise PlaybackError("无法初始化 Windows 音频回放服务。") from exc

    def send(self, command: str, operation: str) -> str:
        request = {"command": command, "operation": operation, "event": threading.Event()}
        # The worker alone owns every reader, header, handle, and native call.
        # A lifecycle lock makes queueing atomic with its idle shutdown. No
        # shared device state is read or mutated by the GUI thread.
        with self._lifecycle:
            if self._worker is None:
                self._requests = queue.Queue()
                self._worker = threading.Thread(target=self._run, args=(self._requests,),
                                                name="huiji-wave-output", daemon=True)
                self._requests.put(request)
                self._worker.start()
            else:
                self._requests.put(request)
        if not request["event"].wait(self._response_timeout):
            with self._lifecycle:
                # Completion and timeout are committed under the same lock so
                # a caller never loses ownership of a late native Open.
                if not request["event"].is_set():
                    request["cancelled"] = True
                    raise PlaybackError("声音设备响应超时，请检查电脑的声音输出设备。")
        if "error" in request:
            raise request["error"]
        return request.get("result", "")

    def _run(self, requests):
        while True:
            request = None
            try:
                request = requests.get(timeout=0.02)
            except queue.Empty:
                pass
            if request is not None:
                try:
                    if not request.get("cancelled"):
                        request["result"] = self._dispatch(request["command"], request["operation"])
                except PlaybackError as exc:
                    request["error"] = exc
                except Exception:
                    request["error"] = PlaybackError("音频回放失败，请检查录音和声音输出设备。")
            for alias, device in list(self.devices.items()):
                if alias not in self.errors:
                    try:
                        device.update()
                    except Exception as exc:
                        self.errors[alias] = (exc if isinstance(exc, PlaybackError) else
                                              PlaybackError("音频回放中断，请检查声音输出设备。"))
                        device.mode = "stopped"
                        try:
                            device._reset()
                        except Exception:
                            pass
            # Native calls already in progress cannot be interrupted safely.
            # If the UI timed out, release a late-opened device and stop any
            # late playback before acknowledging the abandoned request.
            cancelled = False
            with self._lifecycle:
                if request is not None:
                    cancelled = request.get("cancelled", False)
                if not cancelled:
                    should_exit = not self.devices and requests.empty()
                    if should_exit:
                        self._worker, self._requests = None, None
                    if request is not None:
                        request["event"].set()
            if cancelled:
                self._cancel_request(request)
                with self._lifecycle:
                    should_exit = not self.devices and requests.empty()
                    if should_exit:
                        self._worker, self._requests = None, None
                    request["event"].set()
            if should_exit:
                return

    def _cancel_request(self, request):
        command = request["command"]
        words = command.split()
        action = words[0]
        alias = words[-1] if action == "open" else words[1]
        device = self.devices.get(alias)
        if device is None:
            return
        try:
            if action == "open":
                device.close()
                del self.devices[alias]
                self.errors.pop(alias, None)
            elif action != "close":
                device.seek(device.position * 1000 // device.rate)
        except Exception:
            self.errors[alias] = PlaybackError("上次音频操作已超时，请关闭录音后重试。")
            device.mode = "stopped"

    def _dispatch(self, command: str, operation: str) -> str:
        if command.startswith("open "):
            matched = re.fullmatch(r'open "([^"]+)" type waveaudio alias (huiji_[a-f0-9]+)', command)
            if not matched:
                raise PlaybackError("录音文件名无效。")
            path, alias = matched.groups()
            self.devices[alias] = _WaveDevice(self, path)
            return ""
        words = command.split()
        action, alias = words[:2]
        if action == "close" and alias not in self.devices:
            return ""  # A previously timed-out Close may already have finished.
        device = self.devices[alias]
        if alias in self.errors and action != "close":
            raise self.errors[alias]
        if action == "close":
            device.close()
            del self.devices[alias]
            self.errors.pop(alias, None)
        elif action == "status":
            device.update()
            if words[2] == "length":
                return str(device.duration)
            if words[2] == "position":
                return str(device.position * 1000 // device.rate)
            if words[2] == "mode":
                return device.mode
        elif action == "play":
            device.play(int(words[3]))
        elif action == "seek":
            device.seek(0 if words[3] == "start" else int(words[3]))
        elif action == "pause":
            device.pause()
        elif action == "stop":
            device.update()
            device.seek(device.position * 1000 // device.rate)
        elif action != "set":
            raise PlaybackError("无法执行音频回放操作。")
        return ""


class AudioPlayer:
    """Seekable WAV player, owning at most one Windows PCM output device.

    ``seek`` preserves whether audio was playing.  ``stop`` returns to zero.
    ``open(path, preserve_position=True)`` keeps the previous position and play/
    pause state when switching original/enhanced versions of the same timeline.
    Reopening the same path is a no-op, so callers can safely prepare before
    each Play action.  Positions and durations are integer milliseconds.
    """

    def __init__(self, *, backend=None):
        self._owner = threading.get_ident()
        self._backend = backend  # Load WinMM only when first opening a file.
        self._alias: str | None = None
        self._path: Path | None = None
        self._duration = 0

    def _thread(self):
        if threading.get_ident() != self._owner:
            raise PlaybackError("音频回放必须在界面线程中控制。")

    def _send(self, command, operation):
        if self._backend is None:
            self._backend = _WaveOutBackend()
        try:
            return self._backend.send(command, operation)
        except PlaybackError:
            raise
        except Exception as exc:
            raise PlaybackError(f"{operation}失败，请检查音频文件和电脑的声音输出设备。") from exc

    def _require(self):
        self._thread()
        if self._alias is None:
            raise PlaybackError("请先选择一段录音。")
        return self._alias

    @staticmethod
    def _checked_path(path):
        try:
            raw = os.fspath(path)
            if not isinstance(raw, str) or any(ord(c) < 32 or c == '"' for c in raw):
                raise ValueError("unsafe path")
            checked = Path(raw).resolve(strict=True)
            if not checked.is_file():
                raise ValueError("not a regular file")
            if checked.suffix.lower() != ".wav":
                raise PlaybackError("内置回放支持 WAV 录音，请选择 APP 导出的 WAV 文件。")
            return checked
        except PlaybackError:
            raise
        except (OSError, TypeError, ValueError) as exc:
            raise PlaybackError("无法打开录音，请确认本地 WAV 文件仍然存在且文件名有效。") from exc

    @staticmethod
    def _milliseconds(value, maximum):
        # Reject NaN/inf instead of emitting an invalid native command.  Float
        # values from ttk.Scale are intentionally accepted and rounded.
        try:
            if isinstance(value, bool):
                raise ValueError("boolean time")
            numeric = float(value)
            if not math.isfinite(numeric):
                raise ValueError("non-finite time")
            return max(0, min(int(round(numeric)), maximum))
        except (TypeError, ValueError, OverflowError) as exc:
            raise PlaybackError("播放位置无效。") from exc

    def open(self, path, *, preserve_position=False):
        self._thread()
        checked = self._checked_path(path)
        if self._path == checked and self._alias is not None:
            return
        previous_position = self.position_ms if preserve_position else 0
        was_playing = self.is_playing if preserve_position else False
        new_alias = "huiji_" + uuid.uuid4().hex
        opened = False
        try:
            self._send(f'open "{checked}" type waveaudio alias {new_alias}', "打开录音")
            opened = True
            self._send(f"set {new_alias} time format milliseconds", "设置播放时间轴")
            raw_duration = self._send(f"status {new_alias} length", "读取录音时长")
            try:
                duration = int(raw_duration)
                if duration <= 0:
                    raise ValueError("empty audio")
            except (TypeError, ValueError) as exc:
                raise PlaybackError("录音时长无效或录音为空。") from exc
            # Validate the new file first.  Opening a bad replacement does not
            # destroy a working previous player.
            self.close()
            self._alias, self._path, self._duration = new_alias, checked, duration
            opened = False  # Ownership has moved to this player.
            if preserve_position:
                self.seek(previous_position)
                if was_playing and self.position_ms < self.duration_ms:
                    self.play()
        finally:
            if opened:
                try:
                    self._send(f"close {new_alias}", "关闭录音")
                except PlaybackError:
                    pass

    @property
    def path(self):
        self._thread()
        return self._path

    @property
    def duration_ms(self):
        self._thread()
        return self._duration

    @property
    def position_ms(self):
        self._thread()
        if self._alias is None:
            return 0
        value = self._send(f"status {self._alias} position", "读取播放进度")
        try:
            return self._milliseconds(int(value), self._duration)
        except (TypeError, ValueError) as exc:
            raise PlaybackError("Windows 音频服务返回了无效的播放位置。") from exc

    @property
    def is_playing(self):
        self._thread()
        if self._alias is None:
            return False
        return self._send(f"status {self._alias} mode", "读取播放状态").lower() == "playing"

    def play(self, start_ms=None):
        alias = self._require()
        position = self.position_ms if start_ms is None else self._milliseconds(start_ms, self._duration)
        # Play after reaching the end restarts, while explicitly selecting the
        # end of a progress bar positions there without issuing an empty Play.
        if position >= self._duration:
            if start_ms is None:
                position = 0
            else:
                self.seek(position)
                return
        self._send(f"play {alias} from {position}", "播放录音")

    def pause(self):
        alias = self._require()
        if self.is_playing:
            self._send(f"pause {alias}", "暂停录音")

    def seek(self, milliseconds):
        alias = self._require()
        position = self._milliseconds(milliseconds, self._duration)
        was_playing = self.is_playing
        self._send(f"seek {alias} to {position}", "定位播放进度")
        if was_playing and position < self._duration:
            self._send(f"play {alias} from {position}", "继续播放录音")

    def stop(self):
        self._thread()
        if self._alias is not None:
            self._send(f"stop {self._alias}", "停止录音")
            self._send(f"seek {self._alias} to start", "复位播放进度")

    def close(self):
        self._thread()
        if self._alias is not None:
            alias = self._alias
            # Clear only after a successful close so callers can retry an
            # exceptional native failure rather than silently leaking a device.
            self._send(f"close {alias}", "关闭录音")
            self._alias, self._path, self._duration = None, None, 0

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()
