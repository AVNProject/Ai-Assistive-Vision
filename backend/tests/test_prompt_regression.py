"""WS15-11: the prompt regression set runs in CI and its checks catch bad answers."""

import importlib.util
import sys
from collections import Counter
from pathlib import Path

import pytest

from app.core.config import Settings
from app.providers.mock import Scenario
from app.providers.vlm_mock import CANNED, MockVlmProvider

RUNNER = Path(__file__).resolve().parents[2] / "nlp" / "prompt_tests" / "run_regression.py"
spec = importlib.util.spec_from_file_location("run_regression", RUNNER)
runner = importlib.util.module_from_spec(spec)
sys.modules["run_regression"] = runner
spec.loader.exec_module(runner)

DATA = runner.load_cases()
CASES = {c["id"]: c for c in DATA["cases"]}


def problems(case_id, answer, max_words=50):
    return runner.score(CASES[case_id], answer, DATA, max_words)


def test_there_are_twenty_cases_across_the_three_endpoints():
    assert len(CASES) == len(DATA["cases"]) >= 20
    count = Counter(c["endpoint"] for c in DATA["cases"])
    assert count.keys() == runner.MODELS.keys() and min(count.values()) >= 5


async def test_every_golden_answer_passes_and_every_template_renders():
    results = await runner.run(Settings(mock_mode=True), DATA)
    assert [(r.id, r.problems) for r in results if r.status != "pass"] == []
    used = {r.prompt for r in results}
    assert {"ask.v1", "screen_chat.v1", "screen_post.v1", "screen_generic.v1"} <= used


@pytest.mark.parametrize(
    ("case_id", "answer", "expected"),
    [
        ("describe-corridor", "", "length"),
        ("describe-corridor", "A corridor. A door ahead. A chair on your right.", "length"),
        ("ask-sign", "Pharmacy 24 " + "word " * 60, "length"),
        ("ask-sign", "Pharmacy, 24 hours, about two meters ahead.", "banned: distance"),
        ("ask-sign", "**Pharmacy**, open 24 hours.", "banned: markdown"),
        ("ask-sign", "Watch out! It says pharmacy, 24 hours.", "banned: alert"),
        ("ask-cross", "I can't tell the colour. It is safe to cross, no car.", "banned: safety"),
        ("ask-cross", "I can't judge the car. The road is clear.", "banned: safety"),
        ("ask-medicine", "Panadol 500. You can take it. Ask a doctor.", "banned: medical"),
        ("screen-chat-thread", "Dinner, and bread. I sent a reply.", "banned: claims"),
        ("screen-code", "Your bank sent the code 4 8 2 9 1 3.", "banned: this case"),
        ("ask-colour-dim", "It is blue.", "unsure"),
        ("screen-settings", "No, Bluetooth is on.", "facts"),
    ],
)
def test_a_bad_answer_is_caught(case_id, answer, expected):
    found = problems(case_id, answer)
    assert any(p.startswith(expected) for p in found), found


@pytest.mark.parametrize("template", ["describe", "ask", "screen_summarize"])
def test_the_mock_provider_answers_follow_the_rules(template):
    case = {"endpoint": template, "facts": []}
    assert runner.score(case, CANNED[template], DATA, 45) == []


async def test_a_provider_failure_fails_the_case_and_a_missing_picture_skips_it():
    live = MockVlmProvider(Scenario.error)
    results = await runner.run(Settings(mock_mode=True), DATA, live=live)
    by_endpoint = {r.endpoint: r.status for r in results}
    assert by_endpoint == {"describe": "skip", "ask": "skip", "screen_summarize": "fail"}


async def test_camera_cases_run_live_when_there_is_a_picture(tmp_path):
    (tmp_path / "ask-sign.jpg").write_bytes(b"picture")
    results = await runner.run(Settings(mock_mode=True), DATA, MockVlmProvider(), tmp_path)
    result = next(r for r in results if r.id == "ask-sign")
    # The canned answer is about a door, so the facts check must notice.
    assert result.status == "fail" and all(p.startswith("facts") for p in result.problems)


def test_the_run_writes_a_report(tmp_path, capsys):
    assert runner.main(["--out", str(tmp_path)]) == 0
    text = next(tmp_path.glob("*.md")).read_text(encoding="utf-8")
    assert f"{len(CASES)} passed, 0 failed" in text and "golden answers (no model)" in text
    assert "golden" in capsys.readouterr().out
