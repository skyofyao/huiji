"""Native Windows UI. Secrets are entered locally and never go through a web form."""
from __future__ import annotations

import copy
import json
import math
import os
import queue
import shutil
import tempfile
import threading
import time
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from pathlib import Path
import uuid
import wave
import webbrowser

from PIL import Image, ImageTk, ImageGrab
from . import __version__, media, subtitles, xfyun
from .archive import Project
from .controller import Processor
from .playback import AudioPlayer, PlaybackError
from .widgets import PlaybackBar
from .timeline import slide_at
from .credentials import load_credentials, save_credentials, delete_credentials, is_configured
from .photo_import import new_report, inspect_photo, add_photos, capture_label
from .photo_dialogs import NewReportDialog, PhotoReviewDialog

GREEN = "#28594c"
BG = "#f5f7f3"
INK = "#203e35"
MUTED = "#66796e"
CONSOLE = "https://console.xfyun.cn/services/new_lfasr"
DOCUMENTATION = "https://www.xfyun.cn/doc/spark/asr_llm/Ifasr_llm.html"


def clock(ms):
    seconds = max(0, int(ms or 0)) // 1000
    return f"{seconds//3600:02}:{seconds//60%60:02}:{seconds%60:02}"


def show_file(path):
    os.startfile(str(Path(path).resolve()))


class CredentialDialog(tk.Toplevel):
    def __init__(self, parent):
        super().__init__(parent)
        self.title("讯飞配置 · Windows 凭据管理器")
        self.geometry("680x630")
        self.minsize(620, 560)
        self.resizable(True, True)
        self.transient(parent)
        box = ttk.Frame(self, padding=24)
        box.pack(fill="both", expand=True)
        ttk.Label(box, text="密钥只在本机填写", style="Title.TLabel").pack(anchor="w")
        ttk.Label(box, text="开通“录音文件转写大模型”，填写同一应用的三项凭据。\n保存位置：当前 Windows 用户的凭据管理器。", wraplength=530).pack(anchor="w", pady=(8, 18))
        self.configured = is_configured()
        ttk.Label(box, text="已保存凭据 · 留空表示保留原值" if self.configured else "尚未配置", style="Muted.TLabel").pack(anchor="w")
        self.fields = []
        for title in ("AppID", "APIKey", "APISecret"):
            ttk.Label(box, text=title).pack(anchor="w", pady=(8, 2))
            entry = ttk.Entry(box, show="●" if title != "AppID" else "", width=64)
            entry.pack(fill="x")
            self.fields.append(entry)
        ttk.Label(box, text="更换 AppID 时请同时填写新的 APIKey 和 APISecret。", style="Muted.TLabel").pack(anchor="w", pady=12)
        row = ttk.Frame(box)
        row.pack(side="bottom", fill="x", pady=(8, 10), before=box.winfo_children()[0])
        ttk.Button(row, text="开通服务", command=lambda: webbrowser.open(CONSOLE)).pack(side="left")
        ttk.Button(row, text="删除本机凭据", command=self.remove).pack(side="left", padx=8)
        ttk.Button(row, text="保存", style="Accent.TButton", command=self.save).pack(side="right")
        self.fields[0].focus_set()
        self.grab_set()

    def save(self):
        try:
            values = [entry.get().strip() for entry in self.fields]
            previous = load_credentials() if self.configured else None
            if previous:
                if values[0] and values[0] != previous.app_id and (not values[1] or not values[2]):
                    raise ValueError("更换 AppID 时，请同时填写新的 APIKey 和 APISecret")
                values = [value or old for value, old in zip(values, (previous.app_id, previous.api_key, previous.api_secret))]
            save_credentials(*values)
            for entry in self.fields:
                entry.delete(0, "end")
            self.destroy()
            messagebox.showinfo("已保存", "讯飞凭据已保存到 Windows 凭据管理器。", parent=self.master)
        except Exception as error:
            messagebox.showerror("未能保存", str(error), parent=self)

    def remove(self):
        if messagebox.askyesno("删除凭据", "删除本工具在 Windows 凭据管理器中保存的三项凭据？会议项目会保留。", parent=self):
            try:
                delete_credentials()
                self.configured = False
                for entry in self.fields:
                    entry.delete(0, "end")
                self.destroy()
            except Exception as error:
                messagebox.showerror("未能删除", str(error), parent=self)


class CropDialog(tk.Toplevel):
    def __init__(self, parent, slide, detection=None):
        super().__init__(parent)
        self.app = parent
        self.slide_id = slide["id"]
        self.title("校正 PPT 页面 · 拖动四角")
        self.geometry("1080x780")
        self.minsize(760, 540)
        self.transient(parent)
        self.source = media.read_upright(parent.project.media_path(slide["file"]), slide.get("rotation", 0), max_edge=2000)
        self.result = detection or ({"points": slide["pptCrop"]["points"], "detected": slide["pptCrop"]["detected"],
                                    "message": "已载入保存的裁剪四角。可继续拖动调整；保存后作为本报告的会场参考。"}
                                   if slide.get("pptCrop") else media.detect_page(self.source))
        self.points = list(self.result["points"])
        self.detected = bool(self.result["detected"])
        self.preview = None
        self.photo = None
        self.dragging = None
        self.bounds = (0, 0, 1, 1)
        self.protocol("WM_DELETE_WINDOW", self.close)
        top = ttk.Frame(self, padding=16)
        top.pack(fill="x")
        ttk.Label(top, text="确认页面四角，再保存裁剪", style="Title.TLabel").pack(anchor="w")
        self.status = tk.StringVar(value=self.result["message"])
        ttk.Label(top, textvariable=self.status, wraplength=1000).pack(anchor="w", pady=7)
        self.canvas = tk.Canvas(self, background="#26352e", highlightthickness=0)
        self.canvas.pack(fill="both", expand=True, padx=16)
        self.canvas.bind("<Configure>", lambda e: self.redraw())
        self.canvas.bind("<ButtonPress-1>", self.down)
        self.canvas.bind("<B1-Motion>", self.drag)
        self.canvas.bind("<ButtonRelease-1>", lambda e: setattr(self, "dragging", None))
        actions = ttk.Frame(self, padding=16)
        actions.pack(fill="x")
        ttk.Button(actions, text="重新识别", command=self.detect).pack(side="left")
        ttk.Button(actions, text="手动框选", command=self.manual).pack(side="left", padx=8)
        ttk.Button(actions, text="预览 / 调整四角", command=self.toggle_preview).pack(side="left")
        ttk.Button(actions, text="取消", command=self.close).pack(side="right")
        ttk.Button(actions, text="保存裁剪副本", style="Accent.TButton", command=self.save).pack(side="right", padx=8)
        ttk.Label(self, text="保存后作为本报告的会场参考；原图保留，请确认没有裁掉标题、正文或页脚。", style="Muted.TLabel", padding=(16, 0, 16, 12)).pack(anchor="w")
        self.grab_set()

    def redraw(self):
        if not self.winfo_exists():
            return
        image = self.preview if self.preview is not None else self.source
        width, height = max(1, self.canvas.winfo_width()), max(1, self.canvas.winfo_height())
        ratio = min((width - 30) / image.width, (height - 30) / image.height)
        size = (max(1, int(image.width * ratio)), max(1, int(image.height * ratio)))
        thumb = image.resize(size, Image.Resampling.LANCZOS)
        self.photo = ImageTk.PhotoImage(thumb)
        x, y = (width - size[0]) / 2, (height - size[1]) / 2
        self.bounds = (x, y, size[0], size[1])
        self.canvas.delete("all")
        self.canvas.create_image(x, y, image=self.photo, anchor="nw")
        if self.preview is None:
            positions = [coordinate for i in range(4) for coordinate in (x + self.points[i*2]*size[0], y + self.points[i*2+1]*size[1])]
            self.canvas.create_polygon(*positions, fill="", outline="#d7ed82", width=3)
            for i in range(4):
                px, py = positions[i*2:i*2+2]
                self.canvas.create_oval(px-9, py-9, px+9, py+9, fill="#d7ed82", outline="white", width=2)
                self.canvas.create_text(px+15, py-15, text=str(i+1), fill="white", font=("Segoe UI", 13, "bold"))

    def down(self, event):
        if self.preview is not None or self.app.busy:
            return
        x, y, w, h = self.bounds
        distances = [(event.x - (x+self.points[i*2]*w))**2 + (event.y-(y+self.points[i*2+1]*h))**2 for i in range(4)]
        nearest = min(range(4), key=lambda i: distances[i])
        self.dragging = nearest if distances[nearest] < 40**2 else None

    def drag(self, event):
        if self.dragging is None or self.app.busy:
            return
        x, y, w, h = self.bounds
        i = self.dragging
        self.points[i*2:i*2+2] = [min(1, max(0, (event.x-x)/w)), min(1, max(0, (event.y-y)/h))]
        self.detected = False
        self.status.set("已手动调整。四角按左上、右上、右下、左下排列；请预览后保存。")
        self.redraw()

    def clear_preview(self):
        if self.preview is not None:
            self.preview.close()
            self.preview = None

    def detect(self):
        if self.app.busy:
            return
        self.clear_preview()
        self.status.set("正在参考已校正页面，匹配幕框与会场背景…")
        def apply(result):
            if self.winfo_exists():
                self.result = result
                self.points = list(result["points"])
                self.detected = bool(result["detected"])
                self.status.set(result["message"])
                self.redraw()
        self.app.run_task("正在匹配会场场景…", lambda c, p: self.app.processor.detect_crop(self.slide_id, protect_manual=False), apply)

    def manual(self):
        if self.app.busy:
            return
        self.clear_preview()
        self.points = [0.05, 0.05, 0.95, 0.05, 0.95, 0.95, 0.05, 0.95]
        self.detected = False
        self.status.set("拖动四角框住完整的 PPT 页面。")
        self.redraw()

    def toggle_preview(self):
        try:
            if self.preview is None:
                self.preview = media.crop_image(self.source, self.points)
                self.status.set("裁剪预览：检查是否遗漏标题、页脚或图表。再次点预览可继续调角。")
            else:
                self.clear_preview()
            self.redraw()
        except Exception as error:
            messagebox.showerror("无法预览", str(error), parent=self)

    def save(self):
        if self.app.busy:
            return
        if not media.valid_points(self.points):
            messagebox.showerror("四角无效", "请按左上、右上、右下、左下排列，避免交叉或区域过小。", parent=self)
            return
        points, detected = list(self.points), False  # Explicit confirmation becomes a protected calibration reference.
        self.close()
        self.app.run_task("正在保存裁剪副本…", lambda cancel, progress: self.app.processor.apply_crop(self.slide_id, points, detected), lambda r: self.app.refresh())

    def close(self):
        self.clear_preview()
        self.source.close()
        self.destroy()


