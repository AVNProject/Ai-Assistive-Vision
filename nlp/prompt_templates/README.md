# Prompt templates (WS-15)

One file per prompt, versioned: `describe.v1.md`, `ask.v1.md`, `screen_chat.v1.md`, `screen_post.v1.md` and `screen_generic.v1.md` (all for `/screen/summarize`, chosen by `screen_type`), `intent.v1.md`, `ocr_fallback.v1.md`, `translate.v1.md`.

Each file has front matter (`name`, `version`, `max_tokens`) then a `## system` and a `## user` section with `{slots}`.

Rules: short answers (describe = 1–2 sentences), left/right relative wording, "I may be wrong" when unsure, no safety claims, intent returns JSON steps from the whitelist only. Changes are evaluated on the golden set before merging.

`backend/app/services/prompts.py` loads and fills them. Every slot must be given, text from the user or
the screen is put inside a tag as data, and a rendered prompt is never logged. `examples/` holds hand-written
target answers for review; they are not model output.

Before a PR that changes a prompt, run `python nlp/prompt_tests/run_regression.py` (see `nlp/prompt_tests/README.md`).
