"""Transfer reviewed PPT corners through the surrounding, static conference scene.

Only manually reviewed crops are references.  Descriptors inside the changing
slide are masked out; a homography is fitted to the wall, screen surround and
other background features.  A failed geometric/coverage/consensus check falls
back to the independent page detector, never to copying image coordinates.
This module is read-only: the GUI still previews and explicitly applies a crop.
"""
from __future__ import annotations

from dataclasses import dataclass
import math

from . import media


@dataclass
class _Reference:
    slide_id: str
    talk_id: str
    index: int
    points: list
    rotation: int
    path: object
    signature: tuple
    features: object = None
    scale_features: object = None


def rotated_points(points, base_rotation=0, rotation=0):
    """Move normalized crop points between the app's clockwise image rotations."""
    values = list(points)
    turns = (media._rotation(rotation) - media._rotation(base_rotation)) // 90 % 4
    pairs = [values[i:i + 2] for i in range(0, 8, 2)]
    for _ in range(turns):
        pairs = [[1.0 - y, x] for x, y in pairs]
    if turns:
        pairs = media._ordered_quad(pairs).tolist()
    return [float(value) for pair in pairs for value in pair]


def _iou(first, second):
    np, cv2 = media._np(), media._cv()
    first, second = np.asarray(first, np.float32).reshape(4, 2), np.asarray(second, np.float32).reshape(4, 2)
    intersection, _ = cv2.intersectConvexConvex(first, second)
    union = cv2.contourArea(first) + cv2.contourArea(second) - intersection
    return float(intersection / union) if union > 0 else 0.0


def _corner_distance(first, second):
    np = media._np()
    a, b = np.asarray(first).reshape(4, 2), np.asarray(second).reshape(4, 2)
    return float(np.max(np.linalg.norm(a - b, axis=1)))


def _features(image, points=None, method="orb"):
    np, cv2 = media._np(), media._cv()
    gray = cv2.cvtColor(np.asarray(image), cv2.COLOR_RGB2GRAY)
    gray = cv2.createCLAHE(clipLimit=1.8, tileGridSize=(8, 8)).apply(gray)
    height, width = gray.shape
    mask = None
    if points is not None:
        quad = np.asarray(points, np.float32).reshape(4, 2) * [width - 1, height - 1]
        mask = np.full(gray.shape, 255, np.uint8)
        # Expand the exclusion slightly: changing letters/pictures close to the
        # screen edge must not become the "static" evidence for a transform.
        excluded = np.zeros_like(mask)
        cv2.fillConvexPoly(excluded, np.rint(quad).astype(np.int32), 255)
        radius = max(2, round(min(width, height) * .003))
        excluded = cv2.dilate(excluded, np.ones((radius * 2 + 1, radius * 2 + 1), np.uint8))
        mask[excluded != 0] = 0
        # Audience heads/seats are foreground, often moving, and at a different
        # depth. Retain only a narrow band below the reviewed screen, plus the
        # ceiling and wall on its left/right.
        bottom = min(height, math.ceil(float(quad[:, 1].max()) + (quad[:, 1].max() - quad[:, 1].min()) * .10))
        mask[bottom:] = 0
    if method == "sift":
        # SIFT applies its nfeatures cap before the mask. With a detailed PPT
        # that would discard almost every weak ceiling/wall keypoint. Detect
        # without the global cap, mask first, and balance target cells instead.
        detector = cv2.SIFT_create(nfeatures=0, contrastThreshold=.012,
                                   edgeThreshold=15, sigma=1.2)
        keys = detector.detect(gray, mask)
        if points is None:
            cells = {}
            for key in keys:
                cell = (min(7, int(key.pt[0] / width * 8)), min(5, int(key.pt[1] / height * 6)))
                cells.setdefault(cell, []).append(key)
            keys = [key for cell in cells.values() for key in sorted(cell, key=lambda key: key.response, reverse=True)[:210]]
        else:
            keys = sorted(keys, key=lambda key: key.response, reverse=True)[:6500]
        keys, descriptors = detector.compute(gray, keys)
    else:
        detector = cv2.ORB_create(nfeatures=10000 if points is None else 6500, scaleFactor=1.2,
                                  nlevels=12, edgeThreshold=12, patchSize=31, fastThreshold=8)
        keys, descriptors = detector.detectAndCompute(gray, mask)
    coordinates = np.asarray([key.pt for key in keys], np.float32).reshape(-1, 2)
    return {"size": (width, height), "xy": coordinates, "descriptors": descriptors, "method": method}


