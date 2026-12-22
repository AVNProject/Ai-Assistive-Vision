"""WS15-05: AI answers leave the backend as short plain sentences."""

import re

import httpx
import pytest

from app.core.config import Settings, get_settings
from app.core.deps import get_provider
from app.main import create_app
from app.services.gateway import FALLBACKS
from app.services.speech_format import HEDGE, cap_words, format_answer, strip_markdown, to_speech

WORDS = 30
N = range(20)
SENTENCE = "There is a wooden table with a blue cup near the window."

# Ten long, badly formatted answers of the kind a VLM returns.
LONG_INPUTS = {
    "bullets": "Here is what I see:\n" + "\n".join(f"- **Item {i}** on the shelf" for i in N),
    "star_bullets": "\n".join(f"* a red box number {i}" for i in range(25)),
    "numbered": "\n".join(f"{i}. Walk past the desk" for i in range(1, 25)),
    "headers": "\n\n".join(f"## Part {i}\n{SENTENCE}" for i in range(8)),
    "prose": " ".join([SENTENCE] * 20),
    "links": " ".join(f"See [page {i}](https://example.com/a_{i}?q=1) for more." for i in N),
    "raw_urls": " ".join(f"The menu is at https://example.com/m/{i}. It is long." for i in N),
    "table": "| Drink | Price |\n|---|:---:|\n" + "\n".join(f"| Tea {i} | {i} |" for i in N),
    "code": "```text\n" + "\n".join([SENTENCE] * 12) + "\n```",
    "one_sentence": "I see " + ", ".join(f"chair {i}" for i in range(80)),
}


@pytest.mark.parametrize("text", LONG_INPUTS.values(), ids=LONG_INPUTS.keys())
def test_long_answers_become_short_plain_sentences(text):
    out = to_speech(text, WORDS)
    assert out and len(out.split()) <= WORDS
    assert out.endswith((".", "!", "?"))
    assert not re.search(r"[*#`|\[\]\n]|https?:|www\.|^\s*[-+]\s|^\d+[.)]\s", out)


def test_the_cut_is_at_a_sentence_boundary():
    out = to_speech(LONG_INPUTS["prose"], WORDS)
    assert out == f"{SENTENCE} {SENTENCE}"


def test_a_single_sentence_over_the_cap_is_cut_at_a_word():
    assert cap_words("one two, three four", 2) == "one two."


def test_an_abbreviation_is_not_a_sentence_end():
    assert cap_words("The sign reads clinic. It names Dr. Mona Ali on top.", 7) == (
        "The sign reads clinic."
    )


def test_list_items_become_sentences():
    assert strip_markdown("On the table:\n- a **cup**\n- a `key`\n1) a pen") == (
        "On the table. a cup. a key. a pen."
    )


def test_wrapped_prose_stays_one_sentence():
    assert strip_markdown("A door is\nahead of you.") == "A door is ahead of you."


@pytest.mark.parametrize(
    "text",
    [
        "The price is 2 * 3 pounds.",
        "The file is called my_new_file.",
        "It costs 12.50 pounds, about 5-10 minutes away.",
        "It is 30°C outside.",
        "اللافتة مكتوب عليها صيدلية؟",
        "A chair is on your right. I may be wrong.",
    ],
)
def test_plain_text_is_left_alone(text):
    assert to_speech(text, WORDS) == text


def test_emoji_and_html_are_removed():
    assert strip_markdown("Party time 🎉🎉<br>**Sara** ❤️ this") == "Party time Sara this."


def test_a_hedge_survives_the_cut():
    out = to_speech(f"{LONG_INPUTS['prose']} {HEDGE}", WORDS)
    assert out == f"{SENTENCE} {SENTENCE} {HEDGE}"
    assert len(out.split()) <= WORDS


def test_only_the_spoken_fields_change():
    plan = {"steps": [{"step": "tap_label", "arg": "**Send**"}], "spoken_ack": "**Sure**"}
    out = format_answer("intent", plan, WORDS)
    assert out == {"steps": plan["steps"], "spoken_ack": "Sure."}
    assert plan["spoken_ack"] == "**Sure**"
    route = {"steps": [{"instruction": "Turn *left*"}]}
    assert format_answer("route", route, WORDS) == route


def test_the_cap_is_configurable():
    settings = Settings(speech_max_words={"ask": 7})
    assert settings.speech_words_for("ask") == 7
    assert settings.speech_words_for("unknown") == 50
    with pytest.raises(ValueError):
        Settings(speech_max_words={"ask": 0})


class _Canned:
    def __init__(self, data):
        self.data = data

    async def fetch(self, endpoint, payload):
        return self.data


ANSWERS = [
    ("/describe", "description", {"image": "x", "language": "en"}, "describe"),
    ("/ask", "answer", {"image": "x", "question": "What is this?"}, "ask"),
    (
        "/screen/summarize",
        "summary",
        {"package": "com.x", "screen_type": "other", "text": "a", "question": "b"},
        "screen_summarize",
    ),
]


async def _post(path, body, data):
    app = create_app()
    settings = Settings(mock_mode=True, speech_max_words={
        "describe": WORDS, "ask": WORDS, "screen_summarize": WORDS,
    })
    app.dependency_overrides[get_settings] = lambda: settings
    app.dependency_overrides[get_provider] = lambda: _Canned(data)
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        return (await client.post(path, json=body)).json()


@pytest.mark.parametrize(("path", "field", "body", "name"), ANSWERS)
async def test_every_ai_endpoint_formats_its_answer(path, field, body, name):
    reply = await _post(path, body, {field: LONG_INPUTS["bullets"]})
    text = reply["data"][field]
    assert len(text.split()) <= WORDS and "*" not in text and "\n" not in text


@pytest.mark.parametrize(("path", "field", "body", "name"), ANSWERS)
async def test_an_answer_with_nothing_to_say_is_the_fallback(path, field, body, name):
    reply = await _post(path, body, {field: "https://example.com/only-a-link"})
    assert reply["ok"] and reply["fallback"] and reply["data"] is None
    assert reply["message"] == FALLBACKS[name]
