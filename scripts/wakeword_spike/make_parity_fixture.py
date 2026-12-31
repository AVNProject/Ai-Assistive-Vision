"""Writes the fixture that proves the Kotlin port of openWakeWord streams audio like the Python library (WS11-05).

openWakeWord's own `Model.predict` and `AudioFeatures` run here, with the three neural networks swapped for small
formulas that both sides can compute. So the fixture checks everything around the networks (windows, overlaps, scaling,
buffers, warm-up) and needs no model download. Needs `pip install openwakeword==0.6.0` in a local `.venv`.

    .venv\\Scripts\\python make_parity_fixture.py ..\\..\\android\\app\\src\\test\\resources\\wakeword\\parity.json
"""

from __future__ import annotations

import json
import sys
from collections import defaultdict, deque
from functools import partial

import numpy as np
import openwakeword
from openwakeword.model import Model
from openwakeword.utils import AudioFeatures

FEATURES = 16
FRAMES = 40
FRAME_SAMPLES = 1280


def toy_mel(x: np.ndarray) -> list[np.ndarray]:
    """One frame per 160 samples, 3 fewer than fit (the real model's 25 ms window needs them)."""
    samples = x[0]
    count = -(-len(samples) // 160) - 3
    level = [samples[i * 160 : (i + 1) * 160].mean() for i in range(count)]
    bins = (np.arange(32) + 1) / 32
    return [(np.array(level)[:, None] * bins)[None, None].astype(np.float32)]


def toy_embedding(window: np.ndarray) -> np.ndarray:
    rows = window[0, :, :, 0]
    return np.array([rows[d % 76].mean() + rows[75][d % 32] for d in range(96)], dtype=np.float32)


def toy_phrase(features: np.ndarray) -> np.ndarray:
    weights = np.arange(1, FEATURES + 1)[:, None] * ((np.arange(96) % 7) + 1)
    return np.array([[(features[0] * weights).mean() / 1000]], dtype=np.float32)


def audio() -> np.ndarray:
    """Integers only, so Kotlin can build the same samples."""
    n = np.arange(FRAMES * FRAME_SAMPLES, dtype=np.int64)
    return ((n * 7919 + (n // 700) * 104729) % 6001 - 3000 + (n // 5000) * 150).astype(np.int16)


def main(path: str) -> None:
    features = AudioFeatures.__new__(AudioFeatures)
    features.melspec_model_predict = toy_mel
    features.embedding_model_predict = toy_embedding
    features.onnx_execution_provider = "CPUExecutionProvider"
    features.raw_data_buffer = deque(maxlen=160_000)
    features.melspectrogram_max_len = 970
    features.melspectrogram_buffer = np.ones((76, 32))
    features.accumulated_samples = 0
    features.raw_data_remainder = np.empty(0)
    features.feature_buffer_max_len = 120
    warm_up = ((np.arange(64_000) * 31) % 2000 - 1000).astype(np.int16)
    mel = features._get_melspectrogram(warm_up)
    features.feature_buffer = np.vstack(
        [toy_embedding(mel[i : i + 76][None, :, :, None]) for i in range(0, len(mel) - 75, 8)]
    )

    model = Model.__new__(Model)
    model.preprocessor = features
    model.models = {"toy": None}
    model.model_inputs = {"toy": FEATURES}
    model.model_outputs = {"toy": 1}
    model.class_mapping = {"toy": {"0": "toy"}}
    model.model_prediction_function = {"toy": lambda x: [toy_phrase(x)]}
    model.prediction_buffer = defaultdict(partial(deque, maxlen=30))
    model.custom_verifier_models = {}
    model.speex_ns = None
    model.vad_threshold = 0

    samples = audio()
    scores = [
        float(model.predict(samples[i * FRAME_SAMPLES : (i + 1) * FRAME_SAMPLES])["toy"]) for i in range(FRAMES)
    ]
    with open(path, "w", encoding="utf-8", newline="\n") as out:
        json.dump(
            {
                "source": "openwakeword 0.6.0 Model.predict with toy networks (scripts/wakeword_spike/make_parity_fixture.py)",
                "featureFrames": FEATURES,
                "scores": scores,
            },
            out,
            indent=2,
        )
        out.write("\n")
    print(openwakeword.__name__, len(scores), scores[:8], scores[-2:])


if __name__ == "__main__":
    main(sys.argv[1])
