# Gate 2 exit check · WS25-18 · AVN-296

**HOLD — no phone run attached.** This is a review worksheet. The reviewer records the gate decision after checking evidence. A simulated response or a passing build cannot demonstrate a phone capability.

Record the build SHA, device and Android version, date, operator, reviewer, enabled real seams and model verification result. Verify both model files against the manifest, consent and permissions, engine audio and the offline path. Disable real SOS destinations. Use a spotter and a stationary indoor test setup. Keep evidence private and link only anonymous IDs.

| Capability | Action on the phone | Pass condition | Result / evidence |
| --- | --- | --- | --- |
| Detect | Present a chair, then clear the scene | Real camera and detector report the chair, then clear it | Pending |
| Warn | Move a prop closer while the tester stays still | Engine speaks an appropriate qualitative warning without repeated chatter | Pending |
| Read text | Show a printed synthetic phrase and request reading | OCR reads the correct phrase once through the engine | Pending |
| Wake word | Try silence, then the wake phrase | No wake during silence, one transition to listening on the phrase | Pending |
| STT | Speak a supported command, then repeat with cancellation | Final result routes once, cancellation returns to idle without executing | Pending |

## Supporting runs

- **AVN-17** — rotate, background, lock and unlock, compete for the camera and simulate a thermal pause. Confirm degraded health on contention, release on pause without a service, resume within 2 s and zero new frames after stop. Record start/end memory and camera ownership over 30 minutes.
- **AVN-112** — start the foreground service, check at 5 and 30 minutes with screen off, record any restart, verify one speech output and stop from the UI. During service use, a screen lock alone must not stop the pipeline.
- **AVN-248** — rehearse scenarios 1–5 from [the script](../demo-script.md) on the phone. Record each elapsed time, fallback used and total against 8–10 minutes. Adjust the script from actual timing.

## Review decisions

| Scope | Evidence to review | Recorded decision |
| --- | --- | --- |
| Faces | AVN-209, PR #98 recommends no-go. Confirm the decision with the gate reviewer. | Pending confirmation |
| Currency | Attach the recognition evaluation, limitations and owner recommendation. | Pending |

For each failed capability add the task ID, owner and rerun date. Record a GO only after all five demonstrations pass and both scope decisions are recorded. Record a NO-GO for a failed required check. Leave missing evidence pending.

Run date ____   Build ____   Device ____   Evidence IDs ____   Decision ____   Reviewer ____
