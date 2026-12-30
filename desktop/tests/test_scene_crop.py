"""Scene-transfer regressions with changing slide contents and camera pose."""
from __future__ import annotations

import copy
from pathlib import Path
import tempfile
import unittest

import cv2
import numpy as np
from PIL import Image

from huiji import media
from huiji.scene_crop import SceneCropper, _features, _iou, rotated_points


class ProjectStub:
    def __init__(self, root, slides):
        self.root = root
        self.manifest = {"slides": slides}

    def media_path(self, relative):
        return self.root / relative


def scene(seed=47, content=1):
    rng = np.random.default_rng(seed)
    # Reproducible, textured wallpaper and fixed rectangular venue fittings.
    wall = rng.integers(25, 170, (750, 1000), dtype=np.uint8)
    wall = cv2.GaussianBlur(wall, (3, 3), 0)
    rgb = cv2.cvtColor(wall, cv2.COLOR_GRAY2RGB)
    for _ in range(160):
        x, y = rng.integers(12, 980), rng.integers(12, 710)
        cv2.circle(rgb, (int(x), int(y)), int(rng.integers(3, 13)), (190, 170, 130), 2)
    quad = np.float32([[240, 190], [770, 180], [790, 565], [225, 570]])
    cv2.fillConvexPoly(rgb, quad.astype(np.int32), (250, 250, 250))
    # Change *all* screen text/illustrations; none may be matching evidence.
    rng = np.random.default_rng(content)
    inner = np.float32([[255, 205], [755, 195], [772, 547], [244, 551]])
    mask = np.zeros(rgb.shape[:2], np.uint8)
    cv2.fillConvexPoly(mask, inner.astype(np.int32), 255)
    new_content = rng.integers(0, 256, rgb.shape, dtype=np.uint8)
    rgb[mask != 0] = new_content[mask != 0]
    return rgb, quad


def slide(record_id, manual=None, talk="same", rotation=0):
    row = {"id": record_id, "talkId": talk, "file": record_id + ".png", "rotation": rotation}
    if manual is not None:
        row["pptCrop"] = {"points": manual, "baseRotation": rotation, "detected": False}
    return row


