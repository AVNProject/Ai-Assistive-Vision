"""WS15-08: every VLM call ends in a bounded answer or a spoken fallback, with one retry."""

import asyncio
import json
import logging
import time

import pytest

from app.core.envelope import ErrorCode
from app.providers.base import ProviderError, ProviderRateLimited, ProviderUnreachable
from app.providers.vlm import VlmProvider
from app.schemas.api import AskResponse, RouteResponse
from app.services import gateway
from app.services.resilience import EmptyAnswer, ResilientVlmProvider

BUDGET = 0.4
SECRET = "what does my bank letter say"


class Scripted(VlmProvider):
    """Plays one step per call: text to return, an exception to raise, or seconds to hang."""

    def __init__(self, *steps):
        self.steps = list(steps)
        self.limits = []

    async def complete(self, prompt, images=(), max_tokens=300, timeout=4.0,  # noqa: ASYNC109
                       *, template=None):
        self.limits.append(timeout)
        step = self.steps.pop(0)
        if isinstance(step, BaseException):
            raise step
        if isinstance(step, int | float):
            await asyncio.sleep(step)
            return "too late"
        return step


async def ask(provider, timeout=BUDGET):  # noqa: ASYNC109
    return await provider.complete(SECRET, ("img",), 100, timeout, template="ask")


@pytest.mark.parametrize(
    "first",
    [TimeoutError(), ProviderError("x"), ProviderUnreachable("x"), "", "  \n", KeyError("x")],
    ids=["timeout", "error", "offline", "empty", "blank", "adapter_bug"],
)
async def test_each_failure_is_retried_once(first):
    provider = Scripted(first, "A door.")
    assert await ask(ResilientVlmProvider(provider)) == "A door."
    assert provider.steps == []


@pytest.mark.parametrize(
    ("step", "raised"),
    [
        (TimeoutError(), TimeoutError),
        (ProviderError("x"), ProviderError),
        (ProviderUnreachable("x"), ProviderUnreachable),
        ("", EmptyAnswer),
    ],
    ids=["timeout", "error", "offline", "empty"],
)
async def test_a_second_failure_is_final(step, raised):
    provider = Scripted(step, step, "never asked for")
    with pytest.raises(raised):
        await ask(ResilientVlmProvider(provider))
    assert provider.steps == ["never asked for"]


async def test_the_retry_goes_to_the_second_adapter():
    primary, secondary = Scripted(ProviderError("x")), Scripted("From the other one.")
    assert await ask(ResilientVlmProvider(primary, secondary)) == "From the other one."


async def test_a_rate_limited_provider_is_not_asked_again():
    provider = Scripted(ProviderRateLimited("429"), "never asked for")
    with pytest.raises(ProviderRateLimited):
        await ask(ResilientVlmProvider(provider))
    assert provider.steps == ["never asked for"]
    assert await ask(ResilientVlmProvider(Scripted(ProviderRateLimited("429")), Scripted("Ok."))
                     ) == "Ok."


async def test_two_hanging_tries_stay_inside_one_budget():
    provider = Scripted(30, 30)
    started = time.monotonic()
    with pytest.raises(TimeoutError):
        await ask(ResilientVlmProvider(provider))
    assert time.monotonic() - started < BUDGET + 0.2
    first, second = provider.limits
    assert first == pytest.approx(BUDGET * 0.6)
    assert first + second <= BUDGET + 0.01


async def test_no_retry_when_the_budget_is_spent():
    now = [0.0]

    class Slow(Scripted):
        async def complete(self, *args, **kwargs):
            now[0] += BUDGET
            return await super().complete(*args, **kwargs)

    provider = Slow(ProviderError("x"), "never asked for")
    with pytest.raises(ProviderError):
        await ask(ResilientVlmProvider(provider, clock=lambda: now[0]))
    assert provider.steps == ["never asked for"]


async def test_logs_have_latency_and_provider_but_no_content(caplog):
    with caplog.at_level(logging.INFO, logger="avn"):
        await ask(ResilientVlmProvider(Scripted(KeyError(SECRET), "The letter is from a bank.")))
    lines = [json.loads(r.message) for r in caplog.records]
    assert [(x["attempt"], x["outcome"]) for x in lines] == [(1, "unexpected:KeyError"), (2, "ok")]
    assert all(x["vlm_provider"] == "Scripted" and x["latency_ms"] >= 0 for x in lines)
    assert "bank" not in caplog.text


def test_the_share_must_leave_time_for_both():
    for share in (0, 1):
        with pytest.raises(ValueError):
            ResilientVlmProvider(Scripted(), first_try_share=share)


class AskService:
    """The shape WS15-10 will use: a Provider that asks the VLM."""

    def __init__(self, vlm):
        self.vlm = vlm

    async def fetch(self, endpoint, payload):
        return {"answer": await ask(self.vlm)}


async def envelope(*steps, endpoint="ask", model=AskResponse):
    vlm = ResilientVlmProvider(Scripted(*steps))
    return await gateway.call(AskService(vlm), endpoint, {}, model, "r1", BUDGET + 0.1)


@pytest.mark.parametrize(
    ("step", "code"),
    [(30, ErrorCode.timeout), (ProviderError("x"), ErrorCode.provider_error),
     ("", ErrorCode.provider_error)],
    ids=["vlm_timeout", "error", "empty"],
)
async def test_the_phone_gets_the_endpoint_sentence(step, code):
    env = await envelope(step, step)
    assert env.ok and env.fallback and env.data is None
    assert (env.message, env.error.code) == (gateway.FALLBACKS["ask"], code)


async def test_offline_and_rate_limit_say_something_different():
    offline = await envelope(ProviderUnreachable("x"), ProviderUnreachable("x"))
    limited = await envelope(ProviderRateLimited("429"))
    assert "offline" in offline.message and "again in a minute" in limited.message
    assert len({offline.message, limited.message, gateway.FALLBACKS["ask"]}) == 3
    # The contract's code list is frozen, so both stay provider_error.
    assert {offline.error.code, limited.error.code} == {ErrorCode.provider_error}


async def test_directions_keep_their_own_sentence_when_unreachable():
    env = await envelope(ProviderUnreachable("x"), ProviderUnreachable("x"),
                         endpoint="route", model=RouteResponse)
    assert env.message == gateway.FALLBACKS["route"]
