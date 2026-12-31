"""WS15-09: images shrink, answers are capped and paid calls stop at the daily limit."""

import base64
import io
import json
from datetime import date

import pytest
from PIL import Image

from app.core.config import Settings
from app.providers.base import DailyBudgetSpent, ProviderError
from app.providers.vlm import VlmProvider
from app.schemas.api import AskResponse
from app.services import cost_control, gateway
from app.services.cost_control import DailyBudget, guarded_vlm, shrink_jpeg

GPS_IFD = 0x8825


def jpeg(width, height, exif=None, kind="JPEG", mode="RGB"):
    picture = Image.new(mode, (width, height), 0)
    out = io.BytesIO()
    picture.save(out, kind, **({"exif": exif} if exif else {}))
    return base64.b64encode(out.getvalue()).decode()


def opened(image):
    return Image.open(io.BytesIO(base64.b64decode(image)))


@pytest.mark.parametrize(
    ("size", "expected"),
    [((3000, 1500), (768, 384)), ((1500, 3000), (384, 768)), ((769, 100), (768, 100))],
)
def test_large_images_shrink_and_keep_their_shape(size, expected):
    small = opened(shrink_jpeg(jpeg(*size), 768))
    assert small.format == "JPEG" and small.size == expected


def test_an_image_that_already_fits_is_untouched():
    image = jpeg(768, 512)
    assert shrink_jpeg(image, 768) is image


def test_metadata_is_dropped_and_the_picture_is_turned_upright():
    exif = Image.Exif()
    exif[0x0112] = 6  # taken with the phone on its side
    exif.get_ifd(GPS_IFD)[1] = "N"
    image = jpeg(600, 300, exif)
    assert opened(image).getexif()
    small = opened(shrink_jpeg(image, 768))
    assert small.size == (300, 600) and not small.getexif()


def test_a_grey_photo_is_accepted():
    assert opened(shrink_jpeg(jpeg(1000, 1000, mode="L"), 512)).size == (512, 512)


@pytest.mark.parametrize(
    "image",
    ["x", "not base64!", base64.b64encode(b"not a picture").decode(), jpeg(9, 9, kind="PNG"),
     jpeg(900, 900)[:400]],
    ids=["short", "alphabet", "not_a_picture", "png", "cut_off"],
)
def test_unreadable_images_fail_soft_without_a_paid_call(image):
    with pytest.raises(ProviderError):
        shrink_jpeg(image, 512)


def test_a_picture_that_declares_too_many_pixels_is_refused(monkeypatch):
    monkeypatch.setattr(cost_control, "MAX_PIXELS", 10_000)
    with pytest.raises(ProviderError, match="too many pixels"):
        shrink_jpeg(jpeg(101, 100), 512)


def test_a_tiny_file_that_claims_to_be_huge_is_refused():
    raw = bytearray(base64.b64decode(jpeg(8, 8)))
    size = raw.index(b"\xff\xc0") + 5  # height and width in the JPEG header
    raw[size:size + 4] = b"\xff\xff\xff\xff"
    with pytest.raises(ProviderError):
        shrink_jpeg(base64.b64encode(bytes(raw)).decode(), 768)


class Recorder(VlmProvider):
    def __init__(self, fail=0):
        self.calls = []
        self.fail = fail

    async def complete(self, prompt, images=(), max_tokens=300, timeout=4.0,  # noqa: ASYNC109
                       *, template=None):
        self.calls.append((list(images), max_tokens, timeout))
        if len(self.calls) <= self.fail:
            raise ProviderError("x")
        return "A door."


def test_the_token_cap_is_set_for_every_endpoint_that_asks_the_vlm():
    assert Settings().vlm_max_tokens.keys() == gateway.AI_ENDPOINTS


@pytest.mark.parametrize(("template", "asked", "sent"), [
    ("describe", 300, 120), ("ask", 50, 50), ("screen_summarize", 300, 240), (None, 900, 300),
])
async def test_tokens_are_capped_per_template(template, asked, sent):
    inner = Recorder()
    vlm = guarded_vlm(Settings(), DailyBudget(9), inner)
    await vlm.complete("p", (), asked, 1.0, template=template)
    assert inner.calls[0][1] == sent


async def test_the_adapter_gets_the_small_image_and_the_time_that_is_left():
    inner = Recorder()
    vlm = guarded_vlm(Settings(vlm_image_max_side=512), DailyBudget(9), inner)
    assert await vlm.complete("p", (jpeg(2000, 1000),), 100, 4.0, template="ask") == "A door."
    images, _, timeout = inner.calls[0]
    assert opened(images[0]).size == (512, 256) and timeout < 4.0


async def test_retries_count_as_paid_calls():
    budget, inner = DailyBudget(9), Recorder(fail=1)
    await guarded_vlm(Settings(), budget, inner).complete("p", template="ask")
    assert len(inner.calls) == budget.used == 2


async def test_a_bad_image_costs_nothing():
    budget, inner = DailyBudget(9), Recorder()
    with pytest.raises(ProviderError):
        await guarded_vlm(Settings(), budget, inner).complete("p", ("x",), template="ask")
    assert budget.used == 0 and inner.calls == []


async def test_the_limit_stops_paid_calls_until_the_next_day():
    day = [date(2026, 12, 31)]
    budget, inner = DailyBudget(2, lambda: day[0]), Recorder()
    vlm = guarded_vlm(Settings(), budget, inner, Recorder())
    for _ in range(2):
        await vlm.complete("p", template="ask")
    with pytest.raises(DailyBudgetSpent):
        await vlm.complete("p", template="ask")
    assert len(inner.calls) == 2 and budget.used == 2
    day[0] = date(2027, 1, 1)
    assert await vlm.complete("p", template="ask") == "A door."


async def test_zero_means_no_paid_calls():
    inner = Recorder()
    with pytest.raises(DailyBudgetSpent):
        await guarded_vlm(Settings(), DailyBudget(0), inner).complete("p", template="ask")
    assert inner.calls == []


async def test_a_spent_budget_is_spoken_and_logged_without_content(caplog):
    vlm = guarded_vlm(Settings(), DailyBudget(0), Recorder())

    class Service:
        async def fetch(self, endpoint, payload):
            return {"answer": await vlm.ask(jpeg(10, 10), "what does my letter say", timeout=1.0)}

    with caplog.at_level("INFO", logger="avn"):
        env = await gateway.call(Service(), "ask", {}, AskResponse, "r1", 2.0)
    assert env.ok and env.fallback and "today's AI answers" in env.message
    assert json.loads(caplog.records[-1].message)["fallback"] == "daily_budget"
    assert "letter" not in caplog.text
