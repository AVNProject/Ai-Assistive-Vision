# Computer vision (WS-05, WS-06, WS-09, WS-10, WS-24)

- `training/` — fine-tuning scripts (detector, currency classifier). Runs tracked in Weights & Biases.
- `export/` — export to LiteRT (TFLite) or ONNX, plus a check that the exported model matches `models/manifest.json` input/output.
- `eval/` — evaluation on frozen held-out sets: precision/recall per class, latency per device, reports committed as Markdown.

Data never goes in Git (see `datasets/README.md`). Licence decision for the detector: TD-001 (resolved, AGPL-3.0 accepted — see `docs/decisions/TD-001-yolov8n-reference-model.md` and `NOTICE.md`).

Egyptian vehicle/hazard collection, Commons import, iPhone capture, annotation classes and
session-level split policy are documented under `datasets/`. The Commons importer downloads only
explicit CC0/Public Domain/CC BY/CC BY-SA candidates and records attribution; it does not produce
labels. The locally captured, labeled, session-separated Egyptian set is the required source for
final local-scene detector evaluation. COCO remains generic pretraining, and MOT17 remains tracking
association evaluation.

## Current local data workflows

Prepare the already downloaded COCO train/validation images and annotations as a YOLO-format
starter subset (the images are symlinked, not duplicated):

```sh
python3 computer_vision/training/prepare_coco_yolo.py --split both
```

The default classes are person, common vehicles, bench/chair, fire hydrant, stop sign and parking
meter. This is a starter subset; the final hazard label set still needs the WS-24 labeling
guidelines. Generated labels, the YAML manifest and class counts go under ignored
`datasets/prepared/avn_coco/`.

The MOT17 association baseline can be replayed without image loading using the benchmark's
FRCNN detections and ground truth:

```sh
python3 computer_vision/eval/evaluate_mot17_iou_tracker.py
```

It writes `eval/mot17_iou_tracker_report.md`. The script needs NumPy and SciPy. This measures the
association baseline separately from detector quality; MOT17 has pedestrian sequences only and
does not validate vehicle approach or chest-mounted Egyptian street scenes. Detector training and
on-device export remain gated on a model-training machine (TD-001's licence question is resolved).

## Detector and tracker pipeline (WS-05, WS-06)

This section is for a new teammate or a grader: what runs on the phone, which models, how they
were made, which numbers control them, and what the pipeline does **not** do.

### What runs, in order

All of it is Kotlin under `android/app/src/main/kotlin/avn/app/`. Boxes only: after
preprocessing no stage sees pixels, and no stage stores a frame.

| Step | Class | What it does |
| --- | --- | --- |
| 1 | `camera/CameraXFrameSource` | `Flow<Frame>` from CameraX, drop-oldest; a busy pipeline drops frames, never queues them (`pipeline/DetectionPipeline`). |
| 2 | `vision/FramePreprocessor` | YUV_420_888 -> upright, letterboxed `[1,3,640,640]` float CHW, values 0..1. |
| 3 | `vision/YoloV8OnnxDetector` x2 inside `vision/CompositeDetector` | ONNX Runtime (CPU/XNNPACK) runs the general model and the pothole model on the same frame and concatenates the boxes. |
| 4 | `vision/YoloDecoder` | Decodes `[1,84,8400]` / `[1,37,8400]`, confidence filter, NMS, maps boxes back to frame pixels, applies `classMap`. |
| 5 | `vision/DetectionPostprocessor` (`PostprocessingDetector`) | Keeps only the spec labels, per-class minimum confidence, drops degenerate boxes, caps the count. |
| 6 | `vision/IouTracker` + `TrackLifecycle` | ByteTrack-style IoU association: high-confidence boxes match first and may start tracks; low-confidence boxes can only recover an existing track. IDs never reused. |
| 7 | `vision/ApproachDetector` (inside the tracker) + `MotionEstimator` | Sets `Track.approaching` from sustained box-area growth of a vehicle; a stricter threshold while the user walks. |
| 8 | `vision/BoxSmoother` | Per-track exponential smoothing so the band does not flicker. |
| 9 | `vision/SideEstimator`, `vision/DistanceBander` | Side = box centre in frame thirds; band = `near / medium / far` from box height ratio and bottom-edge ratio, per class. |
| 10 | `vision/TrackEventBuilder` | One `Event` per track on first sight, then only when the side changes or the band gets nearer. `risk` is sent as 0; the engine scores it. |
| 11 | `EngineInput.submit` | The priority engine is the only thing that can speak. |

The seams (`Detector`, `Tracker`, `EventBuilder`, `FrameSource`) each have a fake, chosen by DI.
`-Pavn.realSeams=detector,tracker,camera` (the default) uses the real ones; `-Pavn.realSeams=`
gives all fakes for laptop-only work.

### Models

Pinned in `models/manifest.json` (version, SHA-256, licence, source notes). Weights are never in
Git; `scripts/fetch_models.py` fetches and checks them, and both entries have `url: null`, so they
are placed by hand for now (see `models/README.md`).

| Model | File | Input -> output | Classes used | Licence |
| --- | --- | --- | --- | --- |
| General: Ultralytics YOLO11m, stock COCO weights, dynamic INT8 | `yolo11m_int8_coco_stock.onnx` (~20.6 MB) | `[1,3,640,640]` -> `[1,84,8400]` (xywh + 80 COCO scores) | person, bicycle/car/motorcycle/bus/truck (-> `transportation`), bench, chair, fire hydrant, stop sign, parking meter | AGPL-3.0 |
| Pothole: `keremberke/yolov8n-pothole-segmentation` | `pothole_keremberke_n.onnx` | `[1,3,640,640]` -> `[1,37,8400]` (xywh + 1 score + 32 mask rows, ignored) | pothole | AGPL-3.0 (YOLOv8 derivative); data CC BY 4.0 |

Why these two: the manifest's `source` field records the size/speed/accuracy trade-offs that were
tried (yolov8n -> s -> m -> l, an own fine-tune that starved bench/chair, then YOLO11m INT8). A
dedicated pothole model replaced the general model's own pothole class (recall 0.696 from 90 stock
photos).

