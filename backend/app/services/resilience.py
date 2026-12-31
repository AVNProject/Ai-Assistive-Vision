"""One retry inside one deadline for every VLM call (WS15-08).

`ResilientVlmProvider` wraps the adapter chosen by VLM_PROVIDER and, optionally, a second one:

- `timeout` covers the whole call. The first try gets `first_try_share` of it and the retry gets
  what is left, so a call never takes longer than the caller asked for.
- A timeout, an error, an unreachable provider or an empty answer is retried once: on the second
  adapter when there is one, else on the same one. A rate-limited provider is not asked again at
  once, so with no second adapter there is no retry. A spent daily budget is never retried.
- After that it raises, and `gateway.call` speaks the fallback sentence. It never returns an
  empty answer.

Adapters raise `TimeoutError`, `ProviderRateLimited`, `ProviderUnreachable` or `ProviderError`.
Logs carry provider, template, outcome and latency; never the prompt, the image or the answer.
"""

import asyncio
import json
import logging
import time
from collections.abc import Callable, Sequence

from app.providers.base import (
    DailyBudgetSpent,
    ProviderError,
    ProviderRateLimited,
    ProviderUnreachable,
)
from app.providers.vlm import DEFAULT_MAX_TOKENS, DEFAULT_TIMEOUT_S, VlmProvider

logger = logging.getLogger("avn")

# A retry with less time than this cannot finish; it would only spend money.
MIN_TRY_S = 0.05


class EmptyAnswer(ProviderError):
    """The provider answered with nothing to say."""


class ResilientVlmProvider(VlmProvider):
    def __init__(
        self,
        primary: VlmProvider,
        secondary: VlmProvider | None = None,
        *,
        first_try_share: float = 0.6,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if not 0 < first_try_share < 1:
            raise ValueError("first_try_share must be between 0 and 1")
        self.primary = primary
        self.secondary = secondary
        self.first_try_share = first_try_share
        self.clock = clock

    async def complete(
        self,
        prompt: str,
        images: Sequence[str] = (),
        max_tokens: int = DEFAULT_MAX_TOKENS,
        timeout: float = DEFAULT_TIMEOUT_S,  # noqa: ASYNC109
        *,
        template: str | None = None,
    ) -> str:
        deadline = self.clock() + timeout

        async def attempt(provider: VlmProvider, number: int, limit: float) -> str:
            return await self._try(provider, number, limit, prompt, images, max_tokens, template)

        try:
            return await attempt(self.primary, 1, timeout * self.first_try_share)
        except DailyBudgetSpent:
            raise
        except ProviderRateLimited:
            if self.secondary is None:
                raise
        except (TimeoutError, ProviderError):
            if deadline - self.clock() < MIN_TRY_S:
                raise
        left = max(deadline - self.clock(), MIN_TRY_S)
        return await attempt(self.secondary or self.primary, 2, left)

    async def _try(self, provider, number, limit, prompt, images, max_tokens, template) -> str:
        started = self.clock()
        outcome = "cancelled"
        try:
            # wait_for as well as the argument: an adapter that ignores `timeout` is still bounded.
            text = await asyncio.wait_for(
                provider.complete(prompt, images, max_tokens, limit, template=template), limit
            )
            if not text or not text.strip():
                raise EmptyAnswer("empty answer")
            outcome = "ok"
            return text
        except TimeoutError:
            outcome = "timeout"
            raise
        except ProviderError as error:
            outcome = _outcome(error)
            raise
        except Exception as error:
            # An adapter bug or an unexpected reply. The type only: the text may hold content.
            outcome = f"unexpected:{type(error).__name__}"
            raise ProviderError(outcome) from None
        finally:
            logger.info(json.dumps({
                "vlm_provider": type(provider).__name__,
                "template": template,
                "attempt": number,
                "outcome": outcome,
                "latency_ms": round((self.clock() - started) * 1000),
            }))


def _outcome(error: ProviderError) -> str:
    if isinstance(error, ProviderRateLimited):
        return "rate_limited"
    if isinstance(error, ProviderUnreachable):
        return "offline"
    if isinstance(error, DailyBudgetSpent):
        return "daily_budget"
    if isinstance(error, EmptyAnswer):
        return "empty"
    return "error"
