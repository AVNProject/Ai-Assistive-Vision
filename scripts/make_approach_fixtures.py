#!/usr/bin/env python3
"""Generate the WS06-05 (AVN-44) labelled approach clips in tests/fixtures/approach/.

Authored, not recorded: each clip is one tracked object whose box follows a scripted path, with a
little deterministic jitter (fixed seed, same output every run). Each file uses the WS05-03
detection-sequence format (tests/fixtures/detections/detection_sequence.schema.json), so the
app's DetectionSequences.parse reads it unchanged.

labels.json holds, for every clip: the truth (`approaching`: is the object getting closer), whether
the user is walking (the tracker then uses the stricter growth threshold), and `flagExpected`:
whether the tracker raises the flag at any frame of the clip with the shipped config/tracker.json.
The two differ only for clips marked `knownMiss`, which say why. ApproachFlagTest replays every clip through the real
IouTracker and checks the flag against these labels; computer_vision/eval/approach_flag_report.md
records the results.

Usage:  python scripts/make_approach_fixtures.py
"""
from __future__ import annotations

import json
import random
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "tests" / "fixtures" / "approach"
W, H = 1080, 1920
STEP_MS = 100


def box(label: str, conf: float, x: float, y: float, w: float, h: float) -> dict:
    x, y = max(0.0, x), max(0.0, y)
    w, h = min(w, W - x), min(h, H - y)
    return {"label": label, "confidence": round(conf, 3), "x": round(x, 1), "y": round(y, 1), "w": round(w, 1), "h": round(h, 1)}


def path(label, start, end, frames, rng, jitter=0.0, conf=0.8, missing=()):
    """start/end = (centre x, bottom y, w, h); linear in between, with relative size jitter."""
    out = []
    for i in range(frames):
        t = i / (frames - 1)
        cx, by, w, h = (a + (b - a) * t for a, b in zip(start, end))
        if jitter:
            k = 1 + rng.uniform(-jitter, jitter)
            w, h = w * k, h * k
        dets = [] if i in missing else [box(label, conf, cx - w / 2, by - h, w, h)]
        out.append({"timestampMs": i * STEP_MS, "detections": dets})
    return out


def clip(name, description, label, frames, band, side):
    return {
        "name": name,
        "description": description,
        "source": "authored",
        "frameWidth": W,
        "frameHeight": H,
        "expected": [{"label": label, "band": band, "side": side}],
        "frames": frames,
    }


def main() -> None:
    rng = random.Random(44)
    clips, labels = [], {}

    def add(name, description, label, frames, band, side, approaching, user_moving=False, miss=None):
        clips.append(clip(name, description, label, frames, band, side))
        entry = {"label": label, "approaching": approaching, "userMoving": user_moving, "flagExpected": approaching}
        if miss:
            entry["flagExpected"] = not approaching
            entry["knownMiss"] = miss
        labels[name] = entry

    # True: vehicles that get closer while the user stands still.
    add("car_approach_center", "Car straight ahead, area grows about 2.5x in 1.1 s.", "car",
        path("car", (540, 1000, 220, 160), (540, 1250, 350, 255), 12, rng, 0.02), "medium", "center", True)
    add("transportation_approach_left", "Real-detector label 'transportation' on the left, grows about 2x.", "transportation",
        path("transportation", (200, 1000, 200, 150), (260, 1200, 285, 215), 12, rng, 0.02), "medium", "left", True)
    add("bus_approach_with_gap", "Bus on the right grows about 2.4x; detector misses frames 5 and 6.", "bus",
        path("bus", (880, 1000, 260, 220), (840, 1300, 400, 340), 14, rng, 0.02, missing=(5, 6)), "near", "right", True)
    add("car_approach_while_walking", "User walks, car still grows about 2.5x, above the walking threshold.", "car",
        path("car", (540, 1000, 220, 160), (540, 1250, 350, 255), 12, rng, 0.02), "medium", "center", True, True,
        miss="Known miss: about 1.5x growth per 0.5 s stays under the walking threshold (1.65), which is there so a parked car "
             "does not alarm while the user walks towards it. Same clip with the user standing is flagged.")
    add("car_fast_approach_while_walking", "User walks, car grows about 4x in 1.1 s: flagged despite the walking threshold.", "car",
        path("car", (540, 950, 200, 145), (540, 1300, 400, 290), 12, rng, 0.02), "near", "center", True, True)

    # False: nothing getting closer.
    add("car_parked_jitter", "Parked car, same size, detector jitter of +-5% per frame.", "car",
        path("car", (300, 1100, 300, 220), (300, 1100, 300, 220), 14, rng, 0.05), "medium", "left", False)
    add("car_receding", "Car drives away, area shrinks to about 0.4x.", "car",
        path("car", (540, 1300, 400, 300), (540, 1050, 250, 190), 12, rng, 0.02), "medium", "center", False)
    add("car_passing_lateral", "Car crosses left to right at the same distance; no growth.", "car",
        path("car", (150, 1100, 280, 200), (930, 1100, 280, 200), 14, rng, 0.03), "medium", "right", False)
    add("car_parked_user_walking", "User walks past a parked car: ego-motion grows the box about 1.5x, below the walking threshold.", "car",
        path("car", (850, 1050, 220, 160), (870, 1120, 268, 196), 12, rng, 0.01), "medium", "right", False, True)
    add("person_approach", "Person walks towards the user and grows about 3x: not a vehicle, never flagged.", "person",
        path("person", (540, 1100, 120, 300), (540, 1500, 210, 520), 12, rng, 0.02), "near", "center", False)
    add("car_too_brief", "Car seen for only 3 frames while growing: too few observations to call it.", "car",
        path("car", (540, 1000, 220, 160), (540, 1100, 300, 220), 3, rng, 0.0), "medium", "center", False)

    OUT.mkdir(parents=True, exist_ok=True)
    for c in clips:
        (OUT / f"{c['name']}.json").write_text(json.dumps(c, indent=2) + "\n", encoding="utf-8", newline="\n")
    (OUT / "labels.json").write_text(json.dumps({
        "_comment": "WS06-05 / AVN-44: per clip, approaching = truth, userMoving = user walking, flagExpected = the tracker raises the flag at some frame with the shipped config (differs from the truth only where knownMiss explains why). Authored clips, see scripts/make_approach_fixtures.py.",
        "clips": labels,
    }, indent=2) + "\n", encoding="utf-8", newline="\n")
    print(f"wrote {len(clips)} clips + labels.json to {OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