### How the model files are made (export)

Both files can be rebuilt from the public checkpoints with `ultralytics` (the pinned files used
8.4.172, see the manifest) and `onnxruntime` (`computer_vision/export/requirements.txt`):

```python
from ultralytics import YOLO
from onnxruntime.quantization import QuantType, quantize_dynamic

# General: stock YOLO11m -> ONNX (640, opset 12) -> dynamic INT8 (QUInt8 weights)
fp32 = YOLO("yolo11m.pt").export(format="onnx", imgsz=640, opset=12, simplify=False)
quantize_dynamic(fp32, "yolo11m_int8_coco_stock.onnx", weight_type=QuantType.QUInt8)

# Pothole: the Hugging Face repo hosts only best.pt -> ONNX (640, opset 12)
YOLO("best.pt").export(format="onnx", imgsz=640, opset=12, simplify=False)  # rename to pothole_keremberke_n.onnx
```

A rebuild works in the app (it was used for the AVN-11 emulator run on 1 Dec), but it is **not
byte-identical** to the pinned files: a different `ultralytics`/`onnxruntime` version gives a
different SHA-256, so `fetch_models.py` rejects it. Use the team's pinned files for anything you
report; a rebuilt file is for local testing only, and never goes in Git.

`computer_vision/export/` is the older generic export tool (ONNX + TFLite fp16/int8 with an output
check against PyTorch). LiteRT/TFLite was measured against ONNX Runtime in
`android/docs/perf/detector-latency.md`; ONNX Runtime stays the shipped path.

### Thresholds and where they live

Never hard-coded: every number is in `android/app/src/main/resources/config/`.

| File | Key numbers | Status |
| --- | --- | --- |
| `detector.json` | confidence 0.35, NMS IoU 0.5, 7 kept classes, `classMap` vehicles -> `transportation` | Used for the self-computed mAP below |
| `detector_pothole.json` | confidence 0.25, NMS IoU 0.45 | Used for the self-computed mAP below |
| `postprocess.json` | min confidence 0.35 default, 0.40 person and transportation, 0.30 pothole; max 50 boxes | PROPOSED, tune on the WS-24 set |
| `tracker.json` | high 0.45, low 0.10, match IoU 0.30, lost after 8 frames or 1500 ms, history 6 (AVN-44 raises it to 10 = 1 s, see `eval/approach_flag_report.md` once merged); approach: 5 observations over >= 350 ms, area x1.35 (x1.65 while walking) | Starting values |
| `smoothing.json` | alpha 0.5, reset IoU 0.3 | PROPOSED |
| `bands.json` | near/medium by height ratio and bottom-edge ratio; separate rows for person, vehicle, chair | Calibrated for the chest mount, not yet on field clips |

### Labels the app can say

`person`, `transportation` (spoken as vehicle), `bench`, `chair`, `fire hydrant`, `stop sign`,
`parking meter`, `pothole`. Every other COCO label is dropped in post-processing, so the app never
talks about a "cat" or a "tv".

### Measured results

| What | Result | Where |
| --- | --- | --- |
| General model, 5000 COCO val2017 images, app's 7 merged classes, production thresholds | mAP50 0.737, mAP50-95 0.620 (bench 0.470, chair 0.465 are the weakest) | `eval/map_eval_report.md` |
| Pothole model, its 10 held-out images | mAP50 0.884, mAP50-95 0.418 (n=10, directional only) | `eval/map_eval_report.md` |
| Tracker association, MOT17 train, FRCNN detections | IDF1 0.499 over 5316 frames | `eval/mot17_iou_tracker_report.md` |
| Latency, both models | ~333 ms/frame combined on an arm64 emulator (ONNX Runtime CPU) | `eval/map_eval_report.md`, `android/docs/perf/detector-latency.md` |

### Licence decision

TD-001 is resolved: AGPL-3.0 is accepted for both detectors and the app's source is public, see
`docs/decisions/TD-001-yolov8n-reference-model.md` and `NOTICE.md`. A field-test APK must bundle
`NOTICE.md` before it is given to anyone (`docs/privacy-checklist.md` item P6 once merged).

### Limits (read before promising anything)

- **No metric distance, speed or time-to-collision.** Hazards are `near | medium | far` from box
  size and position on a fixed chest mount. A different mount height or tilt changes the bands;
  the numbers in `bands.json` are not meters and must never be spoken as meters.
- **"Approaching" is a trend flag only**: sustained growth of a vehicle box over at least 5
  observations. It says nothing about how fast or how soon, and walking towards a parked car can
  still look like growth (the higher walking threshold reduces, not removes, this).
- **Not validated on Egyptian streets yet.** COCO and MOT17 are generic; the local, labelled,
  session-separated Egyptian set (`datasets/`, WS-24) is the required evaluation and does not
  exist yet.
- **No physical-phone numbers.** Every latency number is from an emulator; NPU/NNAPI, thermals and
  battery are unmeasured.
- bench and chair stay weak (AP ~0.47) on every public detector; a missed chair is a real risk, so
  the app must not be described as a replacement for a cane or a guide dog.
- The pothole model was trained on 90 images and has seen no Egyptian roads.
