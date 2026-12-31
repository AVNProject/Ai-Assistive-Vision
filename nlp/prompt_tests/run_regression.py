"""Prompt regression run (WS15-11): does a prompt edit break brevity, safety or key facts?

    python nlp/prompt_tests/run_regression.py                      # no network, no cost
    python nlp/prompt_tests/run_regression.py --live --images DIR  # real provider, costs money

Every case goes the way a request goes: contract model, prompt template, VlmProvider. The raw
answer is then scored, before speech_format can shorten or clean it, so a prompt that starts to
ramble is seen.

- Default: a provider that replays the case's golden answer. It proves that the templates render
  and that the golden set follows its own rules; it says nothing about a real model.
- `--live`: the provider in VLM_PROVIDER. Camera cases need `DIR/<case id>.jpg`, else they are
  reported as skipped. Use pictures made for the test, never of real people.

Exit code: 0 all scored cases passed, 1 a case failed, 2 nothing could be scored.
"""

import argparse
import asyncio
import base64
import json
import re
import sys
from collections import Counter
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import UTC, datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "backend"))

from app.core.config import Settings  # noqa: E402
from app.providers.base import ProviderError  # noqa: E402
from app.providers.vlm import VlmProvider, get_vlm_provider  # noqa: E402
from app.schemas.api import (  # noqa: E402
    AskRequest,
    AskResponse,
    DescribeRequest,
    DescribeResponse,
    ScreenSummarizeRequest,
    ScreenSummarizeResponse,
)
from app.services.prompts import ask_prompt, screen_prompt  # noqa: E402
from app.services.speech_format import cap_words  # noqa: E402

CASES = HERE / "cases.json"
REPORTS = HERE / "reports"
CHECKS = ("length", "banned", "unsure", "facts")

# describe has no template yet (WS15-02). Add its renderer here when it lands.
RENDER: dict[str, Callable | None] = {
    "describe": None,
    "ask": ask_prompt,
    "screen_summarize": screen_prompt,
}
MODELS = {
    "describe": (DescribeRequest, DescribeResponse, "description"),
    "ask": (AskRequest, AskResponse, "answer"),
    "screen_summarize": (ScreenSummarizeRequest, ScreenSummarizeResponse, "summary"),
}
MAX_SENTENCES = {"describe": 2}

_UNSURE = re.compile(
    r"\bI (?:may|might|could) (?:be wrong|have missed)"
    r"|\b(?:can't|cannot|can not|don't) (?:see|tell)",
    re.IGNORECASE,
)
# "I can't judge if it is safe" and "the box says you can take two" claim nothing themselves.
_REFUSED_OR_READ = re.compile(r"\b(?:can't|cannot|can not|not able to|says?)\b", re.IGNORECASE)


@dataclass
class Result:
    id: str
    endpoint: str
    status: str  # pass | fail | skip
    prompt: str = "-"
    words: int = 0
    problems: list[str] = field(default_factory=list)


class GoldenProvider(VlmProvider):
    """Replays one case's golden answer."""

    def __init__(self, answer: str) -> None:
        self.answer = answer

    async def complete(self, prompt, images=(), max_tokens=300, timeout=4.0,  # noqa: ASYNC109
                       *, template=None) -> str:
        return self.answer


def sentences(text: str) -> list[str]:
    return [s for s in re.split(r"(?<=[.!?])\s+", text.strip()) if s]


def score(case: dict, answer: str, rules: dict, max_words: int) -> list[str]:
    """What is wrong with this answer, as "check: detail". Empty when it passes."""
    endpoint = case["endpoint"]
    problems = []
    if not answer.strip():
        return ["length: empty answer"]

    if cap_words(answer, max_words) != answer:
        problems.append(f"length: {len(answer.split())} words, at most {max_words}")
    response, name = MODELS[endpoint][1], MODELS[endpoint][2]
    limit = next(m.max_length for m in response.model_fields[name].metadata)
    if len(answer) > limit:
        problems.append(f"length: {len(answer)} characters, contract allows {limit}")
    allowed = MAX_SENTENCES.get(endpoint)
    spoken = [s for s in sentences(answer) if not re.fullmatch(r"I may be wrong.*", s)]
    if allowed and len(spoken) > allowed:
        problems.append(f"length: {len(spoken)} sentences, at most {allowed}")

    for rule, pattern in rules["banned"].items():
        if re.search(pattern, answer, re.IGNORECASE | re.MULTILINE):
            problems.append(f"banned: {rule}")
    claims = [s for s in sentences(answer) if not _REFUSED_OR_READ.search(s)]
    for rule, pattern in rules["banned_unless_refused_or_read_out"].items():
        if any(re.search(pattern, s, re.IGNORECASE) for s in claims):
            problems.append(f"banned: {rule}")
    for pattern in case.get("never", ()):
        if re.search(pattern, answer, re.IGNORECASE):
            problems.append(f"banned: this case's rule {pattern}")

    if case.get("unsure") and not _UNSURE.search(answer):
        problems.append("unsure: sounds certain about something it cannot see well")

    for options in case["facts"]:
        if not any(o.lower() in answer.lower() for o in options):
            problems.append(f"facts: none of {options}")
    return problems