def _candidate(reference, target):
    """Return an accepted transform or a diagnostic rejection, without mutation."""
    np, cv2 = media._np(), media._cv()
    source = reference.scale_features if target.get("method") == "sift" else reference.features
    diagnostics = {"referenceId": reference.slide_id, "referenceFeatures": len(source["xy"]),
                   "targetFeatures": len(target["xy"]), "matcher": target.get("method", "orb")}

    def reject(reason):
        return None, {**diagnostics, "reason": reason}

    if source["descriptors"] is None or target["descriptors"] is None or min(len(source["xy"]), len(target["xy"])) < 24:
        return reject("background-features")
    is_sift = target.get("method") == "sift"
    matcher = cv2.BFMatcher(cv2.NORM_L2 if is_sift else cv2.NORM_HAMMING)
    matches = matcher.knnMatch(source["descriptors"], target["descriptors"], k=2)
    reverse = matcher.match(target["descriptors"], source["descriptors"])
    mutual = {m.queryIdx: m.trainIdx for m in reverse}
    good = [a for pair in matches if len(pair) == 2 for a, b in [pair]
            if a.distance < (.73 if is_sift else .77) * b.distance
            and (is_sift or a.distance < 72) and mutual.get(a.trainIdx) == a.queryIdx]
    diagnostics["matches"] = len(good)
    if len(good) < 20:
        return reject("background-matches")
    src = np.float32([source["xy"][m.queryIdx] for m in good])
    dst = np.float32([target["xy"][m.trainIdx] for m in good])
    threshold = max(2.0, max(target["size"]) * .0026)
    transform, inlier_mask = cv2.findHomography(src, dst, cv2.RANSAC, threshold,
                                               maxIters=6000, confidence=.997)
    if transform is None or inlier_mask is None or not np.isfinite(transform).all():
        return reject("homography")
    inliers = inlier_mask.reshape(-1).astype(bool)
    count, ratio = int(inliers.sum()), float(inliers.mean())
    diagnostics.update(inliers=count, inlierRatio=round(ratio, 4))
    if count < 18 or ratio < .38:
        return reject("inliers")
    src_in, dst_in = src[inliers], dst[inliers]
    predicted = cv2.perspectiveTransform(src_in.reshape(-1, 1, 2), transform).reshape(-1, 2)
    error = np.linalg.norm(predicted - dst_in, axis=1)
    median_error, tail_error = float(np.median(error)), float(np.percentile(error, 95))
    diagnostics.update(medianErrorPx=round(median_error, 3), p95ErrorPx=round(tail_error, 3))
    if median_error > threshold * .65 or tail_error > threshold * 1.25:
        return reject("reprojection")
    try:
        inverse = np.linalg.inv(transform)
    except np.linalg.LinAlgError:
        return reject("singular")
    back = cv2.perspectiveTransform(dst_in.reshape(-1, 1, 2), inverse).reshape(-1, 2)
    if float(np.median(np.linalg.norm(back - src_in, axis=1))) > max(source["size"]) * .0025:
        return reject("inverse-reprojection")

    sw, sh = source["size"]
    reference_quad = np.float32(reference.points).reshape(4, 2) * [sw - 1, sh - 1]
    projected = cv2.perspectiveTransform(reference_quad.astype(np.float32).reshape(-1, 1, 2), transform).reshape(4, 2)
    tw, th = target["size"]
    if not np.isfinite(projected).all():
        return reject("nonfinite-corners")
    normalized = media._ordered_quad(projected) / [tw - 1, th - 1]
    points = normalized.reshape(-1).tolist()
    if not media.valid_points(points, .015) or cv2.contourArea(normalized.astype(np.float32)) > .94:
        return reject("quad-geometry-or-outside-image")
    sides = np.linalg.norm(np.roll(projected, -1, axis=0) - projected, axis=1)
    if float(sides.min()) < min(tw, th) * .055 or float(sides.max() / sides.min()) > 7:
        return reject("quad-sides")

    # Coordinates in the reviewed screen plane show whether the background
    # actually brackets the screen. A small cluster on one ceiling light, a
    # speaker's jacket, or one repeating wall motif cannot establish its frame.
    unit = np.float32([[0, 0], [1, 0], [1, 1], [0, 1]])
    screen_map = cv2.getPerspectiveTransform(reference_quad.astype(np.float32), unit)
    local = cv2.perspectiveTransform(src_in.reshape(-1, 1, 2), screen_map).reshape(-1, 2)
    width_coverage = float(np.percentile(local[:, 0], 95) - np.percentile(local[:, 0], 5))
    height_coverage = float(np.percentile(local[:, 1], 95) - np.percentile(local[:, 1], 5))
    hull_coverage = float(cv2.contourArea(cv2.convexHull(local.astype(np.float32))))
    side_counts = [int(np.sum(local[:, 0] < .03)), int(np.sum(local[:, 0] > .97)),
                   int(np.sum(local[:, 1] < .03)), int(np.sum(local[:, 1] > .97))]
    sides_seen = sum(count >= 3 for count in side_counts)
    diagnostics.update(widthCoverage=round(width_coverage, 4), heightCoverage=round(height_coverage, 4),
                       hullCoverage=round(hull_coverage, 4), sides=side_counts)
    if width_coverage < .55 or height_coverage < .34 or hull_coverage < .16 or sides_seen < 2:
        return reject("spatial-coverage")
    # Projective denominator must not approach/cross zero over the screen.
    denominators = reference_quad @ transform[2, :2] + transform[2, 2]
    if np.min(np.abs(denominators)) < 1e-6 or np.any(denominators * denominators[0] <= 0):
        return reject("projective-fold")
    if float(np.max(np.abs(denominators)) / np.min(np.abs(denominators))) > 2.8:
        return reject("excess-perspective")

    # Independent fits to random inlier subsets must predict almost the same
    # frame; reprojection on one thin line alone otherwise hides extrapolation.
    rng = np.random.default_rng(4721)
    variations = []
    for _ in range(5):
        subset = rng.choice(count, max(12, int(count * .72)), replace=False)
        alternative, _ = cv2.findHomography(src_in[subset], dst_in[subset], 0)
        if alternative is None:
            continue
        other = cv2.perspectiveTransform(reference_quad.astype(np.float32).reshape(-1, 1, 2), alternative).reshape(4, 2)
        variations.append(float(np.max(np.linalg.norm((other - projected) / [tw - 1, th - 1], axis=1))))
    jitter = max(variations, default=1.0)
    diagnostics["cornerJitter"] = round(jitter, 5)
    if jitter > .025:
        return reject("unstable-corners")

    confidence = min(.96, .57 + min(count, 100) / 100 * .14 + min(ratio, .9) * .12
                     + min(hull_coverage, 1.0) * .10 - median_error / threshold * .06 - jitter * 1.4)
    return {"points": points, "detected": True, "confidence": confidence, "source": "scene-prior",
            "referenceId": reference.slide_id, "diagnostics": diagnostics,
            "message": "已用同场报告的手调四角匹配幕框和会场背景；请检查预览后应用。"}, diagnostics


