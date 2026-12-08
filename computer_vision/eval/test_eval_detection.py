"""WS24-05 (AVN-77). Standard library only:
    python -m unittest computer_vision/eval/test_eval_detection.py
(pytest also collects it). Builds a tiny synthetic detection/ground-truth
pair in a temp folder; no real eval-set photos (that is WS24-04)."""

import json
import tempfile
import unittest
from pathlib import Path

from computer_vision.eval.eval_detection import evaluate, main


def write_fixture(root: Path) -> tuple[Path, Path]:
    """2 images with an exact-match TP per class and one stray false positive,
    1 image with no boxes at all -- enough to exercise precision, recall and
    the empty-ground-truth-image path without needing a real photo."""
    predictions = [
        {"image_id": "img1", "detections": [
            {"label": "chair", "confidence": 0.9, "x": 0, "y": 0, "w": 100, "h": 100},
            {"label": "person", "confidence": 0.8, "x": 200, "y": 200, "w": 50, "h": 100},
        ]},
        {"image_id": "img2", "detections": [
            {"label": "chair", "confidence": 0.7, "x": 10, "y": 10, "w": 80, "h": 80},
            {"label": "chair", "confidence": 0.4, "x": 500, "y": 500, "w": 20, "h": 20},  # false positive
        ]},
        {"image_id": "img3", "detections": []},
    ]
    ground_truth = [
        {"image_id": "img1", "boxes": [
            {"label": "chair", "x": 0, "y": 0, "w": 100, "h": 100},
            {"label": "person", "x": 200, "y": 200, "w": 50, "h": 100},
        ]},
        {"image_id": "img2", "boxes": [
            {"label": "chair", "x": 10, "y": 10, "w": 80, "h": 80},
        ]},
        {"image_id": "img3", "boxes": []},
    ]
    predictions_path = root / "predictions.json"
    ground_truth_path = root / "ground_truth.json"
    predictions_path.write_text(json.dumps(predictions))
    ground_truth_path.write_text(json.dumps(ground_truth))
    return predictions_path, ground_truth_path


class EvalDetectionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_known_fixture_gives_expected_precision_recall_and_map(self):
        predictions_path, ground_truth_path = write_fixture(self.root)
        result = evaluate(predictions_path, ground_truth_path, None, iou_threshold=0.5)

        self.assertEqual(3, result["num_images"])
        self.assertEqual(0.5, result["iou_threshold"])
        self.assertIsInstance(result["elapsed_seconds"], float)

        chair = result["per_class"]["chair"]
        self.assertEqual(2, chair["gt_count"])
        self.assertEqual(3, chair["pred_count"])
        self.assertAlmostEqual(2 / 3, chair["precision"])
        self.assertEqual(1.0, chair["recall"])

        person = result["per_class"]["person"]
        self.assertEqual(1, person["gt_count"])
        self.assertEqual(1, person["pred_count"])
        self.assertEqual(1.0, person["precision"])
        self.assertEqual(1.0, person["recall"])

        # Every true positive here is an exact-box match (IoU 1.0), so AP
        # at every IoU threshold from 0.5 to 0.95 should land the same way.
        for cls in ("chair", "person"):
            self.assertAlmostEqual(result["per_class"][cls]["ap"], result["per_class"][cls]["ap50_95"], places=6)
            self.assertGreater(result["per_class"][cls]["ap"], 0.95)
        self.assertAlmostEqual(result["mAP"], result["mAP50_95"], places=6)

    def test_classes_filter_restricts_scoring(self):
        predictions_path, ground_truth_path = write_fixture(self.root)
        result = evaluate(predictions_path, ground_truth_path, ["chair"], iou_threshold=0.5)
        self.assertEqual(["chair"], list(result["per_class"].keys()))

    def test_image_id_missing_from_ground_truth_is_a_hard_error(self):
        predictions_path, ground_truth_path = write_fixture(self.root)
        data = json.loads(predictions_path.read_text())
        data.append({"image_id": "img_unknown", "detections": []})
        predictions_path.write_text(json.dumps(data))
        with self.assertRaises(SystemExit):
            evaluate(predictions_path, ground_truth_path, None, iou_threshold=0.5)

    def test_cli_writes_metrics_json(self):
        predictions_path, ground_truth_path = write_fixture(self.root)
        output_path = self.root / "metrics.json"
        main([
            "--predictions", str(predictions_path),
            "--ground-truth", str(ground_truth_path),
            "--output", str(output_path),
        ])
        written = json.loads(output_path.read_text())
        self.assertIn("chair", written["per_class"])
        self.assertIn("person", written["per_class"])


if __name__ == "__main__":
    unittest.main()
