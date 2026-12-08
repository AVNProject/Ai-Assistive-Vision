#!/usr/bin/env python3
"""Score any detector's output against ground truth, from JSON files alone.

Task: WS24-05 (AVN-77). Generic companion to compute_map.py: that script
runs a specific ONNX model end to end and scores it; this one scores
whatever detections are already sitting in a JSON file, so any detector
(on-device log, a notebook run, another team's output) can be judged the
same way once its predictions are dumped to the wire format below -- no
model, no image files needed.

Reuses the IoU and COCO-style AP math from compute_map.py rather than
reimplementing it, so both scripts always agree on what "AP" means here.

Predictions file: a JSON list of frames, each
  {"image_id": str, "detections": [{"label": str, "confidence": float,
                                     "x": float, "y": float,
                                     "w": float, "h": float}, ...]}
(x, y is the top-left corner in pixels, matching avn.app.vision.Detection.)

Ground truth file: a JSON list of frames, each
  {"image_id": str, "boxes": [{"label": str,
                                "x": float, "y": float,
                                "w": float, "h": float}, ...]}

Every image_id in the predictions file must also appear in the ground
truth file (an image with no detections still needs an entry with an
empty "detections" list); an image_id missing from ground truth is a
hard error rather than something silently skipped.

Usage:
    python computer_vision/eval/eval_detection.py \\
        --predictions path/to/predictions.json \\
        --ground-truth path/to/ground_truth.json \\
        [--classes person,transportation,chair] \\
        [--iou-threshold 0.5] \\
        [--output metrics.json]

With no --classes, every label seen in the ground truth file is scored.
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from compute_map import average_precision_for_class, box_iou_xyxy  # noqa: E402

Box = tuple[float, float, float, float]


def load_predictions(path: Path) -> dict[str, list[dict]]:
    frames = json.loads(path.read_text())
    return {f["image_id"]: f.get("detections", []) for f in frames}


def load_ground_truth(path: Path) -> dict[str, list[dict]]:
    frames = json.loads(path.read_text())
    return {f["image_id"]: f.get("boxes", []) for f in frames}


def to_xyxy(box: dict) -> Box:
    return (box["x"], box["y"], box["x"] + box["w"], box["y"] + box["h"])


def precision_recall_for_class(
    preds: list[tuple[str, float, Box]],
    gts_by_image: dict[str, list[Box]],
    iou_threshold: float,
) -> tuple[float, float]:
    """Precision/recall treating every given prediction as a positive call,
    in whatever order the file lists them -- the detector's actual output
    at whatever confidence threshold it already applied. Unlike AP, this
    does not sweep confidence; it answers "how good was this run," not
    "how good could this detector be at its best threshold." """
    total_gt = sum(len(boxes) for boxes in gts_by_image.values())
    if not preds:
        return (float("nan"), 0.0 if total_gt else float("nan"))

    matched = {image_id: np.zeros(len(boxes), dtype=bool) for image_id, boxes in gts_by_image.items()}
    tp = 0
    for image_id, _confidence, box in preds:
        candidates = gts_by_image.get(image_id, [])
        if not candidates:
            continue
        cand_arr = np.asarray(candidates, dtype=np.float64)
        ious = box_iou_xyxy(np.asarray([box], dtype=np.float64), cand_arr)[0]
        available = ~matched[image_id]
        ious_available = np.where(available, ious, -1.0)
        best_idx = int(np.argmax(ious_available))
        if ious_available[best_idx] >= iou_threshold:
            tp += 1
            matched[image_id][best_idx] = True

    fp = len(preds) - tp
    precision = tp / (tp + fp) if (tp + fp) else float("nan")
    recall = tp / total_gt if total_gt else float("nan")
    return (precision, recall)


def evaluate(
    predictions_path: Path,
    ground_truth_path: Path,
    classes: list[str] | None,
    iou_threshold: float,
) -> dict:
    preds_by_image = load_predictions(predictions_path)
    gts_by_image = load_ground_truth(ground_truth_path)

    missing = sorted(set(preds_by_image) - set(gts_by_image))
    if missing:
        raise SystemExit(f"image_id(s) in predictions missing from ground truth: {missing}")

    if classes is None:
        classes = sorted({b["label"] for boxes in gts_by_image.values() for b in boxes})

    preds_by_class: dict[str, list[tuple[str, float, Box]]] = {c: [] for c in classes}
    gts_by_class: dict[str, dict[str, list[Box]]] = {c: {img: [] for img in gts_by_image} for c in classes}

    for image_id, dets in preds_by_image.items():
        for d in dets:
            if d["label"] in preds_by_class:
                preds_by_class[d["label"]].append((image_id, d["confidence"], to_xyxy(d)))

    for image_id, boxes in gts_by_image.items():
        for b in boxes:
            if b["label"] in gts_by_class:
                gts_by_class[b["label"]][image_id].append(to_xyxy(b))

    t0 = time.time()
    per_class: dict[str, dict] = {}
    for cls in classes:
        gt_count = sum(len(v) for v in gts_by_class[cls].values())
        pred_count = len(preds_by_class[cls])
        precision, recall = precision_recall_for_class(preds_by_class[cls], gts_by_class[cls], iou_threshold)
        ap = average_precision_for_class(preds_by_class[cls], gts_by_class[cls], iou_threshold)
        aps_50_95 = [
            average_precision_for_class(preds_by_class[cls], gts_by_class[cls], round(0.5 + 0.05 * i, 2))
            for i in range(10)
        ]
        valid_50_95 = [a for a in aps_50_95 if a is not None]
        per_class[cls] = {
            "gt_count": gt_count,
            "pred_count": pred_count,
            "precision": precision,
            "recall": recall,
            "ap": ap,
            "ap50_95": float(np.mean(valid_50_95)) if valid_50_95 else None,
        }
    elapsed = time.time() - t0

    valid_ap = [v["ap"] for v in per_class.values() if v["ap"] is not None]
    valid_ap50_95 = [v["ap50_95"] for v in per_class.values() if v["ap50_95"] is not None]

    return {
        "num_images": len(gts_by_image),
        "elapsed_seconds": elapsed,
        "iou_threshold": iou_threshold,
        "per_class": per_class,
        "mAP": float(np.mean(valid_ap)) if valid_ap else None,
        "mAP50_95": float(np.mean(valid_ap50_95)) if valid_ap50_95 else None,
    }


def _fmt(value: float | None) -> str:
    if value is None:
        return "n/a"
    if isinstance(value, float) and np.isnan(value):
        return "n/a"
    return f"{value:.3f}"


def print_table(result: dict) -> None:
    print(f"{'class':16s} {'GT':>5s} {'preds':>6s} {'prec':>6s} {'recall':>7s} {'AP':>7s} {'AP50-95':>8s}")
    for cls, m in result["per_class"].items():
        print(
            f"{cls:16s} {m['gt_count']:5d} {m['pred_count']:6d} "
            f"{_fmt(m['precision']):>6s} {_fmt(m['recall']):>7s} "
            f"{_fmt(m['ap']):>7s} {_fmt(m['ap50_95']):>8s}"
        )
    print(f"\nImages evaluated: {result['num_images']}  |  wall-clock: {result['elapsed_seconds']:.3f}s "
          f"(IoU threshold {result['iou_threshold']})")
    print(f"mAP      = {_fmt(result['mAP'])}")
    print(f"mAP50-95 = {_fmt(result['mAP50_95'])}")


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--predictions", required=True, type=Path)
    parser.add_argument("--ground-truth", required=True, type=Path)
    parser.add_argument("--classes", type=str, default=None,
                         help="Comma-separated; default is every label in the ground truth file")
    parser.add_argument("--iou-threshold", type=float, default=0.5)
    parser.add_argument("--output", type=Path, default=None, help="Also write metrics JSON here")
    args = parser.parse_args(argv)

    classes = args.classes.split(",") if args.classes else None
    result = evaluate(args.predictions, args.ground_truth, classes, args.iou_threshold)
    print_table(result)

    if args.output:
        args.output.write_text(json.dumps(result, indent=2))
        print(f"\nWrote {args.output}")


if __name__ == "__main__":
    main()
