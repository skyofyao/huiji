"""Official 讯飞录音文件转写大模型 v2 client; no automatic upload retries.

The caller persists Job.to_dict() outside exported meeting archives. Credentials
are passed in memory only, and transport/server errors are never echoed verbatim.
"""
from __future__ import annotations

import base64
from dataclasses import dataclass, field
from datetime import datetime
import hashlib
import hmac
import json
from pathlib import Path
import re
import secrets
import string
import struct
import threading
import urllib.parse
import urllib.request
import wave

from .credentials import Credentials
from .subtitles import validate_segments, SubtitleError

DOCUMENTATION_URL = "https://www.xfyun.cn/doc/spark/asr_llm/Ifasr_llm.html"
CONSOLE_URL = "https://console.xfyun.cn/services/new_lfasr"
ORIGIN = "https://office-api-ist-dx.iflyaisol.com"
MAX_DURATION_MS = 5 * 60 * 60 * 1000
MAX_BYTES = 500_000_000
MIN_QUERY_INTERVAL_MS = 15_000  # Local policy, not a server guarantee.
_MAX_RESPONSE_BYTES = 64 * 1024 * 1024
_ORDER = re.compile(r"[A-Za-z0-9_-]{1,256}\Z")
_NONCE = re.compile(r"[A-Za-z0-9]{16}\Z")


class XfyunError(RuntimeError):
    pass


class ApiError(XfyunError):
    pass


class CancelledError(XfyunError):
    pass


class UploadUncertainError(XfyunError):
    def __init__(self):
        super().__init__("上传中断或未收到有效订单号。讯飞可能已创建任务，请先在讯飞控制台核实，避免重复提交计费。")


class Cancellation:
    """Also compatible with a caller-supplied threading.Event."""
    def __init__(self):
        self._event = threading.Event()
        self._lock = threading.Lock()
        self._response = None

    def cancel(self):
        self._event.set()
        with self._lock:
            response = self._response
        if response is not None:
            try:
                response.close()
            except Exception:
                pass

    def is_cancelled(self):
        return self._event.is_set()

    def is_set(self):
        return self.is_cancelled()

    def _track(self, response):
        with self._lock:
            self._response = response
        if self.is_cancelled() and response is not None:
            response.close()


def _cancelled(cancel):
    return bool(cancel is not None and cancel.is_set())


def _check(cancel):
    if _cancelled(cancel):
        raise CancelledError("操作已取消；已有订单可稍后继续查询")


@dataclass(frozen=True)
class Job:
    order_id: str
    signature_random: str = field(repr=False)
    estimated_ms: int = 0

    def __post_init__(self):
        if not isinstance(self.order_id, str) or not _ORDER.fullmatch(self.order_id):
            raise XfyunError("讯飞返回的订单号无效")
        if not isinstance(self.signature_random, str) or not _NONCE.fullmatch(self.signature_random):
            raise XfyunError("缺少该字幕任务的查询随机串")
        if type(self.estimated_ms) is not int or self.estimated_ms < 0:
            raise XfyunError("字幕任务预计时间无效")

    def to_dict(self):
        return {"orderId": self.order_id, "signatureRandom": self.signature_random,
                "estimatedMs": self.estimated_ms}

    @classmethod
    def from_dict(cls, value):
        if not isinstance(value, dict):
            raise XfyunError("缺少字幕查询任务")
        return cls(value.get("orderId"), value.get("signatureRandom"), value.get("estimatedMs", 0))


@dataclass(frozen=True)
class QueryResult:
    status: str
    segments: list[dict]
    message: str
    estimated_ms: int = 0
    original_duration_ms: int = 0
    expire_time_ms: int = 0


def _encode(value):
    # Match the official Java URLEncoder example, including '*' and '~'.
    return urllib.parse.quote_plus(str(value), safe="*").replace("~", "%7E")


def canonical(params: dict[str, str]) -> str:
    return "&".join(_encode(key) + "=" + _encode(value)
                    for key, value in sorted(params.items())
                    if key != "signature" and value is not None and str(value) != "")


