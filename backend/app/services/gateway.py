"""Calls a provider with a timeout and turns every outcome into an Envelope.

Timeout, provider error or empty output never reach the phone as an error: they become
ok:true, fallback:true with the endpoint's spoken sentence (docs/api-contract.md section 5).
"""

import asyncio
import logging
from typing import Any

from pydantic import BaseModel, ValidationError

from app.core.config import DEFAULT_SPEECH_WORDS
from app.core.envelope import Envelope, ErrorCode, fallback, success
from app.providers.base import (
    DailyBudgetSpent,
    Provider,
    ProviderError,
    ProviderRateLimited,
    ProviderUnreachable,
)
from app.services import speech_format
from app.services.bounds import cap_strings

logger = logging.getLogger("avn")

# Spoken fallback per endpoint: docs/api-contract.md "Fallback messages".
FALLBACKS = {
    "describe": "I can't describe the scene right now.",
    "ask": "I can't describe the scene right now.",
    "screen_summarize": "I can't summarize this screen right now.",
    "intent": "I didn't understand that. Please say it another way.",
    "route": "I can't get directions right now.",
    "faces_enroll": "I can't save this face right now.",
    # Never spoken: the router turns a failed match into "unknown" (match: null).
    "faces_match": "I don't recognise this person.",
    "sos": "I couldn't reach the server. Your SMS alert was still sent.",
}

AI_ENDPOINTS = frozenset({"describe", "ask", "screen_summarize", "intent"})

# Said instead of the endpoint's sentence when the reason changes what the user should do.
# The envelope code stays `provider_error`: the contract's code list is frozen.
REASONS: dict[type[ProviderError], tuple[str, str]] = {
    DailyBudgetSpent: (
        "daily_budget", "I've used up today's AI answers. Please try again tomorrow."
    ),
    ProviderRateLimited: (
        "rate_limited", "Too many people are asking right now. Please try again in a minute."
    ),
    ProviderUnreachable: (
        "offline", "The AI service is offline right now. Please try again later."
    ),
}


async def call(
    provider: Provider,
    endpoint: str,
    payload: dict[str, Any],
    response_model: type[BaseModel],
    request_id: str,
    timeout_s: float,
    speech_words: int = DEFAULT_SPEECH_WORDS,
) -> Envelope:
    message = FALLBACKS[endpoint]
    try:
        data = await asyncio.wait_for(provider.fetch(endpoint, payload), timeout_s)
    except TimeoutError:
        _log(request_id, endpoint, "timeout")
        return fallback(message, request_id, ErrorCode.timeout)
    except ProviderError as error:
        outcome, reason = REASONS.get(type(error), ("provider_error", message))
        _log(request_id, endpoint, outcome)
        # Directions, faces and SOS keep their own sentence: "the AI service" would be wrong there.
        spoken = reason if endpoint in AI_ENDPOINTS else message
        return fallback(spoken, request_id, ErrorCode.provider_error)
    if not data:
        _log(request_id, endpoint, "empty")
        return fallback(message, request_id)
    # Speakable first (no markdown, whole sentences), then the contract's character caps.
    data = speech_format.format_answer(endpoint, data, speech_words)
    if speech_format.is_silent(endpoint, data):
        _log(request_id, endpoint, "empty")
        return fallback(message, request_id)
    try:
        # Trim over-long text to the contract caps, then never pass on an answer that still
        # breaks the frozen contract.
        return success(response_model.model_validate(cap_strings(data, response_model)), request_id)
    except ValidationError:
        _log(request_id, endpoint, "invalid_output")
        return fallback(message, request_id, ErrorCode.provider_error)


def _log(request_id: str, endpoint: str, outcome: str) -> None:
    # Metadata only: never the payload, answer, image, text or coordinates.
    logger.info('{"request_id": "%s", "endpoint": "%s", "fallback": "%s"}',
                request_id, endpoint, outcome)
