"""Offline v2 protocol fixtures: deliberately no network/paid recognitions."""
import io
import json
from pathlib import Path
import struct
import tempfile
import threading
import unittest
from unittest import mock
import urllib.error
import urllib.parse
import wave

from huiji.credentials import Credentials
from huiji import subtitles, xfyun

TEST_TMP = Path(__file__).resolve().parent.parent / "build-tmp"


def response(status=4, fail=0, result=None):
    return {"code": "000000", "content": {
        "orderInfo": {"status": status, "failType": fail, "originalDuration": 14000},
        "orderResult": result, "taskEstimateTime": 25000}}


def vad(start, end, *words, role="1"):
    st = {"bg": str(start), "ed": str(end), "rl": role,
          "rt": [{"ws": [{"cw": [{"w": word, "wp": "n"}]} for word in words]}]}
    return {"json_1best": json.dumps({"st": st}, ensure_ascii=False)}


class FakeResponse(io.BytesIO):
    def __init__(self, value):
        super().__init__(json.dumps(value, ensure_ascii=False).encode("utf-8"))

    def getcode(self):
        return 200


class XfyunTests(unittest.TestCase):
    def setUp(self):
        self.credentials = Credentials("app-example", "key-example", "secret-example")
        TEST_TMP.mkdir(parents=True, exist_ok=True)
        self.tmp = tempfile.TemporaryDirectory(prefix="xfyun-", dir=TEST_TMP)
        self.addCleanup(self.tmp.cleanup)
        self.wav = Path(self.tmp.name) / "现场 1~.wav"
        with wave.open(str(self.wav), "wb") as audio:
            audio.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
            audio.writeframes(b"\0\0" * 16000)

    def test_known_signature_fixture_and_java_urlencoding(self):
        params = {"b": "2", "a": "1", "empty": "", "null": None, "signature": "ignored"}
        self.assertEqual(xfyun.canonical(params), "a=1&b=2")
        self.assertEqual(xfyun.signature("secret", params), "0Nrzo2wVaw8JsjmGesHcZl4eDk4=")
        params = {"dateTime": "2025-09-08T22:58:29+0800", "fileName": "报告 1.wav"}
        self.assertEqual(xfyun.canonical(params),
                         "dateTime=2025-09-08T22%3A58%3A29%2B0800&fileName=%E6%8A%A5%E5%91%8A+1.wav")
        self.assertEqual(xfyun.canonical({"fileName": "a~*.wav"}), "fileName=a%7E*.wav")

    def test_upload_parameters_and_resumable_nonce(self):
        nonce = "Abcdef1234567890"
        params = xfyun.upload_parameters(self.credentials, "录音.wav", 32044, 1000,
                                         "2025-09-08T22:58:29+0800", nonce)
        for key, expected in {"eng_smoothproc": "false", "eng_colloqproc": "false", "eng_vad_mdn": "1",
                              "language": "autodialect", "roleType": "0", "duration": "1000"}.items():
            self.assertEqual(params[key], expected)
        self.assertNotIn("secret-example", params.values())
        self.assertNotIn("apiSecret", params)
        job = xfyun.parse_upload({"code": "000000", "content": {"orderId": "DKHJQ2020042816200428163809B030D800083",
                                                                 "taskEstimateTime": 128000}}, nonce)
        saved = json.loads(json.dumps(job.to_dict()))
        restored = xfyun.Job.from_dict(saved)
        self.assertEqual(restored.signature_random, nonce)
        self.assertEqual(restored.estimated_ms, 128000)
        self.assertNotIn(nonce, repr(restored))
        with self.assertRaises(xfyun.XfyunError):
            xfyun.Job.from_dict({"orderId": "task"})

    def test_parser_original_words_timestamps_and_result_preference(self):
        result = {"lattice": [vad(880, 1680, "为"), vad(2390, 3640, "喂", "你好", "｡")]}
        parsed = xfyun.parse_query(response(result=json.dumps(result)))
        self.assertEqual(parsed.status, "complete")
        self.assertEqual(parsed.segments[1], {"startMs": 2390, "endMs": 3640,
                                               "text": "喂你好｡", "speaker": "1"})
        result["lattice2"] = [vad(880, 1680, "原始说法")]
        self.assertEqual(xfyun.parse_query(response(result=result)).segments[0]["text"], "原始说法")
        for result in ({}, {"lattice": [vad(20, 5, "错")]}, {"lattice": [vad(13000, 17000, "错")]}):
            with self.assertRaises(xfyun.XfyunError):
                xfyun.parse_query(response(result=result))

    def test_parser_status_and_safe_errors(self):
        for status in (0, 3):
            self.assertEqual(xfyun.parse_query(response(status=status)).status, "pending")
        self.assertEqual(xfyun.parse_query({"code": 100013}).status, "pending")
        self.assertEqual(xfyun.parse_query(response(status=-1, fail=6)).status, "failed")
        for status in (9, 4.5, True, "4"):
            with self.assertRaises(xfyun.XfyunError):
                xfyun.parse_query(response(status=status))
        with self.assertRaises(xfyun.ApiError) as caught:
            xfyun.parse_query({"code": "100009", "descInfo": "secret-example"})
        self.assertNotIn("secret-example", str(caught.exception))

    def test_wav_checks_before_network(self):
        self.assertEqual(xfyun.validate_wav(self.wav, 1000), 32044)
        for duration in (0, 2000, xfyun.MAX_DURATION_MS + 1):
            with self.assertRaises(xfyun.XfyunError):
                xfyun.validate_wav(self.wav, duration)
        data = bytearray(self.wav.read_bytes())
        struct.pack_into("<I", data, 40, 500000)
        broken = self.wav.with_name("broken.wav")
        broken.write_bytes(data)
        with self.assertRaises(xfyun.XfyunError):
            xfyun.validate_wav(broken, 1000)
        cancelled = threading.Event()
        cancelled.set()
        with mock.patch.object(xfyun, "_open") as opened:
            with self.assertRaises(xfyun.CancelledError):
                xfyun.submit(self.wav, 1000, self.credentials, cancel=cancelled)
            opened.assert_not_called()

    def test_streaming_upload_progress_and_query_request(self):
        nonce = "Abcdef1234567890"
        sent = []
        progress = []
        def opened(request, cancel):
            sent.append(request)
            if "/v2/upload?" in request.full_url:
                self.assertEqual(b"".join(request.data), self.wav.read_bytes())
                self.assertEqual(request.get_header("Content-length"), "32044")
                return FakeResponse({"code": "000000", "content": {"orderId": "task-1", "taskEstimateTime": 25000}})
            self.assertEqual(request.data, b"{}")
            return FakeResponse(response(status=3))
        with mock.patch.object(xfyun, "_open", side_effect=opened), mock.patch.object(xfyun, "_nonce", return_value=nonce):
            job = xfyun.submit(self.wav, 1000, self.credentials, progress=progress.append)
            result = xfyun.query(job, self.credentials)
        self.assertEqual(result.status, "pending")
        self.assertEqual(progress[-1], 1.0)
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(sent[-1].full_url).query)
        self.assertEqual(query["signatureRandom"], [nonce])
        self.assertEqual(query["orderId"], ["task-1"])
        self.assertNotIn("secret-example", sent[0].full_url)

    def test_upload_never_retries_and_never_echoes_url(self):
        with mock.patch.object(xfyun, "_open", side_effect=RuntimeError("https://secret-example")) as opened:
            with self.assertRaises(xfyun.UploadUncertainError) as caught:
                xfyun.submit(self.wav, 1000, self.credentials)
            self.assertEqual(opened.call_count, 1)
            self.assertNotIn("secret-example", str(caught.exception))
        with mock.patch.object(xfyun, "_open", return_value=FakeResponse({"code": "100009", "descInfo": "secret-example"})):
            with self.assertRaises(xfyun.ApiError):
                xfyun.submit(self.wav, 1000, self.credentials)
        with mock.patch.object(xfyun, "_open", side_effect=RuntimeError("https://secret-example")):
            with self.assertRaises(xfyun.XfyunError) as caught:
                xfyun.query(xfyun.Job("task", "Abcdef1234567890"), self.credentials)
            self.assertNotIn("secret-example", str(caught.exception))

    def test_subtitle_export_preserves_text_and_clock(self):
        rows = [{"startMs": 880, "endMs": 1680, "text": "为", "speaker": "1"}]
        self.assertEqual(subtitles.to_srt(rows), "1\n00:00:00,880 --> 00:00:01,680\n为\n\n")
        self.assertEqual(subtitles.to_vtt(rows), "WEBVTT\n\n1\n00:00:00.880 --> 00:00:01.680\n为\n\n")
        self.assertEqual(subtitles.to_txt(rows), "为\n")
        rows = [{"startMs": 3600001, "endMs": 3601002, "text": "<tag> & 5\n\nnext", "speaker": ""}]
        vtt = subtitles.to_vtt(rows)
        self.assertIn("01:00:00.001 --> 01:00:01.002\n&lt;tag&gt; &amp; 5\nnext\n\n", vtt)
        for row in ({"startMs": -1, "endMs": 100, "text": "x"},
                    {"startMs": 100, "endMs": 100, "text": "x"},
                    {"startMs": 0, "endMs": 100, "text": "x\0"},
                    {"startMs": 0.5, "endMs": 100, "text": "x"},
                    {"startMs": True, "endMs": 100, "text": "x"}):
            with self.assertRaises(subtitles.SubtitleError):
                subtitles.validate_segments([row])


if __name__ == "__main__":
    unittest.main()