class App(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title(f"会记 · 电脑整理工具 {__version__}")
        try:
            self.iconbitmap(default=str(Path(__file__).resolve().parent.parent / "resources" / "huiji.ico"))
        except tk.TclError:
            pass
        self.geometry(f"{min(1250, max(1000, self.winfo_screenwidth()-60))}x{min(850, max(690, self.winfo_screenheight()-90))}")
        self.minsize(1000, 690)
        self.configure(background=BG)
        self.project = self.processor = None
        self.talk_id = None
        self.busy = False
        self.cancel = None
        self.events = queue.Queue()
        self.action_buttons = []
        self.images = []
        self.subtitle_ids = []
        self.transcript_id = None
        self.loaded_segment = None
        self.player = AudioPlayer()
        self._player_recording_id = None
        self._player_enhanced = False
        self._audio_enhanced_choice = False
        self.playback_positions = {}
        self.timeline_slide_id = None
        self.timeline_recording_id = None
        self.timeline_position_ms = 0
        self._timeline_image_key = None
        self._timeline_photo = None
        self._playing_segment = None
        self.editor_dirty = False
        self.loading_editor = False
        self._refreshing = False
        self._closing = False
        self.workspace = Path(os.environ.get("HUIJI_WORKSPACE", str(Path(__file__).resolve().parent.parent / "meeting-records"))).expanduser().resolve()
        self.protocol("WM_DELETE_WINDOW", self.close)
        self._style()
        self._layout()
        self.bind("<Control-v>", self.paste_photos_shortcut)
        self.bind("<Control-V>", self.paste_photos_shortcut)
        self.after(100, self.pump)
        self.after(2500, self.poll_jobs)
        self.after(150, self.update_playback)

    def _style(self):
        style = ttk.Style(self)
        style.theme_use("clam")
        self.option_add("*Font", ("Microsoft YaHei UI", 10))
        style.configure(".", background=BG, foreground=INK, font=("Microsoft YaHei UI", 10))
        style.configure("TButton", padding=(12, 8))
        style.configure("Compact.TButton", padding=(8, 3))
        style.configure("Compact.TMenubutton", padding=(8, 3))
        style.configure("CompactAccent.TButton", padding=(8, 3), background=GREEN, foreground="white")
        style.map("CompactAccent.TButton", background=[("active", "#34735e"), ("disabled", "#a6b9ae")])
        style.configure("Accent.TButton", background=GREEN, foreground="white")
        style.map("Accent.TButton", background=[("active", "#34735e"), ("disabled", "#a6b9ae")])
        style.configure("Title.TLabel", font=("Microsoft YaHei UI", 18, "bold"))
        style.configure("Muted.TLabel", foreground=MUTED)
        style.configure("Treeview", background="white", fieldbackground="white", rowheight=31)
        style.map("Treeview", background=[("selected", GREEN)], foreground=[("selected", "white")])
        style.configure("Treeview.Heading", font=("Microsoft YaHei UI", 10, "bold"), padding=5)
        style.configure("TNotebook.Tab", padding=(18, 10))

    def button(self, parent, text, command, accent=False, compact=False):
        style = ("CompactAccent.TButton" if accent else "Compact.TButton") if compact else ("Accent.TButton" if accent else "TButton")
        button = ttk.Button(parent, text=text, command=command, style=style)
        self.action_buttons.append(button)
        return button

    def _layout(self):
        top = ttk.Frame(self, padding=(24, 18, 24, 12))
        top.pack(fill="x")
        ttk.Label(top, text="会记 · 电脑整理", style="Title.TLabel").pack(side="left")
        self.button(top, "使用说明", self.help).pack(side="right")
        self.button(top, "讯飞配置", lambda: self.safe(lambda: CredentialDialog(self))).pack(side="right", padx=8)
        self.button(top, "打开工作项目", self.open_project).pack(side="right")
        self.button(top, "导入会议 ZIP", self.import_zip, True).pack(side="right", padx=8)
        self.project_text = tk.StringVar(value="导入手机报告ZIP，或新建报告记录后粘贴现场PPT照片。")
        ttk.Label(self, textvariable=self.project_text, style="Muted.TLabel", padding=(24, 0, 24, 14)).pack(anchor="w", fill="x")
        main = ttk.Panedwindow(self, orient="horizontal")
        main.pack(fill="both", expand=True, padx=24, pady=(0, 12))
        sidebar = ttk.Frame(main, padding=(0, 0, 16, 0))
        main.add(sidebar, weight=0)
        ttk.Label(sidebar, text="当前会议的报告", font=("Microsoft YaHei UI", 11, "bold")).pack(anchor="w", pady=(0, 10))
        self.button(sidebar, "新建报告记录", self.new_report_dialog, True).pack(fill="x", pady=(0, 10))
        self.talks = tk.Listbox(sidebar, width=20, height=5, borderwidth=0, background="white", foreground=INK,
                                selectbackground=GREEN, selectforeground="white", exportselection=False, activestyle="none")
        self.talks.pack(fill="both", expand=True)
        self.talks.bind("<<ListboxSelect>>", self.select_talk)
        side_actions = ttk.Frame(sidebar)
        side_actions.pack(side="bottom", fill="x", before=self.talks)
        self.count_text = tk.StringVar(value="尚未导入项目")
        ttk.Label(side_actions, textvariable=self.count_text, wraplength=235, style="Muted.TLabel").pack(anchor="w", pady=12)
        self.button(side_actions, "导出当前报告 ZIP", self.export_report, True).pack(fill="x", pady=4)
        self.button(side_actions, "打开项目文件夹", lambda: self.safe(lambda: show_file(self.project.root)) if self.project else None).pack(fill="x", pady=4)
        ttk.Label(side_actions, text="本地工作目录", style="Muted.TLabel").pack(anchor="w", pady=(12, 4))
        self.workspace_text = tk.StringVar(value=self.short_path(self.workspace))
        ttk.Label(side_actions, textvariable=self.workspace_text, wraplength=235, style="Muted.TLabel", font=("Microsoft YaHei UI", 9)).pack(anchor="w")
        self.button(side_actions, "更改导入目录", self.choose_workspace).pack(fill="x", pady=8)
        content = ttk.Frame(main)
        main.add(content, weight=1)
        self.tabs = ttk.Notebook(content)
        self.tabs.pack(fill="both", expand=True)
        self.photo_tab = ttk.Frame(self.tabs, padding=12)
        self.audio_tab = ttk.Frame(self.tabs, padding=12)
        self.sub_tab = ttk.Frame(self.tabs, padding=12)
        self.tabs.add(self.photo_tab, text="PPT 页面")
        self.tabs.add(self.audio_tab, text="音频增强")
        self.tabs.add(self.sub_tab, text="字幕与校对")
        self._photos()
        self._audio()
        self._subtitles()
        bottom = ttk.Frame(self, padding=(24, 0, 24, 14))
        bottom.pack(side="bottom", fill="x", before=main)
        self.status = tk.StringVar(value="准备就绪 · 只有点击“生成字幕”才会上传所选音频至讯飞")
        ttk.Label(bottom, textvariable=self.status, wraplength=1000).pack(anchor="w")
        self.progress = ttk.Progressbar(bottom, maximum=100)
        self.progress.pack(side="left", fill="x", expand=True, pady=(7, 0))
        self.cancel_button = ttk.Button(bottom, text="取消当前操作", command=lambda: self.cancel.cancel() if self.cancel else None, state="disabled")
        self.cancel_button.pack(side="right", padx=(12, 0))

    def tree(self, parent, columns, heights=8):
        frame = ttk.Frame(parent)
        tree = ttk.Treeview(frame, columns=[c[0] for c in columns], show="headings", height=heights, selectmode="browse")
        for key, title, width in columns:
            tree.heading(key, text=title)
            tree.column(key, width=width, minwidth=50, stretch=key in ("text", "title", "state"))
        if any(c[0] == "capture" for c in columns):
            horizontal = ttk.Scrollbar(frame, orient="horizontal", command=tree.xview)
            tree.configure(xscrollcommand=horizontal.set)
            horizontal.pack(side="bottom", fill="x")
        scroll = ttk.Scrollbar(frame, orient="vertical", command=tree.yview)
        tree.configure(yscrollcommand=scroll.set)
        tree.pack(side="left", fill="both", expand=True)
        scroll.pack(side="right", fill="y")
        frame.pack(fill="both", expand=False)
        return tree

    def _photos(self):
        imports = ttk.Frame(self.photo_tab)
        imports.pack(fill="x", pady=(0, 8))
        self.button(imports, "粘贴图片 Ctrl+V", self.paste_photos, compact=True).pack(side="left")
        self.button(imports, "选择图片…", self.choose_photos, compact=True).pack(side="left", padx=8)
        ttk.Label(imports, text="在资源管理器复制照片，再粘贴到本报告", style="Muted.TLabel").pack(side="left")
        row = ttk.Frame(self.photo_tab)
        row.pack(fill="x", pady=(0, 10))
        self.button(row, "自动裁剪本报告", self.batch_crop, True).pack(side="left")
        self.button(row, "所选页 · 调整四角", self.crop_selected).pack(side="left", padx=8)
        self.button(row, "恢复原图", self.restore_crop).pack(side="left")
        self.scene_prior_enabled = tk.BooleanVar(value=True)
        self.scene_reference_text = tk.StringVar(value="参照手动校正，匹配同会场场景")
        ttk.Checkbutton(self.photo_tab, textvariable=self.scene_reference_text, variable=self.scene_prior_enabled).pack(anchor="w", pady=(0, 7))
        self.photo_panes = ttk.Panedwindow(self.photo_tab, orient="vertical")
        self.photo_panes.pack(fill="both", expand=True)
        listing = ttk.Frame(self.photo_panes)
        self.photo_panes.add(listing, weight=1)
        self.photo_tree = self.tree(listing, [("page", "页", 45), ("title", "文件 / 备注", 210), ("capture", "拍摄时间", 320), ("state", "页面状态", 145), ("audio", "讲解时间", 85)], 3)
        self.photo_tree.master.pack_configure(expand=True)
        self.photo_tree.bind("<<TreeviewSelect>>", lambda e: self.show_photo())
        preview = ttk.Frame(self.photo_panes)
        self.photo_panes.add(preview, weight=3)
        self._photo_layout_initialized = False
        self.photo_panes.bind("<Map>", lambda e: self.after_idle(self.init_photo_layout))
        preview.rowconfigure(0, weight=1)
        for index, text in enumerate(("会场原照", "当前阅读效果")):
            preview.columnconfigure(index, weight=1, uniform="photo")
            pane = ttk.Frame(preview)
            pane.grid(row=0, column=index, sticky="nsew", padx=3)
            ttk.Label(pane, text=text, style="Muted.TLabel").pack(anchor="w", pady=4)
            canvas = tk.Canvas(pane, background="#e8eee6", highlightthickness=0, height=290)
            canvas.pack(fill="both", expand=True)
            canvas.bind("<Configure>", lambda e: self.show_photo())
            setattr(self, "original_canvas" if text == "会场原照" else "crop_canvas", canvas)
        self.photo_note = tk.StringVar(value="选择一页查看；自动裁剪结果请逐页检查，原图始终保留。")
        self.photo_note_label = ttk.Label(self.photo_tab, textvariable=self.photo_note, wraplength=780, style="Muted.TLabel")
        self.photo_note_label.pack(side="bottom", anchor="w", pady=10, before=self.photo_tab.winfo_children()[0])

    def init_photo_layout(self):
        if not self._photo_layout_initialized and self.photo_panes.winfo_height() > 180:
            height = self.photo_panes.winfo_height()
            self.photo_panes.sashpos(0, min(max(130, int(height * .40)), height - 100))
            self._photo_layout_initialized = True

    def _audio(self):
        ttk.Label(self.audio_tab, text="降低稳定底噪，保留原始声音与时间轴", font=("Microsoft YaHei UI", 12, "bold")).pack(anchor="w", pady=(0, 6))
        ttk.Label(self.audio_tab, text="增强在本机完成，另存同采样帧数的 WAV。拖动播放进度条可定位；原声与增强版切换时保留位置。", wraplength=760, style="Muted.TLabel").pack(anchor="w", pady=(0, 10))
        row = ttk.Frame(self.audio_tab)
        row.pack(fill="x", pady=(0, 10))
        self.button(row, "增强所选录音", lambda: self.enhance(False), True).pack(side="left")
        self.button(row, "增强本报告全部录音", lambda: self.enhance(True)).pack(side="left", padx=8)
        bottom = ttk.Frame(self.audio_tab)
        bottom.pack(side="bottom", fill="x", before=self.audio_tab.winfo_children()[0], pady=(10, 0))
        self.audio_playback = PlaybackBar(bottom, lambda ms: self.seek_playback("audio", ms), lambda: self.toggle_playback("audio"), self.stop_audio)
        self.audio_playback.pack(fill="x", pady=(0, 8))
        row = ttk.Frame(bottom)
        row.pack(fill="x")
        self.button(row, "播放原声", lambda: self.play_audio(False)).pack(side="left")
        self.button(row, "播放增强版", lambda: self.play_audio(True)).pack(side="left", padx=8)
        self.button(row, "生成这段录音的字幕", self.upload_selected, True).pack(side="right")
        self.audio_tree = self.tree(self.audio_tab, [("title", "录音", 230), ("duration", "时长", 100), ("state", "增强状态", 160), ("subs", "字幕版本", 100)], 5)
        self.audio_tree.master.pack_configure(expand=True)
        self.audio_tree.bind("<<TreeviewSelect>>", self.on_audio_selection)

    def _subtitles(self):
        header = ttk.Frame(self.sub_tab)
        header.pack(fill="x", pady=(0, 6))
        self.auto_query = tk.BooleanVar(value=True)
        self.jobs_text = tk.StringVar(value="订单保存在本机，点击转写任务查看详情。")
        self.transcription_menu_button = ttk.Menubutton(header, text="转写任务", style="Compact.TMenubutton")
        self.transcription_menu_button.pack(side="right", padx=(8, 0))
        menu = tk.Menu(self.transcription_menu_button, tearoff=False)
        menu.add_command(label="生成新字幕…", command=self.upload_selected)
        menu.add_command(label="查询待处理订单", command=self.query_pending)
        menu.add_checkbutton(label="自动查询已提交订单", variable=self.auto_query)
        menu.add_separator()
        menu.add_command(label="订单与错误详情", command=self.show_jobs)
        menu.add_command(label="打开讯飞控制台", command=lambda: webbrowser.open(CONSOLE))
        self.transcription_menu_button.configure(menu=menu)
        self.version = ttk.Combobox(header, state="readonly")
        self.version.pack(side="left", fill="x", expand=True)
        self.version.bind("<<ComboboxSelected>>", lambda e: self.select_version())
        self.subtitle_playback = PlaybackBar(self.sub_tab, lambda ms: self.seek_playback("subtitle", ms), lambda: self.toggle_playback("subtitle"), self.stop_audio)
        self.subtitle_playback.pack(fill="x", pady=(0, 4))
        exports = ttk.Frame(self.sub_tab)
        exports.pack(side="bottom", fill="x", pady=(6, 0), before=self.sub_tab.winfo_children()[0])
        ttk.Label(exports, text="导出字幕：").pack(side="left")
        for fmt in ("srt", "vtt", "txt"):
            self.button(exports, fmt.upper(), lambda f=fmt: self.export_subtitle(f), compact=True).pack(side="left", padx=(0, 5))
        ttk.Label(exports, text="拖分隔条调整大小", style="Muted.TLabel", font=("Microsoft YaHei UI", 9)).pack(side="right")
        self.subtitle_panes = ttk.Panedwindow(self.sub_tab, orient="vertical")
        self.subtitle_panes.pack(fill="both", expand=True)
        list_pane = ttk.Frame(self.subtitle_panes)
        self.subtitle_panes.add(list_pane, weight=2)
        self.sub_tree = self.tree(list_pane, [("start", "开始", 90), ("end", "结束", 90), ("text", "识别文字", 480)], 4)
        self.sub_tree.master.pack_configure(expand=True)
        self.sub_tree.bind("<<TreeviewSelect>>", lambda e: self.load_segment(user=True))
        self.sub_tree.bind("<Double-1>", lambda e: self.play_segment())
        self.sub_tree.tag_configure("playing", background="#dfead8", foreground=INK)
        self.subtitle_detail_panes = ttk.Panedwindow(self.subtitle_panes, orient="horizontal")
        self.subtitle_panes.add(self.subtitle_detail_panes, weight=3)
        picture = ttk.Frame(self.subtitle_detail_panes, padding=(0, 7, 8, 0))
        self.subtitle_detail_panes.add(picture, weight=3)
        self.timeline_caption = tk.StringVar(value="选择一句字幕，查看对应时段的 PPT")
        ttk.Label(picture, textvariable=self.timeline_caption, style="Muted.TLabel", font=("Microsoft YaHei UI", 9)).pack(anchor="w", pady=(0, 3))
        self.timeline_canvas = tk.Canvas(picture, background="#e8eee6", highlightthickness=0, height=170, width=220)
        self.timeline_canvas.pack(fill="both", expand=True)
        self.timeline_canvas.bind("<Configure>", lambda e: self.render_timeline_image(force=True))
        editor = ttk.Frame(self.subtitle_detail_panes, padding=(8, 7, 0, 0))
        self.subtitle_detail_panes.add(editor, weight=2)
        ttk.Label(editor, text="校对所选句子", style="Muted.TLabel").pack(anchor="w", pady=(0, 4))
        controls = ttk.Frame(self.sub_tab)
        controls.pack(side="bottom", fill="x", pady=(5, 0), before=self.sub_tab.winfo_children()[0])
        ttk.Label(controls, text="开始 / 结束（秒）").pack(side="left")
        self.start_var, self.end_var = tk.StringVar(), tk.StringVar()
        self.start_var.trace_add("write", self.mark_editor_dirty)
        self.end_var.trace_add("write", self.mark_editor_dirty)
        self.time_entries = [ttk.Entry(controls, textvariable=value, width=8) for value in (self.start_var, self.end_var)]
        for entry in self.time_entries:
            entry.pack(side="left", padx=4)
        self.button(controls, "保存校对", self.save_segment, True, compact=True).pack(side="right")
        self.button(controls, "回听这一句", self.play_segment, compact=True).pack(side="right", padx=6)
        self.segment_text = tk.Text(editor, height=3, width=18, wrap="word", relief="solid", borderwidth=1)
        self.segment_text.pack(fill="both", expand=True, pady=(0, 5))
        self.segment_text.bind("<<Modified>>", self.text_modified)
        self._sub_layout_initialized = False
        self.subtitle_panes.bind("<Map>", self.init_subtitle_layout)
        self.subtitle_panes.bind("<ButtonRelease-1>", lambda e: self.after_idle(self.constrain_subtitle_layout), add="+")
        self.subtitle_panes.bind("<Configure>", lambda e: self.after_idle(self.constrain_subtitle_layout), add="+")

    def init_subtitle_layout(self, event=None):
        if self._sub_layout_initialized:
            return
        def arrange():
            if self._sub_layout_initialized or not self.subtitle_panes.winfo_ismapped():
                return
            self.subtitle_panes.sashpos(0, max(100, int(self.subtitle_panes.winfo_height() * 0.40)))
            self.subtitle_detail_panes.sashpos(0, max(220, int(self.subtitle_detail_panes.winfo_width() * 0.53)))
            self._sub_layout_initialized = True
            self.constrain_subtitle_layout()
        self.after_idle(arrange)

    def constrain_subtitle_layout(self):
        height = self.subtitle_panes.winfo_height()
        if height < 200:
            return
        position = self.subtitle_panes.sashpos(0)
        limited = min(max(84, position), max(84, height - 110))
        if limited != position:
            self.subtitle_panes.sashpos(0, limited)

    def safe(self, action):
        try:
            return action()
        except Exception as error:
            messagebox.showerror("操作未完成", str(error), parent=self)

    def run_task(self, title, action, done=None, quiet=False):
        if self.busy:
            return
        if self.editor_dirty:
            try:
                self.flush_editor()
            except Exception as error:
                if not quiet:
                    messagebox.showerror("请先完成字幕校对", str(error), parent=self)
                return
        self.stop_audio(reset=False, close=True)
        self.busy = True
        self.cancel = xfyun.Cancellation()
        self.status.set(title)
        self.progress["value"] = 0
        for button in self.action_buttons:
            button.state(["disabled"])
        self.talks.configure(state="disabled")
        self.segment_text.configure(state="disabled")
        for entry in self.time_entries:
            entry.state(["disabled"])
        self.cancel_button.state(["!disabled"])
        self.transcription_menu_button.state(["disabled"])
        cancel = self.cancel

        def worker():
            try:
                result = action(cancel, lambda p: self.events.put(("progress", min(100, max(0, p*100)))))
                self.events.put(("done", (result, done)))
            except Exception as error:
                self.events.put(("error", (str(error), quiet)))
        threading.Thread(target=worker, daemon=True).start()

    def pump(self):
        try:
            while True:
                kind, value = self.events.get_nowait()
                if kind == "progress":
                    self.progress["value"] = value
                    continue
                self.busy = False
                self.cancel = None
                self.cancel_button.state(["disabled"])
                self.transcription_menu_button.state(["!disabled"])
                for button in self.action_buttons:
                    button.state(["!disabled"])
                self.talks.configure(state="normal")
                self.segment_text.configure(state="normal")
                for entry in self.time_entries:
                    entry.state(["!disabled"])
                self.progress["value"] = 100 if kind == "done" else 0
                if kind == "done":
                    result, callback = value
                    self.status.set("处理完成 · 工作项目已保存")
                    if callback:
                        self.safe(lambda: callback(result))
                    self.safe(self.refresh)
                else:
                    message, quiet = value
                    self.status.set("操作未完成：" + message)
                    self.safe(self.refresh)
                    if not quiet and not self._closing:
                        messagebox.showerror("操作未完成", message, parent=self)
                if self._closing:
                    self.destroy()
                    return
        except queue.Empty:
            pass
        self.after(100, self.pump)

    def choose_workspace(self):
        selected = filedialog.askdirectory(title="选择导入后保存工作项目的目录", initialdir=str(self.workspace if self.workspace.exists() else self.workspace.parent))
        if selected:
            self.workspace = Path(selected)
            self.workspace_text.set(self.short_path(self.workspace))

    @staticmethod
    def short_path(path):
        value = str(path)
        return value if len(value) <= 54 else value[:16] + "…" + value[-34:]

    def import_zip(self, filename=None):
        filename = filename or filedialog.askopenfilename(title="选择会记 APP 导出的 ZIP", filetypes=[("会记报告 ZIP", "*.zip")])
        if filename:
            self.run_task("正在校验 ZIP 并创建独立工作副本…", lambda c, p: Project.import_zip(filename, self.workspace), self.set_project)

    def open_project(self, directory=None):
        directory = directory or filedialog.askdirectory(title="选择含 project.json 的工作项目文件夹", initialdir=str(self.workspace))
        if directory:
            self.run_task("正在打开工作项目…", lambda c, p: Project.load(directory), self.set_project)

    def new_report_dialog(self):
        if not self.busy:
            NewReportDialog(self)

    def create_report_record(self, **values):
        def created(result):
            project, tid = result
            if project is not self.project:
                self.set_project(project)
            self.talk_id = tid
            self.refresh()
            self.tabs.select(self.photo_tab)
            self.status.set("报告已创建。复制选中的照片后，点击“粘贴图片”或按Ctrl+V。")
        self.run_task("正在新建报告记录…", lambda c, p: new_report(self.workspace, **values), created)

    def paste_photos_shortcut(self, event=None):
        if self.busy or self.tabs.select() != str(self.photo_tab):
            return
        if self.grab_current() is not None:
            return
        if self.focus_get() and self.focus_get().winfo_class() in ("Entry", "TEntry", "Text", "TCombobox"):
            return
        self.paste_photos()
        return "break"

    def paste_photos(self):
        if self.busy:
            return
        if not self.project or not self.talk_id:
            messagebox.showinfo("先新建报告", "请先新建报告记录，再粘贴选中的PPT照片。", parent=self)
            return
        cleanup = None
        try:
            value = ImageGrab.grabclipboard()
            if isinstance(value, list):
                paths = [str(p) for p in value]
            elif isinstance(value, Image.Image):
                self.workspace.mkdir(parents=True, exist_ok=True)
                scratch = Path(tempfile.mkdtemp(prefix=".clipboard-", dir=self.workspace))
                cleanup = lambda: shutil.rmtree(scratch, ignore_errors=True)
                path = scratch / ("剪贴板图片-" + time.strftime("%Y%m%d-%H%M%S") + ".png")
                try:
                    value.save(path, "PNG")
                finally:
                    value.close()
                paths = [str(path)]
            else:
                raise ValueError("剪贴板没有图片。请在资源管理器选中照片并复制，或复制一张图片后再粘贴。")
            self.prepare_photos(paths, cleanup)
        except Exception as error:
            if cleanup:
                cleanup()
            messagebox.showinfo("无法粘贴图片", str(error), parent=self)

    def choose_photos(self):
        if self.busy:
            return
        if not self.project or not self.talk_id:
            messagebox.showinfo("先新建报告", "请先新建或选择报告记录。", parent=self)
            return
        paths = filedialog.askopenfilenames(title="选择要加入当前报告的PPT照片", filetypes=[
            ("图片", "*.jpg *.jpeg *.png *.webp *.bmp *.gif"), ("所有文件", "*.*")])
        if paths:
            self.prepare_photos(paths)

    def prepare_photos(self, paths, cleanup=None):
        paths = list(dict.fromkeys(paths))
        if not paths or len(paths) > 2000:
            if cleanup:
                cleanup()
            messagebox.showinfo("图片数量", "每次请选择1至2000张图片。", parent=self)
            return
        def inspect(cancel, progress):
            rows, rejected = [], []
            try:
                for i, path in enumerate(paths):
                    if cancel.is_set():
                        raise media.ProcessingCancelled("已取消读取照片。")
                    try:
                        rows.append(inspect_photo(path))
                    except Exception as error:
                        rejected.append(f"{Path(path).name}：{error}")
                    progress((i+1)/len(paths))
                if not rows:
                    raise ValueError("没有可读取的图片。\n" + "\n".join(rejected[:5]))
                return rows, rejected
            except Exception:
                if cleanup:
                    cleanup()
                raise
        self.run_task("正在读取照片与EXIF拍摄时间…", inspect,
                      lambda result: PhotoReviewDialog(self, *result, cleanup=cleanup))

    def import_photo_rows(self, rows, cleanup=None):
        project, tid = self.project, self.talk_id
        def work(cancel, progress):
            try:
                return add_photos(project, tid, rows, cancel=cancel, progress=progress)
            finally:
                if cleanup:
                    cleanup()
        def done(result):
            self.processor._scene_cropper = None
            self.refresh()
            if result["ids"]:
                self.photo_tree.selection_set(result["ids"][0])
            self.status.set(f"已加入 {result['added']} 张，跳过本报告已有的 {result['skipped']} 张重复图片。可开始自动裁剪本报告。")
        self.run_task("正在复制原图到当前报告…", work, done)

    def set_project(self, project):
        # Save against the old processor before replacing any project identity.
        # A failed save must leave the current editor and project intact.
        self.flush_editor()
        processor = Processor(project)
        processor.recover_jobs()
        self.player.close()
        self.clear_project_view()
        self.project = project
        self.processor = processor
        self.talk_id = None
        self.refresh()
        self.tabs.select(self.photo_tab)
        if project.warnings:
            messagebox.showinfo("导入提示", "\n".join(project.warnings[:12]), parent=self)

    def clear_project_view(self):
        """Discard only view state after the outgoing project's draft is saved."""
        self._player_recording_id = None
        self._player_enhanced = False
        self._audio_enhanced_choice = False
        self.playback_positions = {}
        self.subtitle_ids = []
        self.transcript_id = self.loaded_segment = None
        self._playing_segment = None
        self.timeline_slide_id = self.timeline_recording_id = None
        self.timeline_position_ms = 0
        self._timeline_image_key = self._timeline_photo = None
        self.images = []
        for canvas in (self.original_canvas, self.crop_canvas, self.timeline_canvas):
            canvas.delete("all")
        for tree in (self.photo_tree, self.audio_tree, self.sub_tree):
            tree.delete(*tree.get_children())
            tree.yview_moveto(0)
        self.talks.delete(0, "end")
        self.talks.yview_moveto(0)
        self.version.configure(values=())
        self.version.set("尚无字幕，请先生成或导入已有字幕")
        self.transcription_menu_button.configure(text="转写任务")
        self.loading_editor = True
        try:
            self.segment_text.delete("1.0", "end")
            self.start_var.set("")
            self.end_var.set("")
            self.segment_text.edit_modified(False)
            self.editor_dirty = False
        finally:
            self.loading_editor = False
        self.photo_note.set("选择一页查看；自动裁剪结果请逐页检查，原图始终保留。")
        self.timeline_caption.set("选择一句字幕，查看对应时段的 PPT")
        for bar in (self.audio_playback, self.subtitle_playback):
            bar.update_state(0, 0, False, "选择一段录音")

    def records(self, collection):
        if not self.project:
            return []
        return [r for r in self.project.manifest.get(collection, []) if r.get("talkId") == self.talk_id]

    def refresh(self):
        if not self.project:
            return
        self._refreshing = True
        try:
            manifest = self.project.manifest
            talks = manifest.get("talks", [])
            ids = [r["id"] for r in talks]
            if self.talk_id not in ids:
                self.talk_id = ids[0] if ids else None
            self.talks.delete(0, "end")
            for talk in talks:
                self.talks.insert("end", talk.get("title") or "未命名报告")
            if self.talk_id:
                self.talks.selection_set(ids.index(self.talk_id))
            self.project_text.set(f"{manifest.get('meeting', {}).get('title', '会议')}   ·   {self.short_path(self.project.root)}")
            self.count_text.set(f"{len(self.records('slides'))} 页 PPT\n{len(self.records('recordings'))} 段录音 · {len(self.records('videos'))} 段视频\n{len(self.records('transcripts'))} 版字幕")
            selected = self.selected(self.photo_tree)
            self.photo_tree.delete(*self.photo_tree.get_children())
            slides = sorted(self.records("slides"), key=lambda r: r.get("order", 0))
            manual_count = sum(bool(row.get("pptCrop")) and row["pptCrop"].get("detected") is False for row in slides)
            self.scene_reference_text.set(f"参照 {manual_count} 页手动确认，匹配同会场场景（适应移动 / 变焦）" if manual_count else "参照同会场手动校正：先确认一页四角可改善其它页面")
            for i, slide in enumerate(slides):
                crop = slide.get("pptCrop")
                state = "自动裁剪 · 请检查" if crop and crop.get("detected") else "手动确认 · 会场参考" if crop else "原图"
                self.photo_tree.insert("", "end", iid=slide["id"], values=(i+1, slide.get("note") or slide.get("filename", "PPT"), capture_label(slide), state, clock(slide.get("audioOffsetMs")) if slide.get("recordingId") else "未关联"))
            self.select_existing(self.photo_tree, selected)
            selected = self.selected(self.audio_tree)
            self.audio_tree.delete(*self.audio_tree.get_children())
            for recording in self.records("recordings"):
                count = sum(t.get("recordingId") == recording["id"] for t in self.records("transcripts"))
                self.audio_tree.insert("", "end", iid=recording["id"], values=(recording.get("name", "报告录音"), clock(recording.get("durationMs")), "已有增强副本" if recording.get("enhancement") else "原始录音", count))
            self.select_existing(self.audio_tree, selected)
            self.refresh_subtitles()
            self.show_photo()
            self.render_timeline_image(force=True)
            self.sync_playback_controls()
        finally:
            self._refreshing = False

    @staticmethod
    def selected(tree):
        selection = tree.selection()
        return selection[0] if selection else None

    @staticmethod
    def select_existing(tree, key):
        children = tree.get_children()
        if children:
            tree.selection_set(key if key in children else children[0])

    def select_talk(self, event=None):
        if self._refreshing or not self.project or self.busy:
            return
        selected = self.talks.curselection()
        if selected:
            try:
                self.flush_editor()
            except Exception as error:
                messagebox.showerror("请先完成字幕校对", str(error), parent=self)
                self._refreshing = True
                self.talks.selection_clear(0, "end")
                index = next(i for i, row in enumerate(self.project.manifest["talks"]) if row["id"] == self.talk_id)
                self.talks.selection_set(index)
                self._refreshing = False
                return
            self.stop_audio(reset=False, close=True)
            self.talk_id = self.project.manifest["talks"][selected[0]]["id"]
            self.transcript_id = None
            self.refresh()

    def show_photo(self):
        key = self.selected(self.photo_tree)
        if not self.project or not key:
            for canvas in (self.original_canvas, self.crop_canvas):
                canvas.delete("all")
            return
        try:
            slide = self.processor.find("slides", key)
            original = media.read_upright(self.project.media_path(slide["file"]), slide.get("rotation", 0), max_edge=1400)
            crop = slide.get("pptCrop")
            current = media.read_upright(self.project.media_path(crop["file"]), (slide.get("rotation", 0)-crop["baseRotation"]) % 360, max_edge=1400) if crop else original.copy()
            self.images = []
            for canvas, image in ((self.original_canvas, original), (self.crop_canvas, current)):
                width, height = max(50, canvas.winfo_width()-12), max(50, canvas.winfo_height()-12)
                image.thumbnail((width, height), Image.Resampling.LANCZOS)
                photo = ImageTk.PhotoImage(image)
                self.images.append(photo)
                canvas.delete("all")
                canvas.create_image((width+12)/2, (height+12)/2, image=photo)
                image.close()
            self.photo_note.set("拍摄时间：" + capture_label(slide) + "\n" + (slide.get("note") or "原图保留；拖动列表与预览的分隔条可调整大小，裁剪后请核对页面边缘。"))
        except Exception as error:
            self.photo_note.set("无法预览：" + str(error))

    def crop_selected(self):
        key = self.selected(self.photo_tree)
        if key:
            self.processor.use_scene_prior = self.scene_prior_enabled.get()
            self.run_task("正在载入已保存四角并匹配会场…", lambda c, p: self.processor.detect_crop(key),
                          lambda result: CropDialog(self, self.processor.find("slides", key), result))

    def restore_crop(self):
        key = self.selected(self.photo_tree)
        if key:
            self.safe(lambda: self.processor.restore_crop(key))
            self.refresh()

    def batch_crop(self):
        slides = copy.deepcopy(self.records("slides"))
        if not slides:
            return
        use_prior = self.scene_prior_enabled.get()
        references = [s for s in slides if s.get("pptCrop") and s["pptCrop"].get("detected") is False]
        self.processor.use_scene_prior = use_prior
        message = (f"保留 {len(references)} 页手动确认；参考它们匹配相同幕框与会场，重新估计其它页面。\n手机平移、变焦和转动会通过场景匹配修正；不确定的页保留现状。"
                   if use_prior and references else f"识别 {len(slides)} 页 PPT 并另存裁剪副本。\n已有裁剪继续保留；可先手动确认一页，作为同会场参考。")
        if not messagebox.askyesno("自动裁剪本报告", message, parent=self):
            return
        def work(cancel, progress):
            applied, matched, manual, uncertain, errors = 0, 0, 0, 0, []
            for i, slide in enumerate(slides):
                if cancel.is_set():
                    break
                try:
                    previous = slide.get("pptCrop")
                    if previous and previous.get("detected") is False:
                        manual += 1
                    elif previous and not (use_prior and references):
                        uncertain += 1
                    else:
                        result = self.processor.detect_crop(slide["id"])
                        if result["detected"] and (not previous or result.get("source") == "scene-prior"):
                            self.processor.apply_crop(slide["id"], result["points"], True)
                            applied += 1
                            matched += result.get("source") == "scene-prior"
                        else:
                            uncertain += 1
                except Exception as error:
                    errors.append(f"第 {i+1} 页：{error}")
                progress((i+1)/len(slides))
            return f"保存 {applied} 页裁剪副本（{matched} 页由会场参考匹配）；保留 {manual} 页手动确认；{uncertain} 页保留现状，请检查。" + ("\n"+"\n".join(errors[:8]) if errors else "")
        self.run_task("正在参照手动四角匹配会场页面…", work, lambda result: messagebox.showinfo("裁剪完成", result, parent=self))

    def enhance(self, all_recordings=False):
        key = self.selected(self.audio_tree)
        rows = self.records("recordings") if all_recordings else ([self.processor.find("recordings", key)] if key else [])
        if not rows:
            return
        if not messagebox.askyesno("生成增强音频", f"处理 {len(rows)} 段录音，另存增强 WAV。\n原声和 PPT 时间点保留；已有增强版将被重新生成。", parent=self):
            return
        def work(cancel, progress):
            completed = 0
            for i, recording in enumerate(rows):
                if cancel.is_set():
                    break
                self.processor.enhance(recording["id"], progress=lambda p, i=i: progress((i+p)/len(rows)), cancel=cancel)
                completed += 1
            return completed
        self.run_task("正在本机增强音频…", work, lambda count: self.status.set(f"已生成 {count} 段增强音频，请对比回听"))

    def playback_context(self, where):
        if not self.project:
            return None
        if where == "subtitle" and self.transcript_id:
            transcript = self.processor.find("transcripts", self.transcript_id)
            return transcript["recordingId"], transcript.get("source") == "enhanced"
        key = self.selected(self.audio_tree)
        if key:
            recording = self.processor.find("recordings", key)
            return key, self._audio_enhanced_choice and bool(recording.get("enhancement"))
        return None

    def _open_audio(self, recording_id, enhanced, position=None):
        recording = self.processor.find("recordings", recording_id)
        relative = recording.get("enhancement", {}).get("file") if enhanced else recording.get("file")
        if not relative:
            raise ValueError("所选音频不存在，请先生成增强版或选择原声")
        if self._player_recording_id:
            self.playback_positions[self._player_recording_id] = self.player.position_ms
        same_recording = self._player_recording_id == recording_id
        self.player.open(self.project.media_path(relative), preserve_position=same_recording)
        self._player_recording_id, self._player_enhanced = recording_id, enhanced
        if position is not None:
            self.player.seek(position)
        elif not same_recording:
            self.player.seek(self.playback_positions.get(recording_id, 0))
        return recording

    def on_audio_selection(self, event=None):
        if self.busy or self._refreshing:
            return
        key = self.selected(self.audio_tree)
        if self._player_recording_id and key != self._player_recording_id:
            self.stop_audio(reset=False, close=True)
        self.sync_playback_controls()

    def stop_audio(self, reset=True, close=False):
        try:
            if self._player_recording_id:
                rid = self._player_recording_id
                self.playback_positions[rid] = 0 if reset else self.player.position_ms
                if reset:
                    self.player.stop()
                else:
                    self.player.pause()
            if close:
                self.player.close()
                self._player_recording_id = None
        except PlaybackError as error:
            if hasattr(self, "status"):
                self.status.set(str(error))
        if hasattr(self, "audio_playback"):
            self.sync_playback_controls()

    def play_audio(self, enhanced=False):
        key = self.selected(self.audio_tree)
        if not key:
            return
        def play():
            self._audio_enhanced_choice = enhanced
            self._open_audio(key, enhanced)
            self.player.play()
            self.sync_playback_controls()
        self.safe(play)

    def toggle_playback(self, where):
        context = self.playback_context(where)
        if not context or self.busy:
            return
        def toggle():
            rid, enhanced = context
            if self._player_recording_id == rid and self._player_enhanced == enhanced and self.player.is_playing:
                self.player.pause()
            else:
                self._open_audio(rid, enhanced)
                self.player.play()
            self.sync_playback_controls()
        self.safe(toggle)

    def seek_playback(self, where, position_ms):
        context = self.playback_context(where)
        if not context or self.busy:
            return
        def seek():
            rid, enhanced = context
            self._open_audio(rid, enhanced)
            self.player.seek(position_ms)
            self.playback_positions[rid] = int(position_ms)
            if where == "subtitle":
                self.preview_timeline(rid, position_ms)
            self.sync_playback_controls()
        self.safe(seek)

    def sync_playback_controls(self):
        if not hasattr(self, "audio_playback"):
            return
        active_position, playing = 0, False
        if self._player_recording_id:
            active_position = self.player.position_ms
            self.playback_positions[self._player_recording_id] = active_position
            playing = self.player.is_playing
        for where, bar in (("audio", self.audio_playback), ("subtitle", self.subtitle_playback)):
            context = self.playback_context(where)
            if context is None:
                bar.update_state(0, 0, False, "选择一段录音")
                if where == "subtitle":
                    self.preview_timeline(None, 0)
                continue
            rid, enhanced = context
            recording = self.processor.find("recordings", rid)
            active = rid == self._player_recording_id
            pos = active_position if active else self.playback_positions.get(rid, 0)
            duration = self.player.duration_ms if active else recording.get("durationMs", 0)
            title = recording.get("name", "报告录音") + (" · 增强版" if enhanced else " · 原声")
            if active and enhanced != self._player_enhanced:
                title = recording.get("name", "报告录音") + (" · 正在听增强版" if self._player_enhanced else " · 正在听原声")
            bar.update_state(pos, duration, active and playing, title)
            if where == "subtitle":
                self.preview_timeline(rid, pos)
                self.highlight_playing_segment(rid, pos)

    def update_playback(self):
        if self._closing:
            return
        try:
            if not self.busy:
                self.sync_playback_controls()
        except (PlaybackError, ValueError) as error:
            self.status.set("回放未完成：" + str(error))
            try:
                self.player.close()
            except PlaybackError:
                pass
            self._player_recording_id = None
        self.after(150, self.update_playback)

    def preview_timeline(self, recording_id, position_ms):
        self.timeline_recording_id = recording_id
        self.timeline_position_ms = max(0, int(position_ms))
        selected = slide_at(self.project.manifest.get("slides", []), recording_id, position_ms, self.talk_id) if self.project else None
        next_id = selected["id"] if selected else None
        if next_id != self.timeline_slide_id:
            self.timeline_slide_id = next_id
            self.render_timeline_image(force=True)
        elif next_id is None and self._timeline_image_key is None:
            self.render_timeline_image(force=True)

    def render_timeline_image(self, force=False):
        if not hasattr(self, "timeline_canvas"):
            return
        canvas = self.timeline_canvas
        width, height = max(50, canvas.winfo_width()), max(40, canvas.winfo_height())
        slide = next((row for row in self.records("slides") if row.get("id") == self.timeline_slide_id), None)
        if slide is None:
            self.timeline_slide_id = None
            canvas.delete("all")
            self._timeline_photo = None
            self._timeline_image_key = (None, width, height)
            self.timeline_caption.set("该时段尚无已关联的拍摄页面")
            canvas.create_text(width/2, height/2, text="尚无对应 PPT\n按照片关联的录音时间点显示", fill=MUTED, justify="center", width=max(100, width-20))
            return
        crop = slide.get("pptCrop")
        key = (slide["id"], slide.get("rotation", 0), str(crop), width, height)
        if not force and key == self._timeline_image_key:
            return
        self._timeline_image_key = key
        relative = crop["file"] if crop else slide["file"]
        rotation = (slide.get("rotation", 0) - crop["baseRotation"]) % 360 if crop else slide.get("rotation", 0)
        try:
            image = media.read_upright(self.project.media_path(relative), rotation, max_edge=1400)
            image.thumbnail((max(32, width-12), max(32, height-12)), Image.Resampling.LANCZOS)
            self._timeline_photo = ImageTk.PhotoImage(image)
            image.close()
            canvas.delete("all")
            canvas.create_image(width/2, height/2, image=self._timeline_photo)
            self.timeline_caption.set(f"第 {slide.get('order', '?')} 页 · {clock(slide['audioOffsetMs'])}" + (" · 裁剪版" if crop else " · 原图"))
        except Exception as error:
            self.timeline_caption.set("页面预览未完成：" + str(error))

    def highlight_playing_segment(self, recording_id, position_ms):
        if not self.transcript_id:
            return
        transcript = self.processor.find("transcripts", self.transcript_id)
        current = None
        if transcript["recordingId"] == recording_id:
            for index, segment in enumerate(transcript["segments"]):
                if segment["startMs"] <= position_ms < segment["endMs"]:
                    current = str(index)
        if current != self._playing_segment:
            if self._playing_segment and self.sub_tree.exists(self._playing_segment):
                self.sub_tree.item(self._playing_segment, tags=())
            if current is not None and self.sub_tree.exists(current):
                self.sub_tree.item(current, tags=("playing",))
            self._playing_segment = current

    def upload_selected(self):
        if self.busy:
            return
        key = self.selected(self.audio_tree)
        if not key:
            messagebox.showinfo("先选择录音", "请先在音频增强页选择一段报告录音。", parent=self)
            return
        if not is_configured():
            self.safe(lambda: CredentialDialog(self))
            return
        recording = self.processor.find("recordings", key)
        dialog = tk.Toplevel(self)
        dialog.title("上传所选录音至讯飞")
        dialog.geometry("650x450")
        dialog.minsize(600, 420)
        dialog.transient(self)
        box = ttk.Frame(dialog, padding=24)
        box.pack(fill="both", expand=True)
        ttk.Label(box, text="确认生成一版新字幕", style="Title.TLabel").pack(anchor="w")
        ttk.Label(box, text=f"{recording.get('name', '报告录音')} · {clock(recording['durationMs'])}\n仅上传这段音频，使用你的讯飞账号额度或套餐计费。", wraplength=510).pack(anchor="w", pady=15)
        options = ["原始录音（默认）"] + (["增强音频"] if recording.get("enhancement") else [])
        choice = ttk.Combobox(box, values=options, state="readonly")
        choice.current(0)
        choice.pack(fill="x")
        ttk.Label(box, text="若上次上传未收到订单号，请先到讯飞控制台核实，避免重复计费。原声与旧字幕会继续保留。", wraplength=510, style="Muted.TLabel").pack(anchor="w", pady=14)
        def submit():
            enhanced = choice.current() == 1
            dialog.destroy()
            self.tabs.select(self.sub_tab)
            self.run_task("正在上传所选音频至讯飞…", lambda c, p: self.processor.upload(key, enhanced, p, c), lambda r: self.status.set("上传已受理，订单已保存；稍后自动查询字幕"))
        actions = ttk.Frame(box)
        actions.pack(side="bottom", fill="x", before=box.winfo_children()[0], pady=(8, 0))
        ttk.Button(actions, text="确认上传", style="Accent.TButton", command=submit).pack(side="right")
        ttk.Button(actions, text="取消", command=dialog.destroy).pack(side="right", padx=8)
        dialog.grab_set()

    def pending_jobs(self):
        if not self.project:
            return []
        return [(key, job) for key, job in self.project.jobs.items() if isinstance(job, dict) and job.get("type") == "transcription" and job.get("status") == "pending"]

    def query_pending(self):
        jobs = self.pending_jobs()
        if not jobs:
            messagebox.showinfo("暂无待处理订单", "已提交的订单会保存在工作项目里。上传未确认时，请先到讯飞控制台核实。", parent=self)
            return
        def work(cancel, progress):
            for i, (key, job) in enumerate(jobs):
                if cancel.is_set():
                    break
                self.processor.query(key, manual=True, cancel=cancel)
                progress((i+1)/len(jobs))
        self.run_task("正在查询已提交订单…", work)

    def poll_jobs(self):
        if self._closing:
            return
        if self.project and not self.busy and not self.editor_dirty and not self.grab_current() and self.auto_query.get():
            for key, job in sorted(self.pending_jobs(), key=lambda row: row[1].get("lastQueryAt", 0)):
                interval = max(15, min(60, job.get("estimatedMs", 30000)/1000))
                if job.get("queryCount", 0) < 100 and time.time()-job.get("lastQueryAt", 0) >= interval:
                    self.run_task("正在查询讯飞订单…", lambda c, p, key=key: self.processor.query(key, cancel=c), quiet=True)
                    break
        self.after(5000, self.poll_jobs)

    def refresh_subtitles(self):
        rows = sorted(self.records("transcripts"), key=lambda r: str(r.get("createdAt", "")), reverse=True)
        self.subtitle_ids = [r["id"] for r in rows]
        if self.transcript_id not in self.subtitle_ids:
            self.transcript_id = self.subtitle_ids[0] if rows else None
        names = []
        for i, row in enumerate(rows):
            rec = self.processor.find("recordings", row["recordingId"])
            names.append(f"{rec.get('name', '录音')} · {'增强版' if row.get('source') == 'enhanced' else '原声'} · 版本 {len(rows)-i}")
        self.version["values"] = names
        if self.transcript_id:
            self.version.current(self.subtitle_ids.index(self.transcript_id))
        else:
            self.version.set("尚无字幕，请先生成或导入已有字幕")
        self.show_segments()
        jobs = [j for j in self.project.jobs.values() if isinstance(j, dict) and j.get("type") == "transcription" and any(r["id"] == j.get("recordingId") for r in self.records("recordings"))]
        states = {"pending": "云端处理中", "uploading": "正在上传", "complete": "字幕已保存", "failed": "转写未完成", "interrupted": "上传结果待核实"}
        if jobs:
            latest = jobs[-1]
            self.jobs_text.set(f"{states.get(latest.get('status'), '待检查')} · {len(jobs)} 个本地任务 · 点击查看订单与错误详情")
            self.transcription_menu_button.configure(text="转写任务 · 处理中" if latest.get("status") in ("pending", "uploading") else "转写任务")
        else:
            self.jobs_text.set("订单保存在本机，点击查看详情；不会自动重新上传。")

    def show_jobs(self):
        if not self.project:
            return
        dialog = tk.Toplevel(self)
        dialog.title("讯飞订单与处理状态")
        dialog.geometry("720x480")
        dialog.transient(self)
        box = ttk.Frame(dialog, padding=18)
        box.pack(fill="both", expand=True)
        text = tk.Text(box, wrap="word", relief="flat")
        text.pack(fill="both", expand=True)
        for job in self.project.jobs.values():
            if not isinstance(job, dict) or job.get("type") != "transcription":
                continue
            text.insert("end", f"录音：{job.get('recordingId', '')}\n状态：{job.get('status', '')}\n订单号：{job.get('orderId') or '未收到'}\n{job.get('error', '')}\n" + ("自动查询已暂停；可使用“查询待处理订单”继续，无需重新上传。\n" if job.get("queryCount", 0) >= 100 else "") + "\n")
        text.configure(state="disabled")
        ttk.Button(box, text="打开讯飞控制台", command=lambda: webbrowser.open(CONSOLE)).pack(side="left", pady=10)
        ttk.Button(box, text="关闭", command=dialog.destroy).pack(side="right", pady=10)
        dialog.grab_set()

    def select_version(self):
        if self.busy:
            return
        try:
            self.flush_editor()
        except Exception as error:
            messagebox.showerror("请先完成字幕校对", str(error), parent=self)
            if self.transcript_id in self.subtitle_ids:
                self.version.current(self.subtitle_ids.index(self.transcript_id))
            return
        index = self.version.current()
        if index >= 0 and index < len(self.subtitle_ids):
            self.transcript_id = self.subtitle_ids[index]
            self.show_segments()

    def show_segments(self):
        self._playing_segment = None
        selected = self.selected(self.sub_tree)
        self.sub_tree.delete(*self.sub_tree.get_children())
        if self.transcript_id:
            rows = self.processor.find("transcripts", self.transcript_id)["segments"]
            for i, row in enumerate(rows):
                self.sub_tree.insert("", "end", iid=str(i), values=(clock(row["startMs"]), clock(row["endMs"]), row["text"]))
        self.select_existing(self.sub_tree, selected)
        self.load_segment()

    def load_segment(self, user=False):
        if self.busy:
            return
        selected = self.selected(self.sub_tree)
        target = (self.transcript_id, int(selected)) if selected is not None and self.transcript_id else None
        if user and target == self.loaded_segment:
            return
        try:
            self.flush_editor()
        except Exception as error:
            messagebox.showerror("请先完成字幕校对", str(error), parent=self)
            if self.loaded_segment and self.loaded_segment[0] == self.transcript_id:
                self.sub_tree.selection_set(str(self.loaded_segment[1]))
            return
        self.loading_editor = True
        self.segment_text.delete("1.0", "end")
        if selected is None or not self.transcript_id:
            self.start_var.set("")
            self.end_var.set("")
            self.loaded_segment = None
            self.loading_editor = False
            self.segment_text.edit_modified(False)
            self.editor_dirty = False
            return
        row = self.processor.find("transcripts", self.transcript_id)["segments"][int(selected)]
        self.segment_text.insert("1.0", row["text"])
        self.start_var.set(f"{row['startMs']/1000:.3f}")
        self.end_var.set(f"{row['endMs']/1000:.3f}")
        self.loaded_segment = (self.transcript_id, int(selected))
        transcript = self.processor.find("transcripts", self.transcript_id)
        rid = transcript["recordingId"]
        if user or self._player_recording_id is None:
            position = row["startMs"]
            if user and self._player_recording_id == rid:
                self.player.seek(position)
            elif user and self._player_recording_id is not None:
                self.stop_audio(reset=False, close=True)
            self.playback_positions[rid] = position
            self.preview_timeline(rid, position)
        self.loading_editor = False
        self.segment_text.edit_modified(False)
        self.editor_dirty = False

    def text_modified(self, event=None):
        if self.segment_text.edit_modified():
            self.mark_editor_dirty()
            self.segment_text.edit_modified(False)

    def mark_editor_dirty(self, *args):
        if not self.loading_editor and self.loaded_segment and not self.busy:
            self.editor_dirty = True

    def flush_editor(self):
        if not self.editor_dirty or not self.loaded_segment:
            return
        start, end = float(self.start_var.get()), float(self.end_var.get())
        if not math.isfinite(start) or not math.isfinite(end) or min(start, end) < 0:
            raise ValueError("请输入有效的秒数")
        transcript_id, index = self.loaded_segment
        self.processor.edit_segment(transcript_id, index, self.segment_text.get("1.0", "end").strip(), round(start*1000), round(end*1000))
        self.editor_dirty = False

    def save_segment(self):
        selected = self.selected(self.sub_tree)
        if selected is None or not self.transcript_id:
            return
        def save():
            self.editor_dirty = True
            self.flush_editor()
            self.status.set("校对已保存到工作项目")
            self.show_segments()
        self.safe(save)

    def play_segment(self):
        selected = self.selected(self.sub_tree)
        if selected is None or not self.transcript_id or self.busy:
            return
        def play():
            transcript = self.processor.find("transcripts", self.transcript_id)
            segment = transcript["segments"][int(selected)]
            rid = transcript["recordingId"]
            enhanced = transcript.get("source") == "enhanced"
            self._open_audio(rid, enhanced)
            self.player.play(start_ms=max(0, segment["startMs"]-300))
            self.sync_playback_controls()
        self.safe(play)

    def export_subtitle(self, fmt):
        if not self.transcript_id:
            return
        try:
            self.flush_editor()
        except Exception as error:
            messagebox.showerror("请先完成字幕校对", str(error), parent=self)
            return
        path = filedialog.asksaveasfilename(title="导出字幕", defaultextension="."+fmt, initialfile="报告字幕."+fmt, filetypes=[(fmt.upper(), "*."+fmt)])
        if path:
            rows = copy.deepcopy(self.processor.find("transcripts", self.transcript_id)["segments"])
            self.run_task("正在导出字幕…", lambda c, p: Path(path).write_text(getattr(subtitles, "to_"+fmt)(rows), encoding="utf-8"), lambda r: self.status.set("字幕已导出"))

    def export_report(self):
        if not self.project or not self.talk_id:
            return
        talk = self.processor.find("talks", self.talk_id)
        name = "".join(c if c not in '<>:"/\\|?*' and ord(c) >= 32 else "_" for c in talk.get("title", "报告"))[:80]
        path = filedialog.asksaveasfilename(title="导出当前这一场报告", defaultextension=".zip", initialfile=name+"-整理版.zip", filetypes=[("报告 ZIP", "*.zip")])
        if path:
            talk_id = self.talk_id
            self.run_task("正在生成单报告 ZIP 与离线阅读页…", lambda c, p: self.project.export_report(talk_id, path), lambda r: messagebox.showinfo("导出完成", f"已导出当前报告：\n{r}\n\n解压后打开 index.html 阅读，也可导入会记 APP。", parent=self))

    def help(self):
        messagebox.showinfo("使用说明", "1. 导入报告 ZIP，或新建报告记录后粘贴照片（支持资源管理器复制多张）。\n拍摄时间读取EXIF，缺失时标为未记录；可在导入列表移除不需要的照片。\n2. 在 PPT 页自动裁剪，并检查或拖动四角。\n3. 在音频页生成增强版，对比原声。\n4. 在讯飞配置中本机填写三项凭据，然后选择录音生成字幕。\n5. 查询字幕、回听校对，导出当前报告 ZIP。\n\n原始 ZIP、原照片和原录音始终保留。凭据仅存 Windows 凭据管理器；云端订单留在工作项目，不进入导出 ZIP。", parent=self)

    def close(self):
        if self.busy:
            if messagebox.askyesno("取消并退出？", "当前操作仍在执行。取消后等待安全结束再退出；已保存的项目保留。上传中断可能仍被讯飞受理，请先核实订单。", parent=self):
                self._closing = True
                if self.cancel:
                    self.cancel.cancel()
                self.status.set("正在取消并等待操作结束…")
            return
        try:
            self.flush_editor()
        except Exception as error:
            messagebox.showerror("请先完成字幕校对", str(error), parent=self)
            return
        self.stop_audio(reset=False, close=True)
        self.destroy()


def main(project=None, auto_query=True):
    try:
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        pass
    app = App()
    app.auto_query.set(auto_query)
    if project:
        app.after(200, lambda: app.open_project(project))
    app.mainloop()