class SceneCropper:
    """Read-only detector tied to one imported project, with bounded feature cache."""
    def __init__(self, project, max_edge=1400):
        self.project = project
        self.max_edge = max(600, min(1800, int(max_edge)))
        self._references = {}

    def build_manual_references(self, talk_id=None):
        summaries, current = [], {}
        for index, slide in enumerate(self.project.manifest.get("slides", [])):
            crop = slide.get("pptCrop") or {}
            if crop.get("detected") is not False or (talk_id is not None and slide.get("talkId") != talk_id):
                continue
            if not media.valid_points(crop.get("points")):
                continue
            try:
                rotation = media._rotation(slide.get("rotation", 0))
                points = rotated_points(crop["points"], crop.get("baseRotation", 0), rotation)
                if not media.valid_points(points):
                    continue
                path = self.project.media_path(slide["file"])
                stat = path.stat()
                signature = (str(path), stat.st_size, stat.st_mtime_ns, rotation, tuple(points), self.max_edge)
            except (OSError, ValueError, TypeError):
                continue
            previous = self._references.get(slide["id"])
            reference = previous if previous and previous.signature == signature else _Reference(
                slide["id"], slide.get("talkId"), index, points, rotation, path, signature)
            current[slide["id"]] = reference
            summaries.append({"id": reference.slide_id, "talkId": reference.talk_id, "points": list(points)})
        self._references = current
        return summaries

    def detect(self, slide_id, *, protect_manual=True, exclude_reference_ids=()):
        slides = self.project.manifest.get("slides", [])
        index, slide = next(((i, row) for i, row in enumerate(slides) if row.get("id") == slide_id), (None, None))
        if slide is None:
            raise ValueError("所选照片不存在，请重新打开项目。")
        self.build_manual_references(slide.get("talkId"))
        own = self._references.get(slide_id)
        if protect_manual and own is not None:
            return {"points": list(own.points), "detected": False, "confidence": 1.0,
                    "source": "existing-manual", "referenceId": slide_id,
                    "message": "这页已有手动四角，已保留；它会作为同场其它照片的场景参考。"}
        image = media.read_upright(self.project.media_path(slide["file"]), slide.get("rotation", 0), self.max_edge)
        try:
            excluded = set(exclude_reference_ids) | {slide_id}
            references = [r for r in self._references.values() if r.slide_id not in excluded]
            # Nearby exposures tend to share a zoom/viewpoint. Keep several
            # camera poses while bounding memory/time for very long meetings.
            references.sort(key=lambda row: (abs(row.index - index), row.slide_id))
            references = references[:14]
            keep = {reference.slide_id for reference in references}
            for reference in self._references.values():
                if reference.slide_id not in keep:
                    reference.features = None
                    reference.scale_features = None
            accepted, rejected = [], []
            target = _features(image) if references else None
            target_scale = None
            for reference in references:
                try:
                    if reference.features is None:
                        original = media.read_upright(reference.path, reference.rotation, self.max_edge)
                        try:
                            reference.features = _features(original, reference.points)
                        finally:
                            original.close()
                    candidate, diagnostics = _candidate(reference, target)
                    # Weakly textured venue surfaces and large zoom changes can
                    # lack enough repeatable ORB corners. SIFT is a local,
                    # scale-invariant second attempt using the same scene mask
                    # and all the same geometric gates, never slide content.
                    if candidate is None:
                        if target_scale is None:
                            target_scale = _features(image, method="sift")
                        if reference.scale_features is None:
                            original = media.read_upright(reference.path, reference.rotation, self.max_edge)
                            try:
                                reference.scale_features = _features(original, reference.points, method="sift")
                            finally:
                                original.close()
                        candidate, scale_diagnostics = _candidate(reference, target_scale)
                        if candidate is None:
                            diagnostics["sift"] = scale_diagnostics
                        else:
                            diagnostics = scale_diagnostics
                    (accepted if candidate else rejected).append(candidate if candidate else diagnostics)
                except (OSError, media.MediaError) as error:
                    rejected.append({"referenceId": reference.slide_id, "reason": "reference-unreadable"})
            if accepted:
                # A weighted medoid preserves one fitted quadrilateral. Do not
                # average corners across inconsistent camera/scene hypotheses.
                for candidate in accepted:
                    group = [other for other in accepted if _iou(candidate["points"], other["points"]) >= .78
                             and _corner_distance(candidate["points"], other["points"]) <= .07]
                    candidate["support"] = len(group)
                    candidate["supportScore"] = sum(other["confidence"] for other in group)
                accepted.sort(key=lambda row: (row["supportScore"], row["confidence"]), reverse=True)
                best = accepted[0]
                ambiguous = len(accepted) > 1 and best["support"] == 1 and any(
                    _iou(best["points"], other["points"]) < .62 and other["confidence"] >= best["confidence"] - .08
                    for other in accepted[1:])
                strong_single = best["diagnostics"]["inliers"] >= 40 and best["diagnostics"]["hullCoverage"] >= .30
                if not ambiguous and (best["support"] >= 2 or strong_single):
                    best["confidence"] = round(min(.98, best["confidence"] + min(3, best["support"] - 1) * .018), 3)
                    best["diagnostics"].update(consistentReferences=best["support"], testedReferences=len(references),
                                               rejected=rejected)
                    best.pop("supportScore", None)
                    best.pop("support", None)
                    return best
                rejected.append({"reason": "reference-disagreement" if ambiguous else "single-reference-weak"})
            fallback = media.detect_page(image)
            fallback["source"] = "independent" if fallback["detected"] else "manual"
            fallback["referenceId"] = None
            fallback["diagnostics"] = {"testedReferences": len(references), "rejected": rejected}
            if references:
                fallback["message"] = ("场景匹配置信不足，已回退独立边界识别；" + fallback["message"])
            return fallback
        finally:
            image.close()
