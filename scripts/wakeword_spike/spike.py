from __future__ import annotations

import argparse
import json
import os
import sys

from engines import (
    OpenWakeWordEngine,
    PorcupineEngine,
    list_wavs,
    read_wav,
    score_clip,
)
from metrics import ClipScores, Result, evaluate

POST_SILENCE_S = 1.0


def score_folder(engine, folder: str, post_s: float) -> tuple[list[ClipScores], float, float]:
    clips: list[ClipScores] = []
    spent = 0.0
    audio = 0.0
    for path in list_wavs(folder):
        samples = read_wav(path)
        clip, seconds = score_clip(engine, samples, os.path.basename(path), post_s=post_s)
        clips.append(clip)
        spent += seconds
        audio += clip.duration_s
    return clips, spent, audio


def table(engine_name: str, results: list[Result], cpu_rtf: float) -> str:
    lines = [
        f"Engine: {engine_name}",
        f"Real-time factor on this computer: {cpu_rtf:.4f} (processing time divided by audio time; lower is cheaper)",
        "",
        "| Setting | Positives | Hits | Miss rate | Negative hours | False triggers | False triggers per hour "
        "| Latency median (ms) | Latency p95 (ms) |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for r in results:
        lines.append(
            f"| {r.setting} | {r.positives} | {r.hits} | {r.miss_rate:.1%} | {r.negative_hours:.2f} "
            f"| {r.false_triggers} | {r.false_per_hour:.2f} | {r.latency_median_ms:.0f} | {r.latency_p95_ms:.0f} |"
        )
    return "\n".join(lines)


def run(args: argparse.Namespace) -> int:
    results: list[Result] = []
    spent_total = 0.0
    audio_total = 0.0
    if args.engine == "openwakeword":
        engine = OpenWakeWordEngine(args.model)
        positives, spent_p, audio_p = score_folder(engine, args.positives, POST_SILENCE_S)
        negatives, spent_n, audio_n = score_folder(engine, args.negatives, 0.0)
        spent_total, audio_total = spent_p + spent_n, audio_p + audio_n
        for threshold in args.settings:
            results.append(evaluate(positives, negatives, threshold, args.cooldown, args.tail_pad))
        name = engine.name
    else:
        key = os.environ.get("PICOVOICE_ACCESS_KEY")
        if not key:
            print("Set the PICOVOICE_ACCESS_KEY environment variable. Never put the key in a file.", file=sys.stderr)
            return 2
        name = f"porcupine:{args.keyword_path or args.keyword}"
        for sensitivity in args.settings:
            engine = PorcupineEngine(key, args.keyword, args.keyword_path, sensitivity)
            positives, spent_p, audio_p = score_folder(engine, args.positives, POST_SILENCE_S)
            negatives, spent_n, audio_n = score_folder(engine, args.negatives, 0.0)
            engine.close()
            spent_total += spent_p + spent_n
            audio_total += audio_p + audio_n
            results.append(evaluate(positives, negatives, 0.5, args.cooldown, args.tail_pad))
            results[-1].setting = sensitivity
    rtf = spent_total / audio_total if audio_total else float("nan")
    print(table(name, results, rtf))
    if args.out:
        os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
        payload = {
            "engine": name,
            "real_time_factor": rtf,
            "results": [
                {
                    "setting": r.setting,
                    "positives": r.positives,
                    "hits": r.hits,
                    "miss_rate": r.miss_rate,
                    "negative_hours": r.negative_hours,
                    "false_triggers": r.false_triggers,
                    "false_per_hour": r.false_per_hour,
                    "latency_median_ms": r.latency_median_ms,
                    "latency_p95_ms": r.latency_p95_ms,
                    "latencies_ms": sorted(r.latencies_ms),
                }
                for r in results
            ],
        }
        with open(args.out, "w", encoding="utf-8") as handle:
            json.dump(payload, handle, indent=2)
    return 0


def parse(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Compare wake word engines on the same recorded clips.")
    parser.add_argument("--engine", choices=["openwakeword", "porcupine"], required=True)
    parser.add_argument("--model", default="alexa", help="openWakeWord: pretrained name or path to a .onnx model")
    parser.add_argument("--keyword", default="alexa", help="Porcupine: built-in keyword")
    parser.add_argument("--keyword-path", help="Porcupine: path to a custom .ppn file")
    parser.add_argument("--positives", required=True, help="folder of clips that each contain the wake phrase once")
    parser.add_argument("--negatives", required=True, help="folder of recordings without the wake phrase")
    parser.add_argument("--settings", type=float, nargs="+", default=[0.3, 0.5, 0.7],
                        help="openWakeWord thresholds, or Porcupine sensitivities")
    parser.add_argument("--cooldown", type=float, default=2.0, help="seconds to ignore after a detection")
    parser.add_argument("--tail-pad", type=float, default=0.3, help="seconds between the end of the phrase and the clip end")
    parser.add_argument("--out", help="write the results to this JSON file")
    return parser.parse_args(argv)


if __name__ == "__main__":
    sys.exit(run(parse(sys.argv[1:])))
