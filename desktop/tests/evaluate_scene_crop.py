"""Offline, read-only leave-one-out evaluation. Input contains manifest only.

Usage: python tests/evaluate_scene_crop.py --manifest MANIFEST --media-root ROOT
Outputs default to the local build-tmp directory. No credentials
or cloud-order state are opened and no imported ZIP/project is ever modified.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import numpy as np
from PIL import Image, ImageDraw

from huiji import media
from huiji.scene_crop import SceneCropper, _iou, rotated_points


class ReadOnlyProject:
    def __init__(self, root, manifest):
        self.root, self.manifest = root, manifest

    def media_path(self, relative):
        path = (self.root / relative).resolve()
        if not path.is_relative_to(self.root):
            raise ValueError("media path outside source")
        return path


def draw_quad(draw, points, box, color, width=3):
    x, y, w, h = box
    xy = [(x + points[i] * (w - 1), y + points[i + 1] * (h - 1)) for i in range(0, 8, 2)]
    draw.line(xy + [xy[0]], fill=color, width=width)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--media-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=Path(__file__).resolve().parents[1] / "build-tmp" / "v020")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    project = ReadOnlyProject(args.media_root.resolve(), manifest)
    detector = SceneCropper(project)
    rows = sorted(manifest["slides"], key=lambda row: row.get("capturedAt", ""))
    summaries, holdout, timings = [], [], []
    cell_w, cell_h = 500, 410
    sheet = Image.new("RGB", (cell_w * 3, cell_h * ((len(rows) + 2) // 3)), (25, 29, 35))
    draw = ImageDraw.Draw(sheet)
    for index, slide in enumerate(rows):
        manual = (slide.get("pptCrop") or {}).get("detected") is False
        started = time.monotonic()
        result = detector.detect(slide["id"], protect_manual=False, exclude_reference_ids=[slide["id"]])
        seconds = time.monotonic() - started
        timings.append(seconds)
        image = media.read_upright(project.media_path(slide["file"]), slide.get("rotation", 0), 1400)
        independent = media.detect_page(image)
        summary = {"page": index + 1, "id": slide["id"], "manualGroundTruth": manual,
                   "seconds": round(seconds, 3), "result": result, "independent": independent}
        if manual:
            truth = rotated_points(slide["pptCrop"]["points"], slide["pptCrop"].get("baseRotation", 0), slide.get("rotation", 0))
            distances = np.linalg.norm((np.array(result["points"]).reshape(4, 2) - np.array(truth).reshape(4, 2))
                                       * [image.width - 1, image.height - 1], axis=1)
            summary["evaluation"] = {"iou": round(_iou(truth, result["points"]), 5),
                                     "independentIou": round(_iou(truth, independent["points"]), 5),
                                     "meanCornerErrorPx1400": round(float(distances.mean()), 3),
                                     "maxCornerErrorPx1400": round(float(distances.max()), 3),
                                     "groundTruth": truth}
            holdout.append(summary)
        summaries.append(summary)
        image.thumbnail((cell_w - 12, cell_h - 50))
        x, y = (index % 3) * cell_w + 6, (index // 3) * cell_h + 42
        sheet.paste(image, (x, y))
        box = (x, y, image.width, image.height)
        old = slide.get("pptCrop") or {}
        if old.get("points"):
            draw_quad(draw, old["points"], box, (80, 255, 90) if manual else (255, 155, 20), 4)
        draw_quad(draw, result["points"], box, (0, 210, 255), 2)
        label = f'{index + 1}: {result["source"]} conf={result["confidence"]:.2f}'
        if manual:
            label += f' IoU={summary["evaluation"]["iou"]:.3f}'
        draw.text((x, y - 36), label, fill="white")
        draw.text((x, y - 20), "GREEN manual / ORANGE old auto / CYAN new (manual page held out)", fill=(190, 200, 210))
        print(json.dumps({"page": index + 1, "source": result["source"], "manual": manual,
                          "seconds": round(seconds, 2), "evaluation": summary.get("evaluation")}, ensure_ascii=True), flush=True)
        image.close()
    accepted_holdout = [row for row in holdout if row["result"]["source"] == "scene-prior"]
    aggregate = {"manualSamples": len(holdout), "allPages": len(rows),
                 "sceneAcceptedOnAll": sum(row["result"]["source"] == "scene-prior" for row in summaries),
                 "sceneAcceptedOnManual": len(accepted_holdout),
                 "acceptedMeanIou": round(float(np.mean([row["evaluation"]["iou"] for row in accepted_holdout])), 5) if accepted_holdout else None,
                 "acceptedIndependentMeanIou": round(float(np.mean([row["evaluation"]["independentIou"] for row in accepted_holdout])), 5) if accepted_holdout else None,
                 "meanIou": round(float(np.mean([row["evaluation"]["iou"] for row in holdout])), 5),
                 "independentMeanIou": round(float(np.mean([row["evaluation"]["independentIou"] for row in holdout])), 5),
                 "meanSeconds": round(float(np.mean(timings)), 3),
                 "description": "Leave-one-out: target manual crop excluded from references; no source files changed"}
    (args.output / "scene-evaluation.json").write_text(json.dumps({"aggregate": aggregate, "pages": summaries}, ensure_ascii=False, indent=2), encoding="utf-8")
    sheet.save(args.output / "scene-evaluation-contactsheet.jpg", quality=90)
    print(json.dumps(aggregate, ensure_ascii=True), flush=True)


if __name__ == "__main__":
    main()