def signature(secret: str, params: dict[str, str]) -> str:
    digest = hmac.new(secret.encode("utf-8"), canonical(params).encode("utf-8"), hashlib.sha1).digest()
    return base64.b64encode(digest).decode("ascii")


def _now():
    return datetime.now().astimezone().strftime("%Y-%m-%dT%H:%M:%S%z")


def _nonce():
    return "".join(secrets.choice(string.ascii_letters + string.digits) for _ in range(16))


def _common(credentials, date, nonce):
    return {"accessKeyId": credentials.api_key, "dateTime": date, "signatureRandom": nonce}


def upload_parameters(credentials: Credentials, name: str, size: int, duration_ms: int,
                      date: str, nonce: str) -> dict[str, str]:
    params = _common(credentials, date, nonce)
    params.update(appId=credentials.app_id, fileName=name, fileSize=str(size),
                  duration=str(duration_ms), durationCheckDisable="false", language="autodialect",
                  audioMode="fileStream", eng_smoothproc="false", eng_colloqproc="false",
                  eng_vad_mdn="1", eng_rlang="0", roleType="0")
    return params


def _success(response):
    code = str(response.get("code", ""))
    if code == "000000":
        return
    message = {
        "000002": "讯飞凭据或服务权限不正确，请确认已开通录音文件转写大模型",
        "100007": "讯飞凭据或服务权限不正确，请确认已开通录音文件转写大模型",
        "100008": "讯飞签名时间过期，请开启 Windows 自动设置日期和时间",
        "100009": "讯飞签名验证失败，请检查 APIKey 和 APISecret 是否属于同一应用",
        "100012": "讯飞请求频率受限，请稍后查询已有订单",
        "100001": "讯飞订单不可用，请到控制台核实订单状态",
        "100004": "讯飞订单不可用，请到控制台核实订单状态",
        "100037": "讯飞订单不可用，请到控制台核实订单状态",
        "100039": "讯飞订单不可用，请到控制台核实订单状态",
    }.get(code, "讯飞未受理此次请求，请检查服务额度、权限和参数")
    if re.fullmatch(r"[0-9]{1,8}", code):
        message += f"（错误码 {code}）"
    # Never echo descInfo: gateways may include signed request URLs/credentials.
    raise ApiError(message)


def _number(value, default=0):
    if value is None:
        return default
    if type(value) is int and value >= 0:
        return value
    if isinstance(value, str) and re.fullmatch(r"[0-9]{1,16}", value):
        return int(value)
    raise XfyunError("讯飞返回的任务时间无效")


def parse_upload(response: dict, nonce: str) -> Job:
    _success(response)
    content = response.get("content")
    if not isinstance(content, dict):
        raise XfyunError("讯飞未返回有效订单号")
    return Job(content.get("orderId"), nonce, _number(content.get("taskEstimateTime")))


def _time_number(value):
    if type(value) is int and 0 <= value <= 999_999_999:
        return value
    if isinstance(value, str) and re.fullmatch(r"[0-9]{1,9}", value):
        return int(value)
    raise XfyunError("讯飞字幕时间无效")


