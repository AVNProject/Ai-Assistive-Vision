from functools import lru_cache
from pathlib import Path
from typing import Literal

from pydantic import Field, PositiveInt, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

from app.keys import HASH_PATTERN

DEFAULT_SPEECH_WORDS = 50


class Settings(BaseSettings):
    """Settings from the environment (or the repo-root .env). Keys never live in code."""

    model_config = SettingsConfigDict(
        env_file=("../.env", ".env"),
        env_file_encoding="utf-8",
        extra="ignore",
        # A config error must never print a value: it may be a key or a secret.
        hide_input_in_errors=True,
    )

    mock_mode: bool = True
    vlm_provider: Literal["anthropic", "gemini"] = "anthropic"
    vlm_api_key: str = ""
    maps_api_key: str = ""
    database_url: str = "postgresql+psycopg://avn:avn@db:5432/avn"
    # SHA-256 hex digests of the per-install keys accepted in X-API-Key, comma-separated
    # (TD-005). Several at once allow rotation; remove a hash to revoke. Issue keys with
    # `python -m app.keys new`. Required when MOCK_MODE=false; ignored in mock mode.
    app_api_key_hashes: str = ""
    # Hard ceiling for any provider call. Each endpoint also has its own budget below; the
    # gateway uses the smaller of the two (WS22-07).
    provider_timeout_s: float = Field(default=4.0, gt=0, le=30)
    # Per-endpoint time budgets inside the 1.5-4 s cloud target (docs/architecture.md WS-22).
    # Override with ENDPOINT_BUDGETS_S='{"describe": 3.5}' (JSON). Unknown endpoints: ceiling.
    endpoint_budgets_s: dict[str, float] = Field(
        default_factory=lambda: {
            "describe": 4.0,
            "ask": 4.0,
            "screen_summarize": 4.0,
            "intent": 3.0,
            "route": 3.0,
            "faces_enroll": 2.0,
            "faces_match": 1.5,
            "sos": 2.0,
        }
    )
    # Longest spoken AI answer per endpoint, in words (WS15-05). PROPOSED starting values: about
    # 2.5 words a second, so 50 words is about 20 s. Override with SPEECH_MAX_WORDS='{"ask": 40}'
    # (JSON). Unknown endpoints use DEFAULT_SPEECH_WORDS.
    speech_max_words: dict[str, PositiveInt] = Field(
        default_factory=lambda: {
            "describe": 45,
            "ask": 50,
            "screen_summarize": 80,
            "intent": 25,
        }
    )
    # One try plus one retry share the endpoint's budget (WS15-08). The first try may use this
    # share of it, so a slow provider still leaves time for the retry. PROPOSED starting value.
    vlm_first_try_share: float = Field(default=0.6, gt=0, lt=1)
    # Cost controls (WS15-09), PROPOSED starting values. Images are shrunk to this longest side
    # before a paid call, answers are capped per template, and paid calls (retries included) stop
    # for the day at the limit. 0 = no paid calls at all. Set a hard spending limit in the
    # provider's dashboard as well: this counter restarts with the server.
    vlm_image_max_side: int = Field(default=768, ge=512, le=768)
    vlm_max_tokens: dict[str, PositiveInt] = Field(
        default_factory=lambda: {
            "describe": 120,
            "ask": 160,
            "screen_summarize": 240,
            "intent": 200,
        }
    )
    vlm_daily_requests: int = Field(default=500, ge=0)
    # Request bodies above this are refused with 413 before parsing. 600 KB covers the
    # contract's 400,000-char base64 image plus the other fields (WS22-07).
    max_body_bytes: int = Field(default=600_000, gt=0)
    log_level: str = "info"
    # Canned responses for MOCK_MODE. Defaults to the repo's contracts/fixtures/api; the Docker
    # image gets them through a read-only volume (see docker-compose.yml).
    mock_fixtures_dir: Path = Path(__file__).resolve().parents[3] / "contracts" / "fixtures" / "api"

    def budget_for(self, endpoint: str) -> float:
        """Seconds the gateway waits for this endpoint's provider: never above the ceiling."""
        budget = self.endpoint_budgets_s.get(endpoint, self.provider_timeout_s)
        return min(max(budget, 0.001), self.provider_timeout_s)

    def speech_words_for(self, endpoint: str) -> int:
        """Word cap for this endpoint's spoken answer."""
        return self.speech_max_words.get(endpoint, DEFAULT_SPEECH_WORDS)

    @field_validator("app_api_key_hashes")
    @classmethod
    def _hashes_are_sha256(cls, value: str) -> str:
        for item in (h.strip().lower() for h in value.split(",")):
            if item and not HASH_PATTERN.match(item):
                # Never echo the value: it may be a raw key pasted by mistake.
                raise ValueError("APP_API_KEY_HASHES must hold SHA-256 hex digests, not keys")
        return value

    @property
    def api_key_hashes(self) -> frozenset[str]:
        return frozenset(h.strip().lower() for h in self.app_api_key_hashes.split(",") if h.strip())


@lru_cache
def get_settings() -> Settings:
    return Settings()
