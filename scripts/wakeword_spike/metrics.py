from __future__ import annotations

from dataclasses import dataclass, field
from math import ceil
from statistics import median

Scores = list[tuple[float, float]]


@dataclass
class ClipScores:
    name: str
    duration_s: float
    scores: Scores


@dataclass
class Result:
    setting: float
    positives: int = 0
    hits: int = 0
    latencies_ms: list[float] = field(default_factory=list)
    negative_hours: float = 0.0
    false_triggers: int = 0

    @property
    def miss_rate(self) -> float:
        return 1.0 - self.hits / self.positives if self.positives else float("nan")

    @property
    def false_per_hour(self) -> float:
        return self.false_triggers / self.negative_hours if self.negative_hours else float("nan")

    @property
    def latency_median_ms(self) -> float:
        return median(self.latencies_ms) if self.latencies_ms else float("nan")

    @property
    def latency_p95_ms(self) -> float:
        if not self.latencies_ms:
            return float("nan")
        ordered = sorted(self.latencies_ms)
        return ordered[max(0, ceil(0.95 * len(ordered)) - 1)]


def detections(scores: Scores, threshold: float, cooldown_s: float) -> list[float]:
    """Times at which the score reaches the threshold, one per utterance (a cooldown follows each detection)."""
    found: list[float] = []
    last: float | None = None
    for time_s, score in scores:
        if score >= threshold and (last is None or time_s - last >= cooldown_s):
            found.append(time_s)
            last = time_s
    return found


def evaluate(
    positives: list[ClipScores],
    negatives: list[ClipScores],
    setting: float,
    cooldown_s: float = 2.0,
    tail_pad_s: float = 0.3,
) -> Result:
    """Positives hold one wake phrase that ends tail_pad_s before the clip ends. Negatives hold none."""
    result = Result(setting=setting, positives=len(positives))
    for clip in positives:
        found = detections(clip.scores, setting, cooldown_s)
        if found:
            result.hits += 1
            result.latencies_ms.append((found[0] - (clip.duration_s - tail_pad_s)) * 1000)
    for clip in negatives:
        result.negative_hours += clip.duration_s / 3600
        result.false_triggers += len(detections(clip.scores, setting, cooldown_s))
    return result