def parse_query(response: dict) -> QueryResult:
    if not isinstance(response, dict):
        raise XfyunError("讯飞返回内容格式无效")
    if str(response.get("code")) == "100013":
        return QueryResult("pending", [], "讯飞仍在转写，请稍后查询", MIN_QUERY_INTERVAL_MS)
    _success(response)
    content = response.get("content")
    info = content.get("orderInfo") if isinstance(content, dict) else None
    if not isinstance(info, dict) or "status" not in info:
        raise XfyunError("讯飞返回的任务状态不完整，请稍后重新查询")
    status, fail = info["status"], info.get("failType", 0)
    if type(status) is not int or type(fail) is not int:
        raise XfyunError("讯飞返回的任务状态无效")
    duration = _number(info.get("originalDuration"))
    estimate = _number(content.get("taskEstimateTime"))
    expire = _number(info.get("expireTime"))
    if status == -1 or (fail != 0 and status == 4):
        message = {
            1: "讯飞接收音频失败，请在控制台核实后决定是否重新提交",
            2: "讯飞无法解码音频", 3: "讯飞语音识别失败", 4: "录音超过讯飞单次最长 5 小时限制",
            5: "讯飞校验音频时长失败", 6: "讯飞判定该音频为静音",
        }.get(fail, "讯飞转写任务失败，请在控制台核实服务状态")
        return QueryResult("failed", [], message, 0, duration, expire)
    if status in (0, 3):
        return QueryResult("pending", [], "讯飞正在转写，可稍后继续查询", estimate, duration, expire)
    if status != 4:
        raise XfyunError("讯飞返回未知任务状态，请在控制台核实")
    try:
        result = content.get("orderResult")
        if isinstance(result, str):
            result = json.loads(result)
        if not isinstance(result, dict):
            raise ValueError()
        lattice = result.get("lattice2", result.get("lattice"))
        if not isinstance(lattice, list) or len(lattice) > 100_000:
            raise ValueError()
        segments = []
        for element in lattice:
            best = element["json_1best"]
            if isinstance(best, str):
                best = json.loads(best)
            st = best["st"]
            begin, end = _time_number(st["bg"]), _time_number(st["ed"])
            words = []
            for result_type in st["rt"]:
                for word in result_type["ws"]:
                    first = word["cw"][0]
                    if first.get("wp") != "g":
                        if not isinstance(first["w"], str):
                            raise ValueError()
                        words.append(first["w"])
            text = "".join(words).strip()
            if not text:
                continue
            if duration > 0 and end > duration + 1000:
                raise XfyunError("讯飞字幕超出了录音时长")
            role = str(st.get("rl", ""))
            if not re.fullmatch(r"[0-9]{1,4}", role):
                role = ""
            segments.append({"startMs": begin, "endMs": end, "text": text, "speaker": role})
        segments = validate_segments(segments)
        message = "转写完成，请校对专业术语和人名" if segments else "转写完成，未识别到可用语音"
        return QueryResult("complete", segments, message, 0, duration, expire)
    except XfyunError:
        raise
    except (ValueError, KeyError, TypeError, IndexError, AttributeError, SubtitleError):
        raise XfyunError("讯飞字幕结构无效，请重新查询；无需重新上传") from None


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _open(request, cancel):
    # Fixed HTTPS host and refused redirects avoid forwarding credentials elsewhere.
    _check(cancel)
    return urllib.request.build_opener(_NoRedirect()).open(request, timeout=60)


def _read_response(response, cancel):
    if isinstance(cancel, Cancellation):
        cancel._track(response)
    try:
        code = response.getcode()
        if not 200 <= code < 300:
            raise XfyunError("讯飞 HTTP 请求失败")
        parts, total = [], 0
        while True:
            _check(cancel)
            block = response.read(65536)
            if not block:
                break
            total += len(block)
            if total > _MAX_RESPONSE_BYTES:
                raise XfyunError("讯飞响应过大")
            parts.append(block)
        _check(cancel)
        try:
            data = json.loads(b"".join(parts).decode("utf-8"))
        except (ValueError, UnicodeError):
            raise XfyunError("讯飞返回的内容格式无效") from None
        if not isinstance(data, dict):
            raise XfyunError("讯飞返回的内容格式无效")
        return data
    finally:
        if isinstance(cancel, Cancellation):
            cancel._track(None)