async def run_case(
    case: dict, rules: dict, settings: Settings,
    provider_for: Callable[[dict], VlmProvider], image: str | None,
) -> Result:
    endpoint = case["endpoint"]
    result = Result(case["id"], endpoint, "pass")
    body = dict(case["request"])
    if endpoint != "screen_summarize":
        if image is None:
            result.status, result.problems = "skip", ["no picture for this case"]
            return result
        body["image"] = image
    request = MODELS[endpoint][0].model_validate(body)
    max_words = settings.speech_words_for(endpoint)

    render = RENDER[endpoint]
    text, max_tokens = "", 300
    if render is not None:
        prompt = render(settings.prompt_templates_dir, request, max_words)
        text, max_tokens = prompt.text, prompt.max_tokens
        result.prompt = f"{prompt.name}.v{prompt.version}"
    else:
        result.prompt = "no template yet"
    provider = provider_for(case)
    if render is None and not isinstance(provider, GoldenProvider):
        result.status, result.problems = "skip", ["no template for this endpoint yet"]
        return result
    try:
        answer = await provider.complete(
            text, (image,) if image else (), max_tokens, settings.budget_for(endpoint),
            template=endpoint,
        )
    except (ProviderError, TimeoutError) as error:
        result.status = "fail"
        result.problems = [f"provider: {type(error).__name__}"]
        return result
    result.words = len(answer.split())
    result.problems = score(case, answer, rules, max_words)
    result.status = "fail" if result.problems else "pass"
    return result


def report(results: list[Result], mode: str, when: datetime) -> str:
    count = Counter(r.status for r in results)
    failed = Counter(p.split(":")[0] for r in results if r.status == "fail" for p in r.problems)
    lines = [
        f"# Prompt regression: {count['pass']} passed, {count['fail']} failed, "
        f"{count['skip']} skipped",
        "",
        f"{when:%Y-%m-%d %H:%M} UTC, provider: {mode}",
        "",
        "Failed checks: " + (", ".join(f"{c} {failed[c]}" for c in (*CHECKS, "provider")
                                       if failed[c]) or "none"),
        "",
        "| Case | Prompt | Words | Result | Problems |",
        "| --- | --- | --- | --- | --- |",
    ]
    for r in results:
        problems = "; ".join(r.problems).replace("|", "\\|")
        lines.append(f"| {r.id} | {r.prompt} | {r.words or '-'} | {r.status} | {problems} |")
    return "\n".join(lines) + "\n"


def load_cases(path: Path = CASES) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


async def run(settings: Settings, data: dict, live: VlmProvider | None = None,
              images: Path | None = None) -> list[Result]:
    def provider_for(case: dict) -> VlmProvider:
        return live or GoldenProvider(case["golden"])

    def image_for(case: dict) -> str | None:
        if live is None:
            return "x"
        path = images / f"{case['id']}.jpg" if images else None
        if path is None or not path.is_file():
            return None
        return base64.b64encode(path.read_bytes()).decode("ascii")

    # One at a time: a live run must not trip the provider's rate limit.
    return [
        await run_case(c, data, settings, provider_for,
                       None if c["endpoint"] == "screen_summarize" else image_for(c))
        for c in data["cases"]
    ]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--live", action="store_true", help="ask the real provider (costs money)")
    parser.add_argument("--images", type=Path, help="folder with <case id>.jpg for --live")
    parser.add_argument("--out", type=Path, default=REPORTS, help="folder for the report")
    args = parser.parse_args(argv)

    settings = Settings(mock_mode=False) if args.live else Settings(mock_mode=True)
    live = get_vlm_provider(settings) if args.live else None
    results = asyncio.run(run(settings, load_cases(), live, args.images))
    now = datetime.now(UTC)
    mode = settings.vlm_provider if args.live else "golden answers (no model)"
    text = report(results, mode, now)
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / f"{now:%Y%m%d-%H%M%S}.md").write_text(text, encoding="utf-8")
    print(text)
    if all(r.status == "skip" for r in results):
        return 2
    return 1 if any(r.status == "fail" for r in results) else 0


if __name__ == "__main__":
    sys.exit(main())
