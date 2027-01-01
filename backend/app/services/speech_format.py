"""Make AI answers speakable: no markdown, lists, URLs or emoji, and a word cap (WS15-05).

A VLM may answer with headings, bullets or links; read aloud those are noise and they hold up
alerts. `to_speech` turns the text into plain sentences and cuts it at a sentence end within the
word cap. `bounds.py` still applies the contract's character limits afterwards.
Nothing here is logged.
"""

import re
from typing import Any

# Free-text answer fields per endpoint. Everything else (plan steps, route text) is left alone.
SPOKEN_FIELDS: dict[str, tuple[str, ...]] = {
    "describe": ("description",),
    "ask": ("answer",),
    "screen_summarize": ("summary",),
    "intent": ("spoken_ack", "clarification"),
}

_FENCE = re.compile(r"^\s*(?:```|~~~).*$", re.MULTILINE)
_IMAGE = re.compile(r"!\[([^\]]*)\]\([^)]*\)")
_LINK = re.compile(r"\[([^\]]+)\]\([^)]*\)")
_URL = re.compile(r"<?\b(?:https?://|www\.)[^\s<>]*[^\s<>.,;:!?)\]'\"]>?", re.IGNORECASE)
_HTML_TAG = re.compile(r"</?[a-zA-Z][^<>]*>")
_TABLE_RULE = re.compile(r"^[\s|:-]*-{3,}[\s|:-]*$")
_RULE = re.compile(r"^\s*([-*_=])(?:\s*\1){2,}\s*$")
_BLOCK_PREFIX = re.compile(
    r"^\s*(?:>\s*)*(?:#{1,6}\s+|[-*+•‣◦]\s+(?:\[[ xX]\]\s+)?|\d{1,2}[.)]\s+)?"
)
# Emphasis only when the marks hug the text, so "2 * 3" and snake_case survive.
_STARS = re.compile(r"(\*{1,3})(?=\S)(.+?)(?<=\S)\1")
_UNDERSCORES = re.compile(r"(?<!\w)(_{1,3})(?=\S)(.+?)(?<=\S)\1(?!\w)")
_STRIKE = re.compile(r"~~(?=\S)(.+?)(?<=\S)~~")
_EMOJI = re.compile("[\U0001f000-\U0001faff\u2600-\u27bf\u2b00-\u2bff\ufe0f\u200d\u20e3]")
_EMPTY_BRACKETS = re.compile(r"\(\s*\)|\[\s*\]")
_SPACE_BEFORE_MARK = re.compile(r"\s+([.,;:!?،؛؟])")

HEDGE = "I may be wrong."
_HEDGE_WORDS = len(HEDGE.split())
_HEDGE = re.compile(r"\bI (?:may|might|could) be wrong\b", re.IGNORECASE)

_ENDS = ".!?…؟"
_SENTENCE_END = re.compile(r"[.!?…؟]+[\"'”’)]*(?=\s|$)")
_ABBREVIATION = re.compile(r"\b(?:dr|mr|mrs|ms|prof|st|no|vs|e\.g|i\.e)\.$", re.IGNORECASE)


def strip_markdown(text: str) -> str:
    """Plain sentences on one line. Each heading, list item or table row becomes a sentence."""
    text = _FENCE.sub("", text)
    text = _LINK.sub(r"\1", _IMAGE.sub(r"\1", text))
    text = _HTML_TAG.sub(" ", _URL.sub("", text))
    text = _EMOJI.sub("", text)

    sentences: list[str] = []
    joinable = False  # the previous line was plain prose, so this one may continue it
    for raw in text.splitlines():
        if not raw.strip() or _RULE.match(raw) or _TABLE_RULE.match(raw):
            joinable = False
            continue
        prefix = _BLOCK_PREFIX.match(raw).group(0)
        line = raw[len(prefix):]
        is_table = line.lstrip().startswith("|")
        if is_table:
            line = ", ".join(c.strip() for c in line.strip().strip("|").split("|") if c.strip())
        line = _inline(line)
        if not any(ch.isalnum() for ch in line):
            continue
        is_block = bool(prefix.strip()) or is_table
        if joinable and not is_block and sentences:
            sentences[-1] = f"{sentences[-1]} {line}"
        else:
            sentences.append(line)
        joinable = not is_block
    return " ".join(_as_sentence(s) for s in sentences)


def _inline(line: str) -> str:
    for pattern, group in ((_STARS, r"\2"), (_UNDERSCORES, r"\2"), (_STRIKE, r"\1")):
        line = pattern.sub(group, line)
    line = _EMPTY_BRACKETS.sub("", line.replace("`", ""))
    return _SPACE_BEFORE_MARK.sub(r"\1", " ".join(line.split()))


def _as_sentence(text: str) -> str:
    text = text.rstrip(" ,;:،؛-–—")
    return text if text.rstrip("\"'”’)").endswith(tuple(_ENDS)) else text + "."


def cap_words(text: str, max_words: int) -> str:
    """Whole sentences up to `max_words`. A first sentence that is itself too long is cut at a
    word, since there is no earlier sentence end to use."""
    words = text.split()
    if len(words) <= max_words:
        return text
    head = " ".join(words[:max_words])
    ends = [
        m.end() for m in _SENTENCE_END.finditer(head) if not _ABBREVIATION.search(head[: m.end()])
    ]
    return head[: ends[-1]] if ends else _as_sentence(head)


def to_speech(text: str, max_words: int) -> str:
    """Speakable text within `max_words`. A hedge the cap would drop is put back: a shortened
    answer must not sound surer than the model was."""
    plain = strip_markdown(text)
    short = cap_words(plain, max_words)
    if _HEDGE.search(plain) and not _HEDGE.search(short) and max_words > _HEDGE_WORDS:
        short = f"{cap_words(plain, max_words - _HEDGE_WORDS)} {HEDGE}"
    return short


def format_answer(endpoint: str, data: dict[str, Any], max_words: int) -> dict[str, Any]:
    """Copy of `data` with the endpoint's spoken fields made speakable."""
    out = dict(data)
    for name in SPOKEN_FIELDS.get(endpoint, ()):
        if isinstance(out.get(name), str):
            out[name] = to_speech(out[name], max_words)
    return out


def is_silent(endpoint: str, data: dict[str, Any]) -> bool:
    """True when the endpoint's answer has nothing left to say (for example it was only a link).

    `/intent` answers with steps, so an empty acknowledgement is not a missing answer there.
    """
    if endpoint == "intent":
        return False
    return any(data.get(name) == "" for name in SPOKEN_FIELDS.get(endpoint, ()))
