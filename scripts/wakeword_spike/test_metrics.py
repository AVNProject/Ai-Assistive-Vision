import unittest

import numpy as np

from engines import SAMPLE_RATE, score_clip
from metrics import ClipScores, detections, evaluate


class FakeEngine:
    name = "fake"
    frame_length = 1600

    def __init__(self, scripted):
        self.scripted = scripted
        self.calls = 0
        self.resets = 0

    def reset(self):
        self.resets += 1

    def score(self, frame):
        value = self.scripted(self.calls)
        self.calls += 1
        return value

    def close(self):
        pass


class DetectionTest(unittest.TestCase):
    def test_threshold_and_cooldown(self):
        scores = [(0.1, 0.2), (0.2, 0.9), (0.3, 0.95), (1.0, 0.9), (2.5, 0.8)]
        self.assertEqual(detections(scores, 0.5, 2.0), [0.2, 2.5])
        self.assertEqual(detections(scores, 0.5, 0.5), [0.2, 1.0, 2.5])
        self.assertEqual(detections(scores, 0.99, 2.0), [])

    def test_score_at_the_threshold_counts(self):
        self.assertEqual(detections([(0.5, 0.5)], 0.5, 1.0), [0.5])


class EvaluateTest(unittest.TestCase):
    def test_hits_misses_and_latency(self):
        hit = ClipScores("a", 2.0, [(1.0, 0.1), (1.9, 0.9)])
        early = ClipScores("b", 2.0, [(1.5, 0.9)])
        miss = ClipScores("c", 2.0, [(1.0, 0.1), (2.0, 0.2)])
        result = evaluate([hit, early, miss], [], 0.5, tail_pad_s=0.3)
        self.assertEqual(result.positives, 3)
        self.assertEqual(result.hits, 2)
        self.assertAlmostEqual(result.miss_rate, 1 / 3)
        self.assertAlmostEqual(result.latencies_ms[0], 200.0)
        self.assertAlmostEqual(result.latencies_ms[1], -200.0)
        self.assertAlmostEqual(result.latency_median_ms, 0.0)

    def test_false_triggers_per_hour(self):
        noise = ClipScores("n", 1800.0, [(10.0, 0.9), (100.0, 0.9), (101.0, 0.9)])
        result = evaluate([], [noise, ClipScores("m", 1800.0, [])], 0.5, cooldown_s=2.0)
        self.assertEqual(result.false_triggers, 2)
        self.assertAlmostEqual(result.negative_hours, 1.0)
        self.assertAlmostEqual(result.false_per_hour, 2.0)

    def test_percentile_uses_the_nearest_rank(self):
        clips = [ClipScores(str(i), 1.0, [(0.7 + i / 1000, 1.0)]) for i in range(20)]
        result = evaluate(clips, [], 0.5, tail_pad_s=0.0)
        self.assertEqual(len(result.latencies_ms), 20)
        self.assertAlmostEqual(result.latency_p95_ms, result.latencies_ms[18])

    def test_empty_sets_do_not_divide_by_zero(self):
        result = evaluate([], [], 0.5)
        self.assertNotEqual(result.miss_rate, result.miss_rate)
        self.assertNotEqual(result.false_per_hour, result.false_per_hour)


class ScoreClipTest(unittest.TestCase):
    def test_clip_time_excludes_the_preamble_and_includes_the_post_silence(self):
        engine = FakeEngine(lambda call: 0.0)
        samples = np.zeros(SAMPLE_RATE, dtype=np.int16)
        clip, spent = score_clip(engine, samples, "x", preamble_s=1.0, post_s=1.0)
        self.assertEqual(engine.resets, 1)
        self.assertAlmostEqual(clip.duration_s, 1.0)
        self.assertAlmostEqual(clip.scores[0][0], 0.1)
        self.assertAlmostEqual(clip.scores[-1][0], 2.0)
        self.assertGreaterEqual(spent, 0.0)

    def test_a_detection_after_the_phrase_has_positive_latency(self):
        engine = FakeEngine(lambda call: 1.0 if call == 21 else 0.0)
        samples = np.zeros(SAMPLE_RATE, dtype=np.int16)
        clip, _ = score_clip(engine, samples, "x", preamble_s=1.0, post_s=1.0)
        result = evaluate([clip], [], 0.5, tail_pad_s=0.0)
        self.assertEqual(result.hits, 1)
        self.assertAlmostEqual(result.latencies_ms[0], 200.0, places=3)


class PorcupineResetTest(unittest.TestCase):
    """pvporcupine is replaced by a stub so the test runs without the SDK or an AccessKey."""

    def test_reset_starts_a_fresh_instance_and_frees_the_old_one(self):
        import sys
        import types

        made = []

        class StubPorcupine:
            frame_length = 512

            def __init__(self, **kwargs):
                self.kwargs = kwargs
                self.deleted = False
                made.append(self)

            def process(self, pcm):
                return -1

            def delete(self):
                self.deleted = True

        stub = types.ModuleType("pvporcupine")
        stub.create = lambda **kwargs: StubPorcupine(**kwargs)
        saved = sys.modules.get("pvporcupine")
        sys.modules["pvporcupine"] = stub
        try:
            from engines import PorcupineEngine

            engine = PorcupineEngine("key", "alexa", None, 0.5)
            engine.reset()
            self.assertEqual(len(made), 2)
            self.assertTrue(made[0].deleted)
            self.assertFalse(made[1].deleted)
            self.assertEqual(made[1].kwargs, {"access_key": "key", "sensitivities": [0.5], "keywords": ["alexa"]})
            self.assertEqual(engine.frame_length, 512)
        finally:
            if saved is None:
                del sys.modules["pvporcupine"]
            else:
                sys.modules["pvporcupine"] = saved


if __name__ == "__main__":
    unittest.main()
