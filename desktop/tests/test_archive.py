import base64
import copy
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
import zipfile

from huiji.archive import (ArchiveError, Project, _write_stored_zip, crop_path, enhanced_path,
                           hex_id, media_path, render_reader, subtitle_path, subtitle_text,
                           validate_manifest)


AT = "2026-10-19T02:00:00.123456789Z"
PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aKp8AAAAASUVORK5CYII=")
JPG = base64.b64decode("/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAMABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDwOONXSZmmjjKJuVWDZkO4DauARnBJ5wMKec4BjoooA//Z")


def wav(frames=16000, value=0):
    data = struct.pack("<h", value) * frames
    return struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF",36+len(data),b"WAVE",b"fmt ",16,1,1,16000,32000,2,16,b"data",len(data)) + data


def fixture(version=1, derived=False):
    meeting = {"id":"meeting-a","title":"真实会议测试","date":"2026-10-19","location":"会场","createdAt":AT,"updatedAt":AT}
    talk = {"id":"talk-a","meetingId":"meeting-a","title":"报告甲","speaker":"讲者","tags":"测试","notes":"保留原笔记 <script>alert(1)</script>","createdAt":AT}
    r = {"id":"recording-a","meetingId":"meeting-a","talkId":"talk-a","name":"原始录音","mime":"audio/wav","startedAt":AT,"endedAt":AT,"durationMs":1000,"status":"complete","chunkCount":1,"sampleRate":16000,"channels":1,"bitsPerSample":16,"frames":16000,
         "timingVersion":2,"timingClock":"utc_boottime_frames","persistedMs":1000,"elapsedMs":1000,
         "segments":[{"baseFrame":0,"frames":16000,"anchorFrame":0,"startBootTimeNs":"9876543210123456","endBootTimeNs":"9876544210123456","anchorBootTimeNs":"9876543210123456","timestampSource":"audio_hardware_boottime","clockDiscontinuity":False,"wallClockAnchors":[{"bootTimeNs":"9876543210123456","epochMs":1792375200123,"frame":0}]}],
         "events":[{"type":"stop","reason":"用户结束","at":AT,"bootTimeNs":"9876544210123456","offsetMs":1000}]}
    s = {"id":"slide-中文","meetingId":"meeting-a","talkId":"talk-a","createdAt":AT,"capturedAt":AT,"filename":"PPT照片.png","mime":"image/png","note":"页面备注","important":True,"question":False,"order":1,"rotation":90,"source":"camera","recordingId":"recording-a","audioOffsetMs":250,"captureBootTimeNs":"9876543460123456","alignmentSource":"sensor_timestamp",
         "captureTime":{"captureEpochMs":1792375200373,"precisionMs":1,"source":"exif_original_with_offset","confidence":"high","container":"png_exif","dateTimeOriginal":"2026:10:19 10:00:00","subSecTimeOriginal":"373","offsetTimeOriginal":"+08:00","mediaStoreDateTakenMs":1792375200373,"warning":"","reason":"ok"},
         "timeMatch":{"matched":True,"recordingId":"recording-a","audioOffsetMs":250,"precisionMs":1,"reason":"matched","warning":""}}
    r["file"] = media_path("recordings",r); s["file"] = media_path("slides",s)
    m = {"format":"meeting-capture","version":version,"meeting":meeting,"talks":[talk],"recordings":[r],"slides":[s],"marks":[]}
    files = {r["file"]:wav(), s["file"]:PNG}
    if version >= 2: m["videos"] = []
    if derived:
        m["version"] = 3
        r["enhancement"] = {"version":1,"method":"local-conservative-v1","createdAt":AT,"frames":16000,"durationMs":1000,"warning":"保留原声；仅减轻稳定底噪","file":enhanced_path(r["id"])}
        s["pptCrop"] = {"version":1,"points":[.1,.1,.9,.15,.85,.9,.15,.8],"baseRotation":90,"detected":True,"updatedAt":AT,"file":crop_path(s["id"])}
        tr = {"id":"subtitle-a","meetingId":"meeting-a","talkId":"talk-a","recordingId":"recording-a","provider":"xfyun-file-llm","source":"enhanced","status":"complete","createdAt":AT,"updatedAt":AT,
              "segments":[{"startMs":100,"endMs":900,"text":"字幕 <模型> & 内容\n第二行","speaker":"1"}],"files":{f:subtitle_path("subtitle-a",f) for f in ("srt","vtt","txt")}}
        m["transcripts"] = [tr]
        files.update({r["enhancement"]["file"]:wav(value=100),s["pptCrop"]["file"]:JPG})
        files.update({path:subtitle_text(tr["segments"],fmt).encode("utf-8") for fmt,path in tr["files"].items()})
    files.update({"manifest.json":json.dumps(m,ensure_ascii=False).encode("utf-8"),"summary.md":b"summary", "index.html":b"<script>throw 'NEVER EXECUTE IMPORT HTML'</script>"})
    return m, files


