"""Photo-only report creation and review before importing a clipboard selection."""
from pathlib import Path
import tkinter as tk
from tkinter import ttk, messagebox

from PIL import Image, ImageTk

from . import media
from .photo_import import capture_label, photo_sort_key


class NewReportDialog(tk.Toplevel):
    def __init__(self, app):
        super().__init__(app)
        self.app = app
        self.title("新建报告记录")
        self.transient(app)
        self.resizable(False, False)
        frame = ttk.Frame(self, padding=22)
        frame.pack(fill="both", expand=True)
        ttk.Label(frame, text="新建报告，再把选中的PPT照片粘贴进来", font=("Microsoft YaHei UI", 12, "bold")).grid(row=0, column=0, columnspan=2, pady=(0, 15))
        self.title_var, self.speaker = tk.StringVar(), tk.StringVar()
        self.meeting = tk.StringVar(value="照片整理")
        self.date = tk.StringVar()
        for i, (label, value) in enumerate((("报告题目 *", self.title_var), ("报告人", self.speaker),
                                           ("会议名称", self.meeting), ("会议日期（可留空）", self.date)), 1):
            ttk.Label(frame, text=label).grid(row=i, column=0, sticky="w", pady=6)
            entry = ttk.Entry(frame, textvariable=value, width=38)
            entry.grid(row=i, column=1, padx=(12, 0), pady=6)
            if i == 1:
                entry.focus_set()
        self.join = tk.BooleanVar(value=app.project is not None)
        check = ttk.Checkbutton(frame, text="加入当前会议（保留其他报告）", variable=self.join)
        check.grid(row=5, column=0, columnspan=2, sticky="w", pady=10)
        if not app.project:
            check.state(["disabled"])
        ttk.Label(frame, text="新建会议时日期格式：2026-10-17。没有录音也可以整理、裁剪和导出。",
                  wraplength=470).grid(row=6, column=0, columnspan=2, sticky="w", pady=8)
        buttons = ttk.Frame(frame)
        buttons.grid(row=7, column=0, columnspan=2, sticky="e", pady=(10, 0))
        ttk.Button(buttons, text="取消", command=self.destroy).pack(side="left", padx=8)
        ttk.Button(buttons, text="创建报告", command=self.create, style="Accent.TButton").pack(side="left")
        self.bind("<Return>", lambda e: self.create())
        self.grab_set()

    def create(self):
        if not self.title_var.get().strip():
            messagebox.showinfo("请填写题目", "请填写报告题目。", parent=self)
            return
        values = dict(title=self.title_var.get(), speaker=self.speaker.get(),
                      meeting_title=self.meeting.get(), meeting_date=self.date.get(),
                      project=self.app.project if self.join.get() else None)
        self.destroy()
        self.app.create_report_record(**values)


class PhotoReviewDialog(tk.Toplevel):
    def __init__(self, app, rows, rejected=(), cleanup=None):
        super().__init__(app)
        self.app, self.rows, self.cleanup = app, list(rows), cleanup
        self.title("添加照片到当前报告")
        self.transient(app)
        self.geometry("1000x680")
        self.minsize(780, 540)
        self.protocol("WM_DELETE_WINDOW", self.close)
        frame = ttk.Frame(self, padding=16)
        frame.pack(fill="both", expand=True)
        talk = next(t for t in app.project.manifest["talks"] if t["id"] == app.talk_id)
        ttk.Label(frame, text="添加到：" + talk["title"], font=("Microsoft YaHei UI", 13, "bold")).pack(anchor="w")
        self.sort = tk.BooleanVar(value=True)
        ttk.Checkbutton(frame, text="本次图片按EXIF记录的本地时间排列；无时间的保留选择顺序并排在末尾",
                        variable=self.sort, command=self.populate).pack(anchor="w", pady=8)
        listing = ttk.Frame(frame)
        listing.pack(fill="both", expand=True)
        self.tree = ttk.Treeview(listing, columns=("name", "time"), show="headings", height=8, selectmode="extended")
        self.tree.heading("name", text="照片名称")
        self.tree.heading("time", text="拍摄时间 / 时间来源")
        self.tree.column("name", width=350)
        self.tree.column("time", width=380)
        scroll = ttk.Scrollbar(listing, command=self.tree.yview)
        self.tree.configure(yscrollcommand=scroll.set)
        self.tree.pack(side="left", fill="both", expand=True)
        scroll.pack(side="right", fill="y")
        self.tree.bind("<<TreeviewSelect>>", self.preview)
        self.canvas = tk.Canvas(frame, height=170, background="#e8eee6", highlightthickness=0)
        self.canvas.pack(fill="x", pady=8)
        self.canvas.bind("<Configure>", self.preview)
        self.info = tk.StringVar()
        ttk.Label(frame, textvariable=self.info, wraplength=900).pack(anchor="w")
        ttk.Label(frame, text="只复制原图到工作项目。缺少EXIF时明确标为未记录，不采用文件修改时间；截图通常没有拍摄时间。",
                  wraplength=900).pack(anchor="w", pady=6)
        if rejected:
            ttk.Label(frame, text="未读取：" + "；".join(rejected[:5]), wraplength=900).pack(anchor="w")
        buttons = ttk.Frame(frame)
        # Reserve the action bar before the expanding list so smaller/high-DPI
        # windows can never clip the only way to confirm the import.
        buttons.pack(side="bottom", fill="x", pady=(8, 0), before=frame.winfo_children()[0])
        ttk.Button(buttons, text="移除所选（不删除原文件）", command=self.remove).pack(side="left")
        ttk.Button(buttons, text="取消", command=self.close).pack(side="right")
        self.add_button = ttk.Button(buttons, text="将列表图片加入报告", style="Accent.TButton", command=self.commit)
        self.add_button.pack(side="right", padx=8)
        self.populate()
        self.grab_set()

    def ordered(self):
        return sorted(self.rows, key=photo_sort_key) if self.sort.get() else list(self.rows)

    def populate(self):
        self.tree.delete(*self.tree.get_children())
        for row in self.ordered():
            self.tree.insert("", "end", iid=str(self.rows.index(row)), values=(row["filename"], capture_label(row)))
        self.info.set(f"列表共 {len(self.rows)} 张；可Ctrl / Shift多选后移除，再加入报告。")
        self.add_button.state(["!disabled"] if self.rows else ["disabled"])
        children = self.tree.get_children()
        if children:
            self.tree.selection_set(children[0])
        self.preview()

    def preview(self, event=None):
        selected = self.tree.selection()
        self.canvas.delete("all")
        if not selected:
            return
        row = self.rows[int(selected[0])]
        try:
            image = media.read_upright(row["path"], max_edge=1000)
            image.thumbnail((max(100, self.canvas.winfo_width()-15), 165), Image.Resampling.LANCZOS)
            self.photo = ImageTk.PhotoImage(image, master=self)
            image.close()
            self.canvas.create_image(self.canvas.winfo_width()/2, 85, image=self.photo)
        except Exception:
            self.canvas.create_text(12, 12, anchor="nw", text="预览不可用")

    def remove(self):
        for i in sorted((int(x) for x in self.tree.selection()), reverse=True):
            self.rows.pop(i)
        self.populate()

    def commit(self):
        rows, cleanup = self.ordered(), self.cleanup
        self.cleanup = None
        self.destroy()
        self.app.import_photo_rows(rows, cleanup)

    def close(self):
        if self.cleanup:
            self.cleanup()
        self.destroy()
