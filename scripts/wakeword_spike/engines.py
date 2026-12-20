from __future__ import annotations

import glob
import os
import time
import wave
from typing import Protocol

import numpy as np

from metrics import ClipScores

SAMPLE_RATE = 16_000


class Engine(Protocol):
    name: str
    frame_length: int

    def reset(self) -> None: ...

    def score(self, frame: np.ndarray) -> float: ...

    def close(self) -> None: ...


class OpenWakeWordEngine:
    frame_length = 1280

    def __init__(self, model: str) -> None:
        from openwakeword.model import Model

        self.name = f"openwakeword:{os.path.basename(model)}"
        self._model = Model(wakeword_models=[resolve_openwakeword_model(model)], inference_framework="onnx")

    def reset(self) -> None:
        self._model.reset()

    def score(self, frame: np.ndarray) -> float:
        return float(max(self._model.predict(frame).values()))

    def close(self) -> None:
        pass


class PorcupineEngine:
    def __init__(self, access_key: str, keyword: str | None, keyword_path: str | None, sensitivity: float) -> None:
        import pvporcupine

        self._create = pvporcupine.create
        self._args: dict = {"access_key": access_key, "sensitivities": [sensitivity]}
        if keyword_path:
            self._args["keyword_paths"] = [keyword_path]
        else:
            self._args["keywords"] = [keyword]
        self._porcupine = self._create(**self._args)
        self.name = f"porcupine:{keyword_path or keyword}@{sensitivity}"
        self.frame_length = self._porcupine.frame_length

    def reset(self) -> None:
        # Porcupine has no reset call: start a fresh instance so no audio state carries over from the last clip.
        self._porcupine.delete()
        self._porcupine = self._create(**self._args)

    def score(self, frame: np.ndarray) -> float:
        return 1.0 if self._porcupine.process(frame.tolist()) >= 0 else 0.0

    def close(self) -> None:
        self._porcupine.delete()


def resolve_openwakeword_model(model: str) -> str:
    """A path, or a pretrained name such as "alexa" (downloaded on first use)."""
    if os.path.isfile(model):
        return model
    import openwakeword
    import openwakeword.utils

    folder = os.path.join(os.path.dirname(openwakeword.__file__), "resources", "models")
    pattern = os.path.join(folder, f"{model}_v*.onnx")
    if not glob.glob(pattern):
        openwakeword.utils.download_models(model_names=[model])
    matches = sorted(glob.glob(pattern))
    if not matches:
        raise FileNotFoundError(f"no pretrained openWakeWord model named {model!r}")
    return matches[-1]


def read_wav(path: str) -> np.ndarray:
    with wave.open(path, "rb") as wav:
        if (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) != (SAMPLE_RATE, 1, 2):
            raise ValueError(
                f"{path}: need 16 kHz, mono, 16-bit. Convert with: "
                f"ffmpeg -i in.wav -ar 16000 -ac 1 -sample_fmt s16 out.wav"
            )
        return np.frombuffer(wav.readframes(wav.getnframes()), dtype=np.int16)


def score_clip(
    engine: Engine, samples: np.ndarray, name: str, preamble_s: float = 1.0, post_s: float = 0.0
) -> tuple[ClipScores, float]:
    """Streams a clip through the engine. Returns its scores (clip time) and the seconds spent processing."""
    pre = np.zeros(int(preamble_s * SAMPLE_RATE), dtype=np.int16)
    post = np.zeros(int(post_s * SAMPLE_RATE), dtype=np.int16)
    stream = np.concatenate([pre, samples, post])
    engine.reset()
    scores: list[tuple[float, float]] = []
    spent = 0.0
    step = engine.frame_length
    for start in range(0, len(stream) - step + 1, step):
        began = time.perf_counter()
        value = engine.score(stream[start : start + step])
        spent += time.perf_counter() - began
        end_s = (start + step) / SAMPLE_RATE - preamble_s
        if end_s > 0:
            scores.append((end_s, value))
    duration_s = len(samples) / SAMPLE_RATE
    return ClipScores(name, duration_s, scores), spent


def list_wavs(folder: str) -> list[str]:
    return sorted(glob.glob(os.path.join(folder, "**", "*.wav"), recursive=True))
