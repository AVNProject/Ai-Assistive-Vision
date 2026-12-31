# Test report: wake word in street noise (WS11-08, AVN-86)

**Status: not run yet.** This is the worksheet for the run. Result: Blocked until there is a trained phrase model.

Date: ____ | Run by: ____ | Workstream: WS-11 | Gate: G3 | Build or commit: ____ | Result: ____

## Before the run

| Needed | State |
| --- | --- |
| Wake word engine in the voice flow (AVN-83, AVN-84) | Code done. Never run on a phone |
| The team's wake phrase, and a phrase model trained on it (TD-002: the ready-made ones may not be shipped) | **blocks** |
| The three model files in `models/manifest.json`, then `python scripts/fetch_models.py --android` | **blocks** |
| Test phone, open-ear headset, a volunteer with a signed consent form | |

## Set up

1. From `android/`: `./gradlew :app:installDebug "-Pavn.realSeams=wakeword"`. Camera and speech stay fake, so only the
   wake word is tested and the phone never talks to itself.
2. Open the Debug screen and check `wakeword: OK`. `DOWN` means the model files are missing.
3. Write down `threshold` and `patienceFrames` from `config/wakeword.json`: ____ / ____
4. Keep the log: `adb logcat | findstr "wakeword"`. Each wake is one line with a score and `latency_ms`. It never has audio.
5. Do not record the street. If a clip is needed for training, use the volunteer's own voice, with consent, outside Git.

## Walk (30 minutes)

Chest-mounted phone, normal walking speed. The volunteer says the phrase once every 2 minutes (15 times), at the times
below, and nothing close to it in between. A helper marks each one.

| # | Minute | Place (busy road, side street, shop) | Woke? | Score in the log |
| --- | --- | --- | --- | --- |
| 1 | 1 | | | |
| 2 | 3 | | | |
| 3 | 5 | | | |
| 4 | 7 | | | |
| 5 | 9 | | | |
| 6 | 11 | | | |
| 7 | 13 | | | |
| 8 | 15 | | | |
| 9 | 17 | | | |
| 10 | 19 | | | |
| 11 | 21 | | | |
| 12 | 23 | | | |
| 13 | 25 | | | |
| 14 | 27 | | | |
| 15 | 29 | | | |

False triggers (a wake in the log when nobody said the phrase):

| Minute | What was heard (bus, music, a conversation nearby) | Score |
| --- | --- | --- |
| | | |

## Results

- False triggers per hour = false triggers / minutes listening x 60
- Miss rate = phrases that did not wake / phrases said

| Metric | Target | Measured | Meets target |
| --- | --- | --- | --- |
| Minutes listening | 30 | | |
| False triggers per hour | team decides before the walk: ____ | | |
| Miss rate | team decides before the walk: ____ | | |
| `latency_ms`, median and worst | under 200 | | |
| Battery used in 30 minutes | note it, no target set | | |

## If it is not good enough

Change one number in `config/wakeword.json`, then walk again:

| Problem | Change | Cost |
| --- | --- | --- |
| Too many false triggers | `threshold` 0.5 to 0.6, or `patienceFrames` 1 to 2 | More misses; patience also adds 80 ms |
| Too many misses | `threshold` 0.5 to 0.4 | More false triggers |
| Both | Train the phrase model again with street noise mixed in | Time |

Second walk with threshold ____ and patience ____: false triggers per hour ____, miss rate ____.

## Issues found

- BUG-____: ____

## Consent reference

Consent form ID: ____. No names or contact details.

## Conclusion

____
