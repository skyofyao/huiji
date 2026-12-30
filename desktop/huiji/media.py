"""Local, non-destructive media cleanup for meeting archives.

Heavy media libraries are imported only by the functions that need them.  This
allows archive inspection/export and the credentials dialog to run independently
of NumPy, Pillow, and OpenCV being installed.
"""
from __future__ import annotations

import math
import os
from pathlib import Path
import struct


AUDIO_METHOD = "local-conservative-v1"
AUDIO_WARNING = (
    "本机保守增强只减轻低频和稳定底噪，不能恢复未录到的人声或消除会场回响；"
    "原录音及采样时间轴已保留。转写通常建议先使用原录音。"
)
_RATE, _SIZE, _HOP = 16000, 512, 256
_FLOOR_GAIN, _CEILING = 0.45, 0.95


class MediaError(ValueError):
    """A media input is unsupported, incomplete, or cannot be safely processed."""


class ProcessingCancelled(MediaError):
    pass


def _np():
    try:
        import numpy
    except ImportError as exc:
        raise MediaError("音频增强需要 NumPy，请使用工具附带的运行环境。") from exc
    return numpy


def _pillow():
    try:
        from PIL import Image, ImageOps
    except ImportError as exc:
        raise MediaError("PPT 裁剪需要 Pillow，请使用工具附带的运行环境。") from exc
    return Image, ImageOps


def _cv():
    try:
        import cv2
    except ImportError as exc:
        raise MediaError("PPT 自动识别需要 OpenCV，请使用工具附带的运行环境。") from exc
    return cv2


def _cancelled(cancel):
    if cancel is not None:
        flag = cancel.is_set() if hasattr(cancel, "is_set") else cancel()
        if flag:
            raise ProcessingCancelled("处理已取消，原始文件未修改。")


def _wav_header(path):
    """Accept the canonical, finalized PCM WAV files written by the Android app."""
    with open(path, "rb") as source:
        head = source.read(44)
        size = os.fstat(source.fileno()).st_size
    if len(head) != 44:
        raise MediaError("WAV 录音文件头不完整。")
    riff, length, wave, fmt, fmt_len, codec, channels, rate, byte_rate, align, bits, data, data_size = struct.unpack(
        "<4sI4s4sIHHIIHH4sI", head
    )
    if (riff, wave, fmt, fmt_len, codec, channels, rate, byte_rate, align, bits, data) != (
        b"RIFF", b"WAVE", b"fmt ", 16, 1, 1, _RATE, _RATE * 2, 2, 16, b"data"
    ):
        raise MediaError("增强仅支持 APP 的 16 kHz 单声道 16 位 PCM WAV 原录音。")
    if data_size % 2 or data_size > 0xFFFFFFFF - 36 or length != data_size + 36 or size != data_size + 44:
        raise MediaError("WAV 长度不一致，请先在 APP 中结束录音并重新导出。")
    return head, data_size // 2, size


