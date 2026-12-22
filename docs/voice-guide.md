# Voice guide

Wake word, speech recognition, intents and speech output, for rehearsal and handover (WS-11 to WS-14, AVN-229).
Phrase tables: `docs/intents.md`. Demo script: `docs/demo-script.md`. Print the [command card](voice-command-card.md) for rehearsals.

**Status, 22 Dec 2026.** The parts below are built and tested with fakes. Those marked *in review* are in open pull requests, not in `develop`. `VoiceFlow` is not started by the app yet, and nothing here has been run on a phone.

## One voice turn

```
wake word -> listen -> transcript -> intent router -> plan -> (yes/no) -> dispatcher -> module
                                                                                         |
                          speaker <- priority engine <- everything the user hears <------+
```

| Part | Code (`android/app/.../voice/`) | Status |
| --- | --- | --- |
| Wake word | `WakeWord`, `FakeWakeWord` | Fake only. The library is openWakeWord (TD-002); the model is still to come. |
| Speech to text | `SttEngine`, `AndroidSttEngine`, `SttFallback` | In review |
| Turn control | `VoiceFlow` | In review |
| Phrase rules | `RuleIntentParser`, `RuleIntentRouter` | In `develop` |
| Cloud intents | `CloudIntent`, for phrases no rule matches | In review |
| Asking back, yes/no | `ClarifyingIntentRouter`, `ConfirmationManager` | In review |
| Running the plan | `ActionDispatcher` | In review. Most steps still have stub handlers. |
| Speaking | `AndroidTtsEngine`, called only by the priority engine | In review |

Three rules explain most of the behaviour:

- **Only the priority engine speaks.** Voice code hands it text. A Critical alert cuts in and stops listening; the user wakes the phone again.
- **One turn at a time.** A wake word during a turn is ignored.
- **Rules first, cloud second.** Emergency phrases and common commands work with no network. The cloud never gets a phrase that a rule matched.

## What the user can say

| Say | It does | Works offline |
| --- | --- | --- |
| "What's around me?" | Describes the scene | No, the description comes from the cloud |
| "Is there...", "How many...", "What colour..." | Answers about the scene | No |
| "Read this" | Reads text in front of the camera | Yes |
| "What note is this?" | Names a banknote | Yes |
| "Take me to `<place>`" | Starts walking directions | No, but a route already started continues |
| "Stop navigation" | Ends the route | Yes |
| "Open `<app>`" | Opens an app, after a yes | Yes |
| "Read my new messages" | Opens WhatsApp and reads it, after a yes | Yes |
| "Read the screen", "Scroll down", "Go back" | Reads or moves the screen | Yes |
| "Summarize this" | Short summary of the screen | No |
| "SOS", "Help me", "Emergency" | Starts the SOS countdown | Yes |
| "Cancel", "Stop", "Repeat that" | Cancels, stops talking, says it again | Yes |
| "Louder", "Quieter", "Faster", "Slower" | Changes the voice | Yes |

This is the intended behaviour once each module is connected. The full list with every wording is in `docs/intents.md`. Sending, deleting, buying and paying are never performed.

SOS never asks "are you sure?". The spoken countdown (10 seconds) is the time to say "cancel".

## When it goes wrong

| The user hears | Why | Do this |
| --- | --- | --- |
| "I didn't hear anything. Please say it again." | Silence. It listens once more, then stops. | Speak right after the prompt |
| "Speech recognition needs the internet right now..." | The offline language pack is missing | Install offline English in the phone's speech settings |
| "I need microphone permission to hear you..." | Permission is off | See `docs/permissions-guide.md` |
| "I can't use the microphone right now..." | Another app holds the microphone | Close calls and recorders |
| "I can't do that offline." | No rule matched and there is no network | Use a wording from `docs/intents.md` |
| "I can't do that yet." | The step has no module behind it | Expected until that module is connected |

## Rehearse without a phone or a microphone

- **Debug tab** (debug build): type a phrase instead of saying it.
- **`FakeWakeWord`**: `trigger()` acts as the wake word.
- **`FakeSttEngine`**: queue phrases, silence or a failure with `enqueue(...)`.
- **`FakeSpeaker`**: records what would be spoken, and in which order.
- **`StubHandlers`**: stand in for the modules, with fixed answers.
- **Demo commands**: `DemoCommandsFlowTest` runs ten demo lines through all of these. From `android/`: `./gradlew :app:testDebugUnitTest --tests "*DemoCommandsFlowTest"`.

## Settings

Files are in `android/app/src/main/resources/config/`. All values are proposed until a phone run.

| File | Setting | Now |
| --- | --- | --- |
| `voice.json` | Longest listen after the wake word | 8 s |
| `voice.json` | Longest wait for speech to end | 30 s |
| `intent_clarify.json` | Ask again below this recognition confidence | 0.5 |
| `intent_clarify.json` | Wait for the reply to a question | 6 s |
| `sos.json` | SOS countdown | 10 s |

Real or fake parts are chosen at build time with `REAL_SEAMS` (`tts`, `stt`, `sms`, `sos`, `location`, `action_router`).

## Known limits

- English only. A few Arabic words are accepted as yes or no.
- No real wake word yet. Use the debug button.
- **"Help, SOS" does not start SOS**, although the demo script uses it. Say "SOS" or "Help me".
- "Open Facebook and summarize this post" matches no rule and needs the cloud. Say "Open Facebook", then "Summarize this".
- After "Open `<app>`" the phone asks for a yes, which the demo script does not show.
- The microphone may hear the phone's own voice in the "say it again" case. Pausing it is WS11-06.
- Recognition in noise, delay and battery use have not been measured.