def write_fixture(path, manifest=None, files=None):
    if files is None: _, files = fixture()
    files = dict(files)
    if manifest is not None: files["manifest.json"] = json.dumps(manifest,ensure_ascii=False).encode("utf-8")
    _write_stored_zip(path,list(files.items()))
    return path


class ArchiveTests(unittest.TestCase):
    def setUp(self):
        work = Path(__file__).resolve().parents[1] / "build-tmp"
        work.mkdir(exist_ok=True)
        self.tmp = tempfile.TemporaryDirectory(dir=work)
        self.root = Path(self.tmp.name)

    def tearDown(self): self.tmp.cleanup()

    def make_project(self, version=1, derived=False):
        m, files = fixture(version,derived)
        source = write_fixture(self.root/"input.zip",m,files)
        return Project.import_zip(source,self.root/"projects")

    def test_v1_import_save_export_readback_preserves_original_bytes_and_timing(self):
        p = self.make_project()
        before = (self.root/"input.zip").read_bytes()
        p.manifest["meeting"]["extensions"] = {"futureFlags":[True,"keep",42]}
        p.save()
        q = Project.load(p.root)
        self.assertEqual(q.manifest["meeting"]["extensions"],{"futureFlags":[True,"keep",42]})
        output = q.export_report("talk-a",self.root/"output.zip")
        with zipfile.ZipFile(output) as z:
            m = json.loads(z.read("manifest.json"))
            self.assertEqual(m["version"],3)
            self.assertEqual(len(m["talks"]),1)
            for kind in ("slides","recordings"):
                original = fixture()[0][kind][0]
                self.assertEqual(z.read(original["file"]),fixture()[1][original["file"]])
            self.assertEqual(m["recordings"][0]["segments"],fixture()[0]["recordings"][0]["segments"])
            self.assertEqual(m["slides"][0]["captureTime"],fixture()[0]["slides"][0]["captureTime"])
            self.assertTrue(all(i.flag_bits==0x800 and i.compress_type==0 for i in z.infolist()))
        r = Project.import_zip(output,self.root/"roundtrip")
        self.assertEqual(r.manifest["slides"][0]["audioOffsetMs"],250)
        self.assertEqual((self.root/"input.zip").read_bytes(),before)

    def test_v2_import_and_report_isolation(self):
        m, files = fixture(2)
        m["talks"].append({**m["talks"][0],"id":"talk-other","title":"不能混入的报告"})
        other = {**m["slides"][0],"id":"other-slide","talkId":"talk-other","recordingId":None,"audioOffsetMs":None}
        other.pop("timeMatch"); other["file"] = media_path("slides",other)
        m["slides"].append(other); files[other["file"]] = PNG
        p = Project.import_zip(write_fixture(self.root/"input.zip",m,files),self.root/"projects")
        with zipfile.ZipFile(p.export_report("talk-a",self.root/"single.zip")) as z:
            got = json.loads(z.read("manifest.json"))
            self.assertEqual(len(got["talks"]),1); self.assertEqual(len(got["slides"]),1)
            self.assertNotIn(other["file"],z.namelist())
            self.assertNotIn("不能混入的报告",z.read("summary.md").decode())

    def test_v3_derivatives_and_subtitles_roundtrip(self):
        p = self.make_project(3,True)
        output = p.export_report("talk-a",self.root/"processed.zip")
        q = Project.import_zip(output,self.root/"again")
        self.assertEqual(q.manifest["transcripts"][0]["segments"],p.manifest["transcripts"][0]["segments"])
        self.assertEqual(q.manifest["slides"][0]["pptCrop"]["baseRotation"],90)
        self.assertEqual(q.media_path(q.manifest["recordings"][0]["enhancement"]).read_bytes(),wav(value=100))

    def test_save_complete_subtitle_without_preexisting_subtitle_files(self):
        p = self.make_project()
        tr = copy.deepcopy(fixture(3,True)[0]["transcripts"][0]); tr.pop("files"); tr["source"]="original"
        p.manifest["transcripts"].append(tr); p.save()
        q = Project.load(p.root)
        self.assertFalse((q.root/subtitle_path(tr["id"],"srt")).exists())
        with zipfile.ZipFile(q.export_report("talk-a",self.root/"sub.zip")) as z:
            self.assertIn("字幕",z.read(subtitle_path(tr["id"],"srt")).decode())

    def test_secrets_and_cloud_jobs_never_enter_export(self):
        p = self.make_project()
        p.manifest["meeting"]["extensions"]={"apiKey":"PRIVATE_API_KEY","APISecret":"PRIVATE_API_SECRET","AppID":"PRIVATE_APP","keep":"yes"}
        tr = copy.deepcopy(fixture(3,True)[0]["transcripts"][0]); tr["source"]="original"
        tr.update(orderId="PRIVATE_COMPLETE_ORDER",signatureRandom="PRIVATE_NONCE",apiSecret="PRIVATE_KEY")
        pending = {**tr,"id":"pending-transcript","status":"pending","orderId":"PRIVATE_PENDING_ORDER"}
        p.manifest["transcripts"] += [tr,pending]
        p.jobs={"job-a":{"recordingId":"recording-a","status":"pending","orderId":"LOCAL_ONLY_ORDER","signatureRandom":"LOCAL_ONLY_NONCE","credentials":{"apiSecret":"DO_NOT_SAVE"}}}
        p.save()
        saved=(p.root/"project.json").read_text("utf-8")
        self.assertIn("LOCAL_ONLY_ORDER",saved); self.assertNotIn("DO_NOT_SAVE",saved)
        output=p.export_report("talk-a",self.root/"safe.zip")
        with zipfile.ZipFile(output) as z:
            data=b"".join(z.read(i) for i in z.namelist())
            self.assertNotIn(b"PRIVATE_",data); self.assertNotIn(b"LOCAL_ONLY_",data)
            self.assertEqual(len(json.loads(z.read("manifest.json"))["transcripts"]),1)

    def test_existing_output_and_source_cannot_be_overwritten(self):
        p = self.make_project(); before=(self.root/"input.zip").read_bytes()
        with self.assertRaises(ArchiveError): p.export_report("talk-a",self.root/"input.zip")
        self.assertEqual((self.root/"input.zip").read_bytes(),before)
        target=self.root/"exists.zip";target.write_bytes(b"keep")
        with self.assertRaises(ArchiveError):p.export_report("talk-a",target)
        self.assertEqual(target.read_bytes(),b"keep")

    def test_modified_original_blocks_export(self):
        p=self.make_project(); path=p.media_path(p.manifest["recordings"][0]);path.write_bytes(wav(value=1))
        with self.assertRaisesRegex(ArchiveError,"原始媒体"):p.export_report("talk-a",self.root/"bad.zip")
        self.assertFalse((self.root/"bad.zip").exists())

    def test_invalid_crop_wave_and_subtitle_are_rejected(self):
        for variant in ("crop","wave","subtitle"):
            with self.subTest(variant=variant):
                m,files=fixture(3,True)
                if variant=="crop":m["slides"][0]["pptCrop"]["points"]=[0,0,1,1,0,1,1,0]
                elif variant=="wave":files[enhanced_path("recording-a")]=wav(frames=15000)
                else:files[subtitle_path("subtitle-a","srt")]=b"not the manifest"
                target=self.root/(variant+".zip");write_fixture(target,m,files)
                with self.assertRaises(ArchiveError):Project.import_zip(target,self.root/"projects")

    def test_crc_corruption_rejected_without_partial_project(self):
        m,files=fixture();target=write_fixture(self.root/"corrupt.zip",m,files)
        with zipfile.ZipFile(target) as z:info=z.getinfo(m["recordings"][0]["file"])
        content=bytearray(target.read_bytes());content[info.header_offset+30+len(info.filename)+70]^=255;target.write_bytes(content)
        with self.assertRaises(ArchiveError):Project.import_zip(target,self.root/"projects")
        self.assertEqual(list((self.root/"projects").iterdir()),[])

    def test_traversal_duplicates_undeclared_and_wrong_reference_rejected(self):
        for label in ("traversal","duplicates","undeclared","reference","casecollision"):
            m,files=fixture();target=self.root/(label+".zip")
            if label=="reference":m["slides"][0]["recordingId"]="missing"
            if label=="undeclared":files["secrets.env"]=b"not allowed"
            if label in ("traversal","duplicates","casecollision"):
                with zipfile.ZipFile(target,"w",zipfile.ZIP_STORED) as z:
                    for n,c in files.items():z.writestr(n,c)
                    z.writestr("../escape" if label=="traversal" else "manifest.json" if label=="duplicates" else "MANIFEST.JSON",b"bad")
            else:write_fixture(target,m,files)
            with self.subTest(label=label),self.assertRaises(ArchiveError):Project.import_zip(target,self.root/"projects")
        self.assertFalse((self.root/"escape").exists())

    def test_reader_has_safe_literal_data_and_offline_media_controls(self):
        m,_=fixture(3,True);m["meeting"]["title"]="</script><script>alert(7)</script>"
        content=render_reader(validate_manifest(m))
        self.assertNotIn('"title":"</script>',content)
        self.assertIn('\\u003c/script>',content)
        self.assertIn("播放增强音频",content);self.assertIn("回听此页",content)
        self.assertIn("baseRotation",content);self.assertIn("connect-src 'none'",content)

    def test_subtitle_bytes_match_android_format(self):
        s=[{"startMs":1,"endMs":1234,"text":"<文字> &\n\n继续","speaker":""}]
        self.assertEqual(subtitle_text(s,"srt"),"1\n00:00:00,001 --> 00:00:01,234\n<文字> &\n继续\n\n")
        self.assertEqual(subtitle_text(s,"vtt"),"WEBVTT\n\n1\n00:00:00.001 --> 00:00:01.234\n&lt;文字&gt; &amp;\n继续\n\n")


if __name__ == "__main__":unittest.main()