class SceneCropTests(unittest.TestCase):
    def setUp(self):
        parent = Path(__file__).resolve().parents[1] / "build-tmp" / "v020"
        parent.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(dir=parent, prefix="scene-tests-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def image(self, name, rgb):
        Image.fromarray(rgb).save(self.root / (name + ".png"))

    def test_changed_slide_pan_zoom_perspective_transfers_scene_not_image_coordinates(self):
        source, quad = scene(content=1)
        target_base, _ = scene(content=500)
        transform = np.float64([[1.13, .018, -65], [-.012, 1.07, -10], [.000025, -.000015, 1]])
        target = cv2.warpPerspective(target_base, transform, (1000, 750), borderValue=(50, 50, 50))
        self.image("reference", source)
        self.image("target", target)
        points = (quad / [999, 749]).reshape(-1).tolist()
        project = ProjectStub(self.root, [slide("reference", points), slide("target")])
        snapshot = copy.deepcopy(project.manifest)
        result = SceneCropper(project).detect("target")
        expected = cv2.perspectiveTransform(quad.reshape(-1, 1, 2), transform).reshape(4, 2) / [999, 749]
        self.assertEqual(result["source"], "scene-prior", result)
        self.assertTrue(result["detected"])
        self.assertGreater(_iou(result["points"], expected.reshape(-1)), .96)
        self.assertLess(np.max(np.linalg.norm(np.array(result["points"]).reshape(4, 2) - expected, axis=1)), .012)
        self.assertEqual(project.manifest, snapshot)
        self.assertGreater(result["diagnostics"]["inliers"], 40)

    def test_changing_screen_pixels_are_fully_excluded_from_reference_features(self):
        original, quad = scene()
        points = (quad / [999, 749]).reshape(-1).tolist()
        feature = _features(Image.fromarray(original), points)
        self.assertGreater(len(feature["xy"]), 50)
        self.assertTrue(all(cv2.pointPolygonTest(quad, tuple(map(float, point)), False) < 0
                            for point in feature["xy"]))

    def test_sift_masks_before_quota_to_keep_weak_background_when_ppt_is_detailed(self):
        original, quad = scene()
        points = (quad / [999, 749]).reshape(-1).tolist()
        feature = _features(Image.fromarray(original), points, method="sift")
        self.assertGreater(len(feature["xy"]), 200)
        self.assertTrue(all(cv2.pointPolygonTest(quad, tuple(map(float, point)), False) < 0
                            for point in feature["xy"]))

    def test_rotating_phone_preserves_scene_geometry_after_upright_rotation(self):
        source, quad = scene(content=70)
        target, _ = scene(content=80)
        self.image("first", source)
        self.image("second", target)
        points = (quad / [999, 749]).reshape(-1).tolist()
        project = ProjectStub(self.root, [slide("first", points), slide("second", rotation=90)])
        result = SceneCropper(project).detect("second")
        self.assertEqual(result["source"], "scene-prior", result)
        self.assertGreater(_iou(result["points"], rotated_points(points, 0, 90)), .96)

    def test_new_room_with_same_projected_content_is_not_a_scene_match(self):
        first, quad = scene(seed=6, content=4)
        changed, _ = scene(seed=872, content=4)
        self.image("reference", first)
        self.image("target", changed)
        points = (quad / [999, 749]).reshape(-1).tolist()
        result = SceneCropper(ProjectStub(self.root, [slide("reference", points), slide("target")])).detect("target")
        self.assertNotEqual(result["source"], "scene-prior", result)
        self.assertTrue(any(r.get("reason") in ("background-matches", "inliers", "spatial-coverage", "homography")
                            for r in result["diagnostics"]["rejected"]))

    def test_manual_review_is_protected_and_auto_crop_never_becomes_reference(self):
        original, quad = scene()
        self.image("manual", original)
        self.image("auto", original)
        points = (quad / [999, 749]).reshape(-1).tolist()
        auto = slide("auto", points)
        auto["pptCrop"]["detected"] = True
        project = ProjectStub(self.root, [slide("manual", points), auto])
        detector = SceneCropper(project)
        self.assertEqual([r["id"] for r in detector.build_manual_references()], ["manual"])
        result = detector.detect("manual")
        self.assertEqual(result["source"], "existing-manual")
        self.assertFalse(result["detected"])
        self.assertEqual(result["points"], points)

    def test_other_report_reference_and_self_are_excluded_in_holdout(self):
        original, quad = scene()
        self.image("manual", original)
        self.image("other", original)
        points = (quad / [999, 749]).reshape(-1).tolist()
        project = ProjectStub(self.root, [slide("manual", points), slide("other", points, talk="different")])
        result = SceneCropper(project).detect("manual", protect_manual=False, exclude_reference_ids=["manual"])
        self.assertNotEqual(result["source"], "scene-prior")
        self.assertEqual(result["diagnostics"]["testedReferences"], 0)

    def test_reference_rotation_uses_scene_corners_in_current_upright_frame(self):
        points = [.2, .3, .8, .3, .8, .7, .2, .7]
        rotated = rotated_points(points, 0, 90)
        self.assertTrue(media.valid_points(rotated))
        np.testing.assert_allclose(rotated, [.3, .2, .7, .2, .7, .8, .3, .8])
        np.testing.assert_allclose(rotated_points(rotated, 90, 0), points)

    def test_low_texture_has_explicit_manual_fallback(self):
        image = np.full((750, 1000, 3), 100, np.uint8)
        self.image("first", image)
        self.image("second", image)
        points = [.2, .2, .8, .2, .8, .75, .2, .75]
        result = SceneCropper(ProjectStub(self.root, [slide("first", points), slide("second")])).detect("second")
        self.assertEqual(result["source"], "manual")
        self.assertFalse(result["detected"])
        self.assertIn("置信不足", result["message"])

    def test_matches_on_a_thin_ceiling_strip_cannot_establish_the_screen_frame(self):
        first = np.full((750, 1000, 3), 100, np.uint8)
        rng = np.random.default_rng(49)
        first[35:70] = rng.integers(0, 256, (35, 1000, 3), np.uint8)
        second = first.copy()
        self.image("first", first)
        self.image("second", second)
        points = [.2, .25, .8, .25, .8, .8, .2, .8]
        result = SceneCropper(ProjectStub(self.root, [slide("first", points), slide("second")])).detect("second")
        self.assertNotEqual(result["source"], "scene-prior", result)
        self.assertTrue(any(r.get("reason") == "spatial-coverage"
                            or r.get("sift", {}).get("reason") == "spatial-coverage"
                            for r in result["diagnostics"]["rejected"]), result)

    def test_manual_change_invalidates_feature_cache_without_saving_project(self):
        image, quad = scene()
        self.image("first", image)
        self.image("second", image)
        points = (quad / [999, 749]).reshape(-1).tolist()
        project = ProjectStub(self.root, [slide("first", points), slide("second")])
        detector = SceneCropper(project)
        detector.detect("second")
        first = detector._references["first"]
        project.manifest["slides"][0]["pptCrop"]["points"][0] += .001
        detector.build_manual_references("same")
        self.assertIsNot(detector._references["first"], first)


if __name__ == "__main__":
    unittest.main()
