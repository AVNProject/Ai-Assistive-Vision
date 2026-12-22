# Test report: demo voice commands through VoiceFlow (WS14-10)

Date: 2026-12-22 | Run by: Boda | Workstream: WS-14 | Gate: G3
Build or commit: this branch | Result: Pass with fakes; phone run still to do

## Summary

Ten voice lines from demo scenarios 1, 7, 8 and 9 run from the wake word to the speaker with fakes, offline. Two lines of the demo script match no rule; both are listed below. Real speech output on a phone has not been tested, so the task's acceptance is only partly met.

## Scope

Scenarios 1, 7, 8 and 9, voice part only. Real: `VoiceFlow`, the rule router, the dispatcher and the priority engine. Fake: wake word, speech recognition, speaker and the modules behind each step. Yes/no confirmation (WS14-09) is not included.

## Environment

- Device: laptop, JVM tests
- Backend: not used
- Connectivity: offline

## Method

1. From `android/`, run `./gradlew :app:testDebugUnitTest --tests "*DemoCommandsFlowTest"`.
2. Read `android/app/build/reports/demo-commands.jsonl`: one line per command with the intent, the number of sentences spoken and the time.

## Results

| Scenario | Command | Intent | Sentences spoken | Time (ms) | Pass |
| --- | --- | --- | --- | --- | --- |
| 1 | What's around me? | `DESCRIBE` | 1 | 69 | yes |
| 7 | Take me to the nearest pharmacy. | `NAVIGATE` | 2 | 7 | yes |
| 7 | Stop navigation. | `STOP_NAVIGATION` | 0 | 1 | yes |
| 8 | Open WhatsApp and read my new messages. | `LAUNCH_APP+WAIT+READ_SCREEN` | 2 | 2 | yes |
| 8 | Read my new messages. | `LAUNCH_APP+WAIT+READ_SCREEN` | 2 | 1 | yes |
| 8 | Scroll down. | `SCROLL` | 1 | 0 | yes |
| 8 | Summarize these. | `SUMMARIZE` | 2 | 0 | yes |
| 8 | Open Facebook. | `LAUNCH_APP` | 1 | 2 | yes |
| 9 | SOS! | `SOS` | 0 | 0 | yes |
| 9 | Cancel. | `CANCEL` | 0 | 0 | yes |

The SOS countdown and the reply to "cancel" are spoken by the SOS module, so the voice flow says nothing for them. The first command's time includes start-up.

The times are laptop times with fakes. They say nothing about delay on a phone.

## Evidence

- `android/app/src/test/kotlin/avn/app/voice/DemoCommandsFlowTest.kt`

## Issues found

- **"Help, SOS" does not start SOS** (high). It is the scripted line of scenario 9, but the emergency list holds only exact phrases such as "sos" and "help me". Offline the user hears "I can't do that offline." Fix: add `help sos` and `sos help` to the emergency phrases in `RuleIntentParser.kt`.
- **"Open Facebook and summarize this post" matches no rule** (medium). It needs the cloud. Fix: split it into two commands in `docs/demo-script.md`, or add a rule.

## Consent reference

Not a field test.

## Conclusion

The ten commands pass with fakes. Still to do: repeat them on a phone with real speech output, and fix the two issues.