def _audio_pass(source, frames, output, gain, progress, cancel, phase):
    """One streaming, fixed-memory STFT pass. Never pad or trim the sample clock."""
    np = _np()
    window = np.sin(np.pi * (np.arange(_SIZE) + 0.5) / _SIZE)
    buf = np.zeros(_SIZE, dtype=np.float64)
    overlap = np.zeros(_SIZE, dtype=np.float64)
    weights = np.zeros(_SIZE, dtype=np.float64)
    noise = np.zeros(_SIZE // 2 + 1, dtype=np.float64)
    minimum = np.full(_SIZE // 2 + 1, np.inf, dtype=np.float64)
    smooth = np.ones(_SIZE // 2 + 1, dtype=np.float64)
    omega = 2 * math.pi * 90 / _RATE
    cosine, alpha = math.cos(omega), math.sin(omega) / math.sqrt(2)
    a0 = 1 + alpha
    b0, b1, b2 = (1 + cosine) / (2 * a0), -(1 + cosine) / a0, (1 + cosine) / (2 * a0)
    a1, a2 = -2 * cosine / a0, (1 - alpha) / a0
    x1 = x2 = y1 = y2 = 0.0
    peak, squares, written, read, noise_frames = 0.0, 0.0, 0, 0, 0

    with open(source, "rb") as stream:
        stream.seek(44)

        def fill(count):
            nonlocal x1, x2, y1, y2, read
            if not count:
                return
            block = stream.read(count * 2)
            if len(block) != count * 2:
                raise MediaError("原录音在增强期间发生变化。")
            # State continues over every block; high-pass introduces no frame shift.
            values = np.frombuffer(block, dtype="<i2").tolist()
            for i, pcm in enumerate(values):
                x = pcm / 32768.0
                y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                buf[_HOP + i] = y
                x2, x1, y2, y1 = x1, x, y1, y
            read += count

        fill(min(_HOP, frames))
        for index, start in enumerate(range(-_HOP, frames, _HOP)):
            _cancelled(cancel)
            spectrum = np.fft.rfft(buf * window)
            power = spectrum.real * spectrum.real + spectrum.imag * spectrum.imag
            np.minimum(minimum, power, out=minimum)
            target = np.sqrt(np.maximum(_FLOOR_GAIN ** 2, 1 - 1.2 * noise / (power + 1e-18)))
            smooth *= 0.7
            smooth += 0.3 * target
            spectrum *= smooth
            noise_frames += 1
            if noise_frames == 63:
                candidate = minimum * 0.75
                noise = np.where(noise == 0, candidate, 0.7 * noise + 0.3 * candidate)
                minimum.fill(np.inf)
                noise_frames = 0
            overlap += np.fft.irfft(spectrum, n=_SIZE) * window
            weights += window * window
            lo, hi = max(0, -start), min(_HOP, frames - start)
            if hi > lo:
                values = overlap[lo:hi] / weights[lo:hi]
                if not np.isfinite(values).all():
                    raise MediaError("增强计算出现无效值。")
                peak = max(peak, float(np.max(np.abs(values))))
                squares += float(np.dot(values, values))
                written += len(values)
                if output is not None:
                    pcm = np.rint(np.clip(values * gain, -_CEILING, _CEILING) * 32767).astype("<i2")
                    output.write(pcm.tobytes())
            buf[:_HOP] = buf[_HOP:]
            overlap[:_HOP] = overlap[_HOP:]
            weights[:_HOP] = weights[_HOP:]
            buf[_HOP:] = 0
            overlap[_HOP:] = 0
            weights[_HOP:] = 0
            fill(min(_HOP, frames - read))
            if progress is not None and index % 64 == 0:
                progress((phase + (written / frames if frames else 1.0)) / 2)
        if read != frames or written != frames or stream.read(1):
            raise MediaError("增强后的采样数不一致，原录音可能尚未保存完成。")
    return peak, squares, written


def enhance_audio(source, pending, progress=None, cancel=None):
    """Create a conservative enhanced WAV without changing frames, rate or source.

    ``pending`` must not exist. ``progress`` receives a float in 0..1 on the
    calling worker thread. ``cancel`` may be threading.Event or a zero-argument
    callable. A failed/cancelled operation removes only its own incomplete file.
    The caller commits this completed file and archive metadata together.
    """
    source, pending = Path(source).resolve(), Path(pending).resolve()
    if source == pending:
        raise MediaError("增强音频必须另存，不能覆盖原录音。")
    header, frames, length = _wav_header(source)
    stat = source.stat()
    original_identity = (stat.st_size, stat.st_mtime_ns, stat.st_ino)
    _cancelled(cancel)
    created, complete = False, False
    try:
        with pending.open("xb") as output:
            created = True
            peak, squares, count = _audio_pass(source, frames, None, 1.0, progress, cancel, 0)
            current = source.stat()
            if (current.st_size, current.st_mtime_ns, current.st_ino) != original_identity or _wav_header(source)[0] != header:
                raise MediaError("原录音在增强期间发生变化，请结束录音后重试。")
            rms = math.sqrt(squares / count) if count else 0.0
            gain = 1.0 if rms < 0.0003 else min(3.0, 0.10 / rms)
            if peak:
                gain = min(gain, _CEILING / peak)
            output.write(header)
            _, _, written = _audio_pass(source, frames, output, gain, progress, cancel, 1)
            _cancelled(cancel)
            output.flush()
            os.fsync(output.fileno())
        current = source.stat()
        if (current.st_size, current.st_mtime_ns, current.st_ino) != original_identity or _wav_header(source)[0] != header:
            raise MediaError("原录音在增强期间发生变化，请重试。")
        if written != frames or pending.stat().st_size != length:
            raise MediaError("增强音频文件不完整。")
        if progress is not None:
            progress(1.0)
        complete = True
        warning = ("这段录音接近静音，未强行放大底噪。" if rms < 0.0003 else "") + AUDIO_WARNING
        return {"version": 1, "method": AUDIO_METHOD, "frames": frames,
                "durationMs": frames * 1000 // _RATE, "warning": warning}
    finally:
        if created and not complete:
            pending.unlink(missing_ok=True)


def _rotation(rotation):
    if isinstance(rotation, bool) or not isinstance(rotation, (int, float)) or not math.isfinite(rotation) or rotation % 90:
        raise MediaError("照片旋转角度必须为 90° 的整数倍。")
    return int(rotation) % 360


def read_upright(path, rotation=0, max_edge=2400):
    """Return RGB pixels with EXIF orientation and clockwise slide rotation baked in.

    Corner coordinates always refer to this upright image, never the raw EXIF
    pixel layout. The returned image is independent of the opened file handle.
    """
    Image, ImageOps = _pillow()
    degrees = _rotation(rotation)
    if isinstance(max_edge, bool) or not isinstance(max_edge, (int, float)) or not math.isfinite(max_edge):
        raise MediaError("图片预览尺寸无效。")
    max_edge = max(32, min(2400, int(max_edge)))
    try:
        with Image.open(path) as opened:
            if opened.width > 50000 or opened.height > 50000 or opened.width * opened.height > 100_000_000:
                raise MediaError("图片过大，暂时无法安全解码。")
            # JPEG draft decoding reduces peak memory before full-size conversion.
            opened.draft("RGB", (max_edge * 2, max_edge * 2))
            image = ImageOps.exif_transpose(opened)
            if image.mode in ("RGBA", "LA") or "transparency" in image.info:
                rgba = image.convert("RGBA")
                image = Image.new("RGB", rgba.size, "white")
                image.paste(rgba, mask=rgba.getchannel("A"))
            else:
                image = image.convert("RGB")
            if degrees:
                image = image.rotate(-degrees, expand=True)
            image.thumbnail((max_edge, max_edge), Image.Resampling.LANCZOS)
            return image.copy()
    except (OSError, Image.DecompressionBombError) as exc:
        raise MediaError("无法读取原始照片或照片文件不完整。") from exc


def _points(points):
    if not isinstance(points, (list, tuple)) or len(points) != 8:
        raise MediaError("请依次提供左上、右上、右下、左下四个角。")
    try:
        values = [float(x) for x in points]
    except (ValueError, TypeError, OverflowError) as exc:
        raise MediaError("PPT 四角坐标无效。") from exc
    if not all(math.isfinite(x) and 0 <= x <= 1 for x in values):
        raise MediaError("PPT 四角必须位于照片范围内。")
    return values


def valid_points(points, min_area=0.01):
    """Validate clockwise TL, TR, BR, BL points without silently reordering them."""
    try:
        p = _points(points)
    except MediaError:
        return False
    area = 0.0
    for i in range(4):
        j, k = (i + 1) % 4, (i + 2) % 4
        ax, ay = p[j * 2] - p[i * 2], p[j * 2 + 1] - p[i * 2 + 1]
        bx, by = p[k * 2] - p[j * 2], p[k * 2 + 1] - p[j * 2 + 1]
        if ax * by - ay * bx < 0.0002 or math.hypot(ax, ay) < 0.025:
            return False
        area += p[i * 2] * p[j * 2 + 1] - p[j * 2] * p[i * 2 + 1]
    return area / 2 >= min_area


def _ordered_quad(quad):
    np = _np()
    p = np.asarray(quad, dtype=np.float64).reshape(4, 2)
    center = p.mean(axis=0)
    p = p[np.argsort(np.arctan2(p[:, 1] - center[1], p[:, 0] - center[0]))]
    return np.roll(p, -int(np.argmin(p.sum(axis=1))), axis=0)


def _border_contrast(gray, points):
    """Fraction of border probes that separate the proposed page from its surround."""
    np = _np()
    height, width = gray.shape
    center = points.mean(axis=0)
    inside, outside, differences = [], [], []
    for i in range(4):
        a, b = points[i], points[(i + 1) % 4]
        for fraction in np.linspace(0.12, 0.88, 9):
            edge = a * (1 - fraction) + b * fraction
            vector = center - edge
            length = float(np.linalg.norm(vector))
            if not length:
                continue
            unit = vector / length
            distance = max(3.0, min(width, height) * 0.018)
            first, second = edge + unit * distance, edge - unit * distance
            if not (0 <= second[0] < width and 0 <= second[1] < height):
                continue
            x, y = np.rint(first).astype(int)
            xx, yy = np.rint(second).astype(int)
            x, y = max(0, min(width - 1, x)), max(0, min(height - 1, y))
            xx, yy = max(0, min(width - 1, xx)), max(0, min(height - 1, yy))
            inside.append(float(gray[y, x]))
            outside.append(float(gray[yy, xx]))
            differences.append(float(gray[y, x]) - float(gray[yy, xx]))
    if len(differences) < 16:
        return 0.0
    # Bright page boundaries are more trustworthy than a dark rectangle on a wall.
    differences = np.asarray(differences)
    bright_fraction = float(np.mean(differences >= 14))
    return bright_fraction if np.mean(inside) >= np.mean(outside) + 12 else 0.0


def detect_page(image):
    """Find a conservative PPT quadrilateral; callers must preview before applying.

    A fallback manual rectangle is always returned when detection is unreliable.
    It is explicitly marked ``detected=False`` and must not be batch-applied.
    """
    np, cv2 = _np(), _cv()
    Image, _ = _pillow()
    fallback = {"points": [0.05, 0.05, 0.95, 0.05, 0.95, 0.95, 0.05, 0.95],
                "detected": False, "confidence": 0.0,
                "message": "未找到可靠的 PPT 边界，请拖动四角框选并预览。"}
    if image.width < 32 or image.height < 32:
        return {**fallback, "message": "图片太小，请手动框选四角。"}
    small = image.convert("RGB")
    small.thumbnail((800, 800), Image.Resampling.LANCZOS)
    gray = cv2.cvtColor(np.asarray(small), cv2.COLOR_RGB2GRAY)
    gray = cv2.GaussianBlur(gray, (3, 3), 0)
    if float(np.percentile(gray, 90) - np.percentile(gray, 10)) < 22:
        return {**fallback, "message": "画面边界对比不足，请手动框选四角。"}
    height, width = gray.shape
    split, _ = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    thresholds = sorted({max(45, int(split)), min(235, int(split) + 16), 96, 128, 160, 192, 224})
    best = None
    kernel = np.ones((3, 3), dtype=np.uint8)
    for threshold in thresholds:
        _, mask = cv2.threshold(gray, threshold, 255, cv2.THRESH_BINARY)
        mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kernel)
        contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        for contour in contours:
            component_area = cv2.contourArea(contour)
            if component_area < width * height * 0.075:
                continue
            hull = cv2.convexHull(contour)
            hull_area = cv2.contourArea(hull)
            if hull_area <= 0:
                continue
            perimeter = cv2.arcLength(hull, True)
            quad = None
            for epsilon in (0.012, 0.018, 0.025, 0.035):
                candidate = cv2.approxPolyDP(hull, epsilon * perimeter, True)
                if len(candidate) == 4:
                    quad = _ordered_quad(candidate)
                    break
            if quad is None:
                continue
            quad_area = float(cv2.contourArea(quad.astype(np.float32)))
            if quad_area / hull_area < 0.90 or not 0.56 <= component_area / quad_area <= 1.09:
                continue
            # NumPy booleans add as booleans in recent releases; count explicitly.
            touched = sum(bool(v) for v in (quad[:, 0].min() <= 1, quad[:, 0].max() >= width - 2,
                                           quad[:, 1].min() <= 1, quad[:, 1].max() >= height - 2))
            points = (quad / np.array([width - 1, height - 1])).reshape(-1).tolist()
            area = quad_area / ((width - 1) * (height - 1))
            if touched >= 3 or not valid_points(points, 0.075) or area > 0.94:
                continue
            sides = np.linalg.norm(np.roll(quad, -1, axis=0) - quad, axis=1)
            if sides.min() < min(width, height) * 0.11 or sides.max() / sides.min() > 6:
                continue
            contrast = _border_contrast(gray, quad)
            if contrast < 0.58:
                continue
            score = area * 0.55 + contrast * 0.30 + min(1, component_area / quad_area) * 0.15
            if best is None or score > best[0]:
                best = (score, points, contrast)
    if best is None:
        return fallback
    return {"points": best[1], "detected": True, "confidence": min(0.98, best[2] * 0.55 + 0.35),
            "message": "已找到 PPT 页面候选，请检查四角并预览后应用。"}


def crop_image(image, points):
    """Perspective-correct an already upright PIL image; useful for GUI previews."""
    if not valid_points(points):
        raise MediaError("四角必须按顺时针排列且不能交叉，请重新调整。")
    np, cv2 = _np(), _cv()
    Image, _ = _pillow()
    p = np.asarray(_points(points), dtype=np.float32).reshape(4, 2)
    p *= np.array([image.width - 1, image.height - 1], dtype=np.float32)
    width = max(float(np.linalg.norm(p[1] - p[0])), float(np.linalg.norm(p[2] - p[3])))
    height = max(float(np.linalg.norm(p[3] - p[0])), float(np.linalg.norm(p[2] - p[1])))
    scale = min(1.0, 2400 / max(width, height))
    width, height = max(32, round(width * scale)), max(32, round(height * scale))
    target = np.array([[0, 0], [width - 1, 0], [width - 1, height - 1], [0, height - 1]], dtype=np.float32)
    transform = cv2.getPerspectiveTransform(p, target)
    if not np.isfinite(transform).all() or abs(float(np.linalg.det(transform))) < 1e-12:
        raise MediaError("无法校正透视，请重新框选四角。")
    rgb = np.asarray(image.convert("RGB"))
    cropped = cv2.warpPerspective(rgb, transform, (width, height), flags=cv2.INTER_CUBIC,
                                  borderMode=cv2.BORDER_CONSTANT, borderValue=(255, 255, 255))
    return Image.fromarray(cropped)


def crop_page(source, target, rotation, points):
    """Write a new upright JPEG derivative and return its dimensions.

    The caller owns publication and metadata. The target must not already exist;
    failures remove only the incomplete file created by this operation.
    """
    source, target = Path(source).resolve(), Path(target).resolve()
    if source == target:
        raise MediaError("裁剪图片必须另存，不能覆盖原图。")
    image = read_upright(source, rotation)
    result = None
    created, complete = False, False
    try:
        result = crop_image(image, points)
        with target.open("xb") as output:
            created = True
            result.save(output, format="JPEG", quality=92, optimize=False)
            output.flush()
            os.fsync(output.fileno())
        complete = True
        return {"width": result.width, "height": result.height}
    finally:
        image.close()
        if result is not None:
            result.close()
        if created and not complete:
            target.unlink(missing_ok=True)
