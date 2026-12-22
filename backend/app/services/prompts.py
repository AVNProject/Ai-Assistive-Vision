"""Load and fill the versioned prompt templates in nlp/prompt_templates (WS-15).

A template has front matter (name, version, max_tokens), then a `## system` and a `## user`
section with `{slots}`. User and screen text goes in as data: slots are filled in one pass, so
braces inside it are never read as slots, and it cannot close the tag that surrounds it.
Never log a rendered prompt: it holds the question or the screen text.
"""

import re
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

from app.schemas.api import AskRequest, ScreenSummarizeRequest

_FILE = re.compile(
    r"\A---\n(?P<meta>.*?)\n---\n+## system\n(?P<system>.*?)\n## user\n(?P<user>.*)\Z", re.DOTALL
)
_SLOT = re.compile(r"\{([a-z_]+)\}")
# The tags the templates put around untrusted text.
_DATA_TAG = re.compile(r"<(\s*/?\s*(?:question|screen_text)\s*)>", re.IGNORECASE)

LANGUAGES = {"en": "English", "ar": "Egyptian Arabic"}
ACTIVITIES = {
    "idle": "standing or sitting still",
    "walking": "walking",
    "navigating": "walking a route with directions",
    "reading": "reading something",
    "screen": "using their phone",
}
CAMERA_NOTE = "one photo from the chest camera, taken just now, facing the way the person faces."
# ScreenType -> template. "blocked" has none on purpose: the router refuses it first.
SCREEN_TEMPLATES = {
    "chat_list": "screen_chat",
    "chat_thread": "screen_chat",
    "feed_post": "screen_post",
    "other": "screen_generic",
}


class TemplateError(Exception):
    """A template file is missing or malformed, or the wrong slots were given."""


@dataclass(frozen=True)
class PromptTemplate:
    name: str
    version: int
    max_tokens: int
    system: str
    user: str

    @property
    def slots(self) -> frozenset[str]:
        return frozenset(_SLOT.findall(self.system) + _SLOT.findall(self.user))

    def render(self, **values: object) -> "Prompt":
        if values.keys() != self.slots:
            raise TemplateError(f"{self.name}: slots {sorted(self.slots ^ values.keys())}")

        def fill(text: str) -> str:
            return _SLOT.sub(lambda m: _as_data(values[m.group(1)]), text)

        return Prompt(self.name, self.version, self.max_tokens, fill(self.system), fill(self.user))


@dataclass(frozen=True)
class Prompt:
    name: str
    version: int
    max_tokens: int
    system: str
    user: str

    @property
    def text(self) -> str:
        """Both parts as the one string `VlmProvider.complete` takes."""
        return f"{self.system}\n\n{self.user}"


def _as_data(value: object) -> str:
    return _DATA_TAG.sub(r"(\1)", str(value)).strip()


@lru_cache
def load_template(directory: Path, name: str, version: int = 1) -> PromptTemplate:
    try:
        raw = (directory / f"{name}.v{version}.md").read_text(encoding="utf-8")
    except OSError as error:
        raise TemplateError(f"{name}.v{version}: file not readable") from error
    match = _FILE.match(raw)
    if match is None:
        raise TemplateError(f"{name}.v{version}: needs front matter, ## system and ## user")
    meta = dict(
        (part.strip() for part in line.split(":", 1))
        for line in match["meta"].splitlines()
        if ":" in line
    )
    if meta.get("name") != name or meta.get("version") != str(version):
        raise TemplateError(f"{name}.v{version}: front matter does not match the file name")
    try:
        max_tokens = int(meta["max_tokens"])
    except (KeyError, ValueError) as error:
        raise TemplateError(f"{name}.v{version}: max_tokens missing or not a number") from error
    return PromptTemplate(name, version, max_tokens, match["system"].strip(), match["user"].strip())


def ask_prompt(directory: Path, request: AskRequest, max_words: int) -> Prompt:
    context = request.context
    return load_template(directory, "ask").render(
        question=request.question,
        image_note=CAMERA_NOTE,
        activity=ACTIVITIES.get(context.mode if context else None, "not known"),
        language=LANGUAGES[(context.language if context else None) or "en"],
        max_words=max_words,
    )


def screen_prompt(directory: Path, request: ScreenSummarizeRequest, max_words: int) -> Prompt:
    name = SCREEN_TEMPLATES.get(request.screen_type)
    if name is None:
        raise TemplateError(f"no template for screen_type {request.screen_type}")
    return load_template(directory, name).render(
        package=request.package,
        image_note="attached" if request.image else "none, use the screen text only",
        screen_text=request.text,
        question=request.question or "What is on this screen?",
        max_words=max_words,
    )
