"""Reusable seekable playback controls, kept outside resizable content panes."""
import tkinter as tk
from tkinter import ttk


def format_time(ms):
    seconds = max(0, int(ms or 0)) // 1000
    return f"{seconds//3600:02}:{seconds//60%60:02}:{seconds%60:02}"


class PlaybackBar(ttk.Frame):
    def __init__(self, parent, on_seek, on_toggle, on_stop):
        super().__init__(parent)
        self.on_seek = on_seek
        self.on_toggle = on_toggle
        self.on_stop = on_stop
        self.dragging = False
        self.updating = False
        self.duration = 0
        self.position = tk.DoubleVar(value=0)
        self.time_text = tk.StringVar(value="00:00:00 / 00:00:00")
        self.title_text = tk.StringVar(value="选择一段录音")
        top = ttk.Frame(self)
        top.pack(fill="x")
        self.toggle_button = ttk.Button(top, text="播放", command=on_toggle, width=6, style="Compact.TButton")
        self.toggle_button.pack(side="left")
        self.stop_button = ttk.Button(top, text="停止", command=on_stop, width=6, style="Compact.TButton")
        self.stop_button.pack(side="left", padx=6)
        ttk.Label(top, textvariable=self.time_text, font=("Microsoft YaHei UI", 9)).pack(side="right")
        self.title_label = ttk.Label(top, textvariable=self.title_text, style="Muted.TLabel", font=("Microsoft YaHei UI", 9))
        self.title_label.pack(side="left", fill="x", expand=True, padx=8)
        self.scale = ttk.Scale(self, from_=0, to=1, variable=self.position, command=self.changed)
        self.scale.pack(fill="x", pady=(6, 2))
        self.scale.bind("<ButtonPress-1>", self.press)
        self.scale.bind("<B1-Motion>", self.motion)
        self.scale.bind("<ButtonRelease-1>", self.release)
        for key, direction in (("Left", -1), ("Right", 1)):
            self.scale.bind("<" + key + ">", lambda e, d=direction: self.keyboard_seek(d * 5000))
        self.scale.bind("<Home>", lambda e: self.commit(0))
        self.scale.bind("<End>", lambda e: self.commit(self.duration))

    def changed(self, value=None):
        if not self.updating:
            self.time_text.set(f"{format_time(self.position.get())} / {format_time(self.duration)}")

    def _position_from_x(self, x):
        width = max(1, self.scale.winfo_width() - 16)
        return min(self.duration, max(0, (x - 8) / width * self.duration))

    def press(self, event):
        self.dragging = True
        self.position.set(self._position_from_x(event.x))
        self.changed()
        return "break"

    def motion(self, event):
        if self.dragging:
            self.position.set(self._position_from_x(event.x))
            self.changed()
        return "break"

    def release(self, event):
        if self.dragging:
            self.position.set(self._position_from_x(event.x))
            self.dragging = False
            self.commit(self.position.get())
        return "break"

    def keyboard_seek(self, delta):
        return self.commit(self.position.get() + delta)

    def commit(self, value):
        value = min(self.duration, max(0, int(value)))
        self.position.set(value)
        self.changed()
        if self.duration > 0:
            self.on_seek(value)
        return "break"

    def update_state(self, position, duration, playing, title):
        self.duration = max(0, int(duration or 0))
        self.scale.configure(to=max(1, self.duration))
        self.toggle_button.configure(text="暂停" if playing else "播放")
        self.title_text.set(title if len(title) <= 24 else title[:15] + "…" + title[-7:])
        if not self.dragging:
            self.updating = True
            self.position.set(min(self.duration, max(0, position or 0)))
            self.time_text.set(f"{format_time(self.position.get())} / {format_time(self.duration)}")
            self.updating = False
