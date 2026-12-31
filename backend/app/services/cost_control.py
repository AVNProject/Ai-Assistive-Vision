"""Keep VLM spending bounded (WS15-09): smaller images, short answers, a daily call limit.

`guarded_vlm` puts the pieces in the only order that counts correctly:

    CostGuard (shrink images and cap tokens, once per request)
      -> ResilientVlmProvider (one retry)
        -> MeteredProvider (count every paid call, retries too)
          -> the real adapter

Nothing here is logged except counts.
"""

import asyncio
import base64
import io
import logging
import threading
import time
from collections.abc import Callable, Sequence
from datetime import UTC, date, datetime

from PIL import Image, ImageOps

from app.core.config import Settings
from app.providers.base import DailyBudgetSpent, ProviderError
from app.providers.vlm import DEFAULT_MAX_TOKENS, DEFAULT_TIMEOUT_S, VlmProvider
from app.services.resilience import ResilientVlmProvider

logger = logging.getLogger("avn")

JPEG_QUALITY = 80
# A small file can declare a huge picture. 24 MP is a phone photo; nothing real is larger here.
MAX_PIXELS = 24_000_000
_ORIENTATION = 0x0112


def shrink_jpeg(image: str, max_side: int) -> str:
    """Base64 JPEG with its longest side at most `max_side`, upright and without metadata.

    A small image with no metadata is returned as it is, so it is not compressed twice.
    """
    try:
        raw = base64.b64decode(image, validate=True)
        with Image.open(io.BytesIO(raw), formats=("JPEG",)) as picture:
            if picture.width * picture.height > MAX_PIXELS:
                raise ProviderError("image has too many pixels")
            exif = picture.getexif()
            if max(picture.size) <= max_side and not exif:
                return image
            # Lets the decoder skip detail that is thrown away below. Must come before pixels load.
            picture.draft("RGB", (max_side, max_side))
            upright = ImageOps.exif_transpose(picture) if exif.get(_ORIENTATION) else picture
            small = upright.convert("RGB")
            small.thumbnail((max_side, max_side))
            out = io.BytesIO()
            # A fresh save carries no EXIF: a photo's metadata can hold where it was taken.
            small.save(out, "JPEG", quality=JPEG_QUALITY, exif=b"")
    except ProviderError:
        raise
    except Exception as error:
        # Untrusted bytes: Pillow has many ways to refuse them (bomb check, broken EXIF, cut file).
        raise ProviderError(f"unreadable image: {type(error).__name__}") from None
    return base64.b64encode(out.getvalue()).decode("ascii")


class DailyBudget:
    """Paid calls left today (UTC). In memory: a restart starts the count again."""

    def __init__(
        self, limit: int, today: Callable[[], date] = lambda: datetime.now(UTC).date()
    ) -> None:
        self.limit = limit
        self.today = today
        self._day = today()
        self._used = 0
        self._lock = threading.Lock()

    @property
    def used(self) -> int:
        with self._lock:
            self._roll()
            return self._used

    def spend(self) -> None:
        """Count one call, or raise DailyBudgetSpent without counting it."""
        with self._lock:
            self._roll()
            if self._used >= self.limit:
                raise DailyBudgetSpent("daily limit reached")
            self._used += 1
            if self._used == self.limit:
                logger.warning('{"vlm_daily_requests_used": %d, "limit": %d}',
                               self._used, self.limit)

    def _roll(self) -> None:
        day = self.today()
        if day != self._day:
            self._day, self._used = day, 0


class MeteredProvider(VlmProvider):
    """Spends one call from the budget each time the adapter is asked."""

    def __init__(self, inner: VlmProvider, budget: DailyBudget) -> None:
        self.inner = inner
        self.budget = budget

    async def complete(self, prompt, images=(), max_tokens=DEFAULT_MAX_TOKENS,
                       timeout=DEFAULT_TIMEOUT_S,  # noqa: ASYNC109
                       *, template=None) -> str:
        self.budget.spend()
        return await self.inner.complete(prompt, images, max_tokens, timeout, template=template)


class CostGuard(VlmProvider):
    """Shrinks the images and caps the tokens before anything is paid for."""

    def __init__(self, inner: VlmProvider, max_side: int, max_tokens: dict[str, int]) -> None:
        self.inner = inner
        self.max_side = max_side
        self.max_tokens = max_tokens

    async def complete(
        self,
        prompt: str,
        images: Sequence[str] = (),
        max_tokens: int = DEFAULT_MAX_TOKENS,
        timeout: float = DEFAULT_TIMEOUT_S,  # noqa: ASYNC109
        *,
        template: str | None = None,
    ) -> str:
        started = time.monotonic()
        # In a thread: decoding a photo would hold up every other request.
        small = [await asyncio.to_thread(shrink_jpeg, i, self.max_side) for i in images]
        left = timeout - (time.monotonic() - started)
        if left <= 0:
            raise TimeoutError("no time left after preparing the image")
        cap = self.max_tokens.get(template or "", DEFAULT_MAX_TOKENS)
        return await self.inner.complete(
            prompt, small, min(max_tokens, cap), left, template=template
        )


def guarded_vlm(
    settings: Settings,
    budget: DailyBudget,
    primary: VlmProvider,
    secondary: VlmProvider | None = None,
) -> VlmProvider:
    """The adapters behind every guard. `budget` must be shared by all requests of the server."""
    return CostGuard(
        ResilientVlmProvider(
            MeteredProvider(primary, budget),
            MeteredProvider(secondary, budget) if secondary is not None else None,
            first_try_share=settings.vlm_first_try_share,
        ),
        settings.vlm_image_max_side,
        settings.vlm_max_tokens,
    )