def validate_wav(path, duration_ms: int):
    path = Path(path)
    if not path.is_file() or path.stat().st_size < 44:
        raise XfyunError("找不到完整录音，请先结束并保存录音")
    size = path.stat().st_size
    if type(duration_ms) is not int or duration_ms <= 0:
        raise XfyunError("录音时长无效")
    if size > MAX_BYTES or duration_ms > MAX_DURATION_MS:
        raise XfyunError("讯飞单个录音需在 5 小时、500MB 以内")
    try:
        with path.open("rb") as stream:
            header = stream.read(12)
            if len(header) != 12 or header[:4] != b"RIFF" or header[8:] != b"WAVE" or struct.unpack_from("<I", header, 4)[0] + 8 != size:
                raise ValueError()
            data_size = 0
            while stream.tell() < size:
                chunk = stream.read(8)
                if len(chunk) != 8:
                    raise ValueError()
                length = struct.unpack_from("<I", chunk, 4)[0]
                if stream.tell() + length + (length & 1) > size:
                    raise ValueError()
                if chunk[:4] == b"data":
                    if data_size:
                        raise ValueError()
                    data_size = length
                stream.seek(length + (length & 1), 1)
        with wave.open(str(path), "rb") as audio:
            if (audio.getnchannels() != 1 or audio.getsampwidth() != 2
                    or audio.getframerate() not in (8000, 16000) or audio.getcomptype() != "NONE"
                    or audio.getnframes() * 2 != data_size):
                raise ValueError()
            actual = audio.getnframes() * 1000 // audio.getframerate()
            if actual <= 0 or abs(actual - duration_ms) > 10:
                raise ValueError()
    except (OSError, ValueError, wave.Error, EOFError, struct.error):
        raise XfyunError("字幕支持完整的单声道 8/16kHz、16bit PCM WAV，且时长必须与记录一致") from None
    return size


class _UploadBody:
    def __init__(self, path, size, cancel, progress):
        self.path, self.size, self.cancel, self.progress = Path(path), size, cancel, progress
        self.started = False

    def __iter__(self):
        _check(self.cancel)
        self.started = True
        count = 0
        with self.path.open("rb") as stream:
            while True:
                _check(self.cancel)
                block = stream.read(65536)
                if not block:
                    break
                count += len(block)
                if count > self.size:
                    raise XfyunError("上传时录音文件发生变化")
                yield block
                if self.progress:
                    self.progress(min(1.0, count / self.size))
        if count != self.size or self.path.stat().st_size != self.size:
            raise XfyunError("上传时录音文件发生变化")


def submit(wav_path, duration_ms: int, credentials: Credentials, *, cancel=None, progress=None) -> Job:
    if not isinstance(credentials, Credentials):
        raise XfyunError("请先配置讯飞凭据")
    size = validate_wav(wav_path, duration_ms)
    _check(cancel)
    nonce = _nonce()
    params = upload_parameters(credentials, Path(wav_path).name, size, duration_ms, _now(), nonce)
    body = _UploadBody(wav_path, size, cancel, progress)
    request = urllib.request.Request(ORIGIN + "/v2/upload?" + canonical(params), data=body,
                                    headers={"Content-Type": "application/octet-stream", "Accept": "application/json",
                                             "Content-Length": str(size), "signature": signature(credentials.api_secret, params)},
                                    method="POST")
    started = False
    try:
        _check(cancel)
        started = True
        with _open(request, cancel) as response:
            result = _read_response(response, cancel)
        return parse_upload(result, nonce)
    except ApiError:
        raise
    except Exception:
        # Even an HTTP failure after transmission may hide an accepted order.
        if started:
            raise UploadUncertainError() from None
        raise XfyunError("无法连接讯飞，请检查网络和 Windows 自动校时") from None


def query(job: Job, credentials: Credentials, *, cancel=None) -> QueryResult:
    if not isinstance(job, Job) or not isinstance(credentials, Credentials):
        raise XfyunError("缺少字幕订单或讯飞配置")
    _check(cancel)
    params = _common(credentials, _now(), job.signature_random)
    params.update(orderId=job.order_id, resultType="transfer")
    request = urllib.request.Request(ORIGIN + "/v2/getResult?" + canonical(params), data=b"{}",
                                    headers={"Content-Type": "application/json", "Accept": "application/json",
                                             "signature": signature(credentials.api_secret, params)}, method="POST")
    try:
        with _open(request, cancel) as response:
            result = _read_response(response, cancel)
    except Exception:
        if _cancelled(cancel):
            raise CancelledError("查询已取消；已有订单可稍后继续查询") from None
        raise XfyunError("无法查询讯飞，请检查网络和 Windows 自动校时；已有订单无需重新上传") from None
    return parse_query(result)
