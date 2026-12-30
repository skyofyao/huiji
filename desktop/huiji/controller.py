"""Application operations. One GUI worker owns project mutations; originals are read-only."""
from __future__ import annotations

import copy
import datetime as dt
import os
import time
import uuid
from pathlib import Path

from . import media, xfyun
from .archive import hex_id
from .credentials import load_credentials
from .subtitles import validate_segments


def now():
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


class Processor:
    def __init__(self, project):
        self.project = project
        self.use_scene_prior = True
        self._scene_cropper = None

    def find(self, collection, record_id):
        for row in self.project.manifest.get(collection, []):
            if row.get("id") == record_id:
                return row
        raise ValueError("所选记录不存在，请重新打开项目")

    def recover_jobs(self):
        changed = False
        for job in self.project.jobs.values():
            if not isinstance(job, dict) or job.get("type") != "transcription":
                continue
            if job.get("status") == "uploading":
                job["status"] = "pending" if job.get("orderId") and job.get("signatureRandom") else "interrupted"
                job["error"] = "上次上传结果未确认，请先在讯飞控制台核实，避免重复上传计费。" if job["status"] == "interrupted" else "已恢复订单，可以继续查询"
                changed = True
        if changed:
            self.project.save()

    def _install(self, pending, target, mutate):
        """Publish a derivative and metadata together, rolling back on save failure."""
        target.parent.mkdir(parents=True, exist_ok=True)
        backup = target.with_name(target.name + "." + uuid.uuid4().hex + ".previous")
        snapshot = copy.deepcopy(self.project.manifest)
        moved = installed = False
        try:
            if target.exists():
                os.replace(target, backup)
                moved = True
            os.replace(pending, target)
            installed = True
            mutate()
            self.project.manifest["version"] = 3
            self.project.save()
        except Exception:
            self.project.manifest = snapshot
            if installed:
                target.unlink(missing_ok=True)
            if moved:
                os.replace(backup, target)
            raise
        else:
            backup.unlink(missing_ok=True)
        finally:
            pending.unlink(missing_ok=True)

    def enhance(self, recording_id, progress=None, cancel=None):
        recording = self.find("recordings", recording_id)
        relative = f"media/recordings/{hex_id(recording_id)}.enhanced.wav"
        target = self.project.media_path(relative)
        target.parent.mkdir(parents=True, exist_ok=True)
        pending = target.with_name(target.name + "." + uuid.uuid4().hex + ".pending")
        try:
            result = media.enhance_audio(self.project.media_path(recording["file"]), pending, progress=progress, cancel=cancel)
            metadata = {"version": 1, "method": "local-conservative-v1", "createdAt": now(),
                        "frames": int(result["frames"]), "durationMs": int(result["durationMs"]),
                        "warning": result.get("warning", "原声保留；增强无法还原未录到的语音。"), "file": relative}
            self._install(pending, target, lambda: recording.update(enhancement=metadata))
            return metadata
        finally:
            pending.unlink(missing_ok=True)

    def detect_crop(self, slide_id, protect_manual=True):
        if self.use_scene_prior:
            from .scene_crop import SceneCropper
            if self._scene_cropper is None:
                self._scene_cropper = SceneCropper(self.project)
            return self._scene_cropper.detect(slide_id, protect_manual=protect_manual,
                                             exclude_reference_ids=[] if protect_manual else [slide_id])
        slide = self.find("slides", slide_id)
        image = media.read_upright(self.project.media_path(slide["file"]), slide.get("rotation", 0), max_edge=1400)
        try:
            return media.detect_page(image)
        finally:
            image.close()

    def apply_crop(self, slide_id, points, detected=False):
        slide = self.find("slides", slide_id)
        relative = f"media/slides/{hex_id(slide_id)}.ppt.jpg"
        target = self.project.media_path(relative)
        target.parent.mkdir(parents=True, exist_ok=True)
        pending = target.with_name(target.name + "." + uuid.uuid4().hex + ".pending")
        try:
            media.crop_page(self.project.media_path(slide["file"]), pending, slide.get("rotation", 0), points)
            crop = {"version": 1, "points": list(points), "baseRotation": slide.get("rotation", 0),
                    "detected": bool(detected), "updatedAt": now(), "file": relative}
            self._install(pending, target, lambda: slide.update(pptCrop=crop))
            if not detected:
                self._scene_cropper = None
            return crop
        finally:
            pending.unlink(missing_ok=True)

    def restore_crop(self, slide_id):
        slide = self.find("slides", slide_id)
        before = copy.deepcopy(slide.get("pptCrop"))
        slide.pop("pptCrop", None)
        try:
            self.project.save()
            self._scene_cropper = None
        except Exception:
            if before is not None:
                slide["pptCrop"] = before
            raise

    def upload(self, recording_id, enhanced=False, progress=None, cancel=None):
        recording = self.find("recordings", recording_id)
        credentials = load_credentials()
        if credentials is None:
            raise ValueError("请先通过“讯飞配置”将凭据保存在 Windows 凭据管理器")
        if any(j.get("recordingId") == recording_id and j.get("status") in ("uploading", "pending")
               for j in self.project.jobs.values() if isinstance(j, dict)):
            raise ValueError("这段录音已有待处理订单，请查询原订单，避免重复上传。")
        source = recording.get("enhancement", {}).get("file") if enhanced else recording.get("file")
        if not source:
            raise ValueError("所选音频不存在，请先生成增强版或选择原声")
        job_id = str(uuid.uuid4())
        job = {"type": "transcription", "id": job_id, "recordingId": recording_id,
               "source": "enhanced" if enhanced else "original", "status": "uploading", "createdAt": now(),
               "updatedAt": now(), "orderId": "", "signatureRandom": "", "queryCount": 0, "lastQueryAt": 0, "error": ""}
        self.project.jobs[job_id] = job
        try:
            self.project.save()  # Durable intent precedes the only upload attempt.
        except Exception:
            self.project.jobs.pop(job_id, None)  # No network request has been attempted.
            raise
        try:
            result = xfyun.submit(self.project.media_path(source), int(recording["durationMs"]), credentials,
                                  progress=progress, cancel=cancel)
            job.update(status="pending", orderId=result.order_id, signatureRandom=result.signature_random,
                       estimatedMs=result.estimated_ms, updatedAt=now(), error="")
            self.project.save()
        except Exception as error:
            if job.get("orderId") and job.get("signatureRandom"):
                job["status"] = "pending"
                job["error"] = "讯飞已返回订单，但本地保存未完成。请先释放磁盘空间并保存项目，勿重复上传。"
            else:
                job["status"] = "interrupted" if isinstance(error, xfyun.UploadUncertainError) else "failed"
                job["error"] = str(error)
            job["updatedAt"] = now()
            try:
                self.project.save()
            except Exception:
                pass
            raise
        return job

    def query(self, job_id, manual=False, cancel=None):
        job = self.project.jobs[job_id]
        if job.get("status") != "pending":
            return job
        if time.time() - job.get("lastQueryAt", 0) < 15:
            if manual:
                raise ValueError("查询间隔至少 15 秒，请稍后继续")
            return job
        if not manual and job.get("queryCount", 0) >= 100:
            return job
        credentials = load_credentials()
        if credentials is None:
            raise ValueError("请先配置讯飞凭据；已提交订单无需重新上传")
        job.update(lastQueryAt=time.time(), queryCount=job.get("queryCount", 0) + 1)
        self.project.save()
        try:
            cloud = xfyun.Job(job["orderId"], job["signatureRandom"], job.get("estimatedMs", 0))
            result = xfyun.query(cloud, credentials, cancel=cancel)
            if result.status == "complete":
                recording = self.find("recordings", job["recordingId"])
                segments = validate_segments(result.segments)
                if any(s["endMs"] > recording["durationMs"] + 1000 for s in segments):
                    raise ValueError("字幕超过本地录音长度，请在讯飞控制台核对订单，原订单保留。")
                transcript = {"id": job_id, "meetingId": recording["meetingId"], "talkId": recording["talkId"],
                              "recordingId": recording["id"], "provider": "xfyun-file-llm", "source": job["source"],
                              "status": "complete", "createdAt": job["createdAt"], "updatedAt": now(), "segments": segments}
                rows = self.project.manifest.setdefault("transcripts", [])
                rows[:] = [r for r in rows if r["id"] != job_id] + [transcript]
                self.project.manifest["version"] = 3
            job.update(status=result.status, error=result.message, estimatedMs=result.estimated_ms, updatedAt=now())
            self.project.save()
        except Exception as error:
            # Keep the order, including after a failed result parse; no re-upload is triggered.
            if job.get("status") != "complete":
                job["status"] = "pending"
            job.update(error=str(error), updatedAt=now())
            try:
                self.project.save()
            except Exception:
                pass
            raise
        return job

    def edit_segment(self, transcript_id, index, text, start_ms, end_ms):
        transcript = self.find("transcripts", transcript_id)
        before = copy.deepcopy(transcript)
        rows = copy.deepcopy(transcript["segments"])
        rows[index].update(text=text, startMs=start_ms, endMs=end_ms)
        rows = validate_segments(rows)
        limit = self.find("recordings", transcript["recordingId"])["durationMs"] + 1000
        if any(row["endMs"] > limit for row in rows):
            raise ValueError("字幕时间不能超过关联录音的长度")
        transcript.update(segments=rows, updatedAt=now())
        try:
            self.project.save()
        except Exception:
            transcript.clear()
            transcript.update(before)
            raise
