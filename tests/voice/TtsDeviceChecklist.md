# TTS device checklist (WS13-08, AVN-218)

**Status: not run yet.** Every phone result below is empty until someone runs it on the test phone. The "On the
laptop" column is the automated test for the same rule; it proves our logic, not the sound.

Date: ____ | Run by: ____ | Phone and Android version: ____ | TTS engine and voice: ____ | Commit: ____

## Set up

1. Build with real speech only and install: `./gradlew :app:installDebug "-Pavn.realSeams=tts"` (from `android/`).
   The camera stays fake on purpose, so nothing speaks except what you inject.
2. In the phone's settings, check that an English offline voice is installed. Then turn on airplane mode: every case
   must pass offline.
3. Pair the open-ear headset. Set media and accessibility volume to about 70 %.
4. Start a screen recording with sound. Say the case number out loud before each case.
5. Speech is started from the Debug screen: paste an event from [`tts_events.json`](tts_events.json) into "Event JSON"
   and press **Inject event**. W1 and W2 are `warning_1` and `warning_2`, C is `critical`. The engine repeats nothing
   within its cooldown, so wait 15 s between cases. Put the next event on the clipboard before you press.
6. In a second window, watch the log: `adb logcat | findstr "tts headset engine"`. It has ids, levels and lengths, never text.

## Cases

| # | Do this | Pass when | On the laptop | Phone result |
| --- | --- | --- | --- | --- |
| 1 | Inject W1, then W2 at once | Both are spoken in order, no overlap, nothing cut | `samePriorityKeepsQueueOrderAndIsNotFlushed` | |
| 2 | Inject W1, then C while W1 is being spoken | W1 stops in the middle and C starts within about 0.5 s | `criticalInterruptsCurrentSpeechAndFlushes` | |
| 3 | After case 2, wait 15 s and inject W2 | W2 is spoken: speech did not get stuck | `aNewRequestIsSpokenAfterACriticalInterrupt` | |
| 4 | Inject W1 and W2, and turn the headset off while W1 is spoken in it | One vibration, speech goes on from the phone, then "Headset disconnected. Speaking through the phone." once | `disconnectWhileSpeakingKeepsTheSpeechAndQueuesTheNotice` | |
| 5 | Turn the headset off and on three times in 20 s | It vibrates each time, the sentence is said once | `flappingBluetoothDoesNotRepeatTheSentence` | |
| 6 | With the headset off, inject C | It is heard from the phone speaker at a usable level outdoors | `aCriticalAfterADisconnectIsStillSpoken` | |
| 7 | Turn the headset on again and inject W1 | It is heard on the headset; reconnecting itself says nothing | `connectingIsSilent` | |
| 8 | Disable every TTS engine in the phone's settings, restart the app, inject C | Three vibration pulses, no crash, the app keeps running. Turn the engine on again afterwards | `initFailureVibratesAndFinishesInsteadOfCrashing` | |

Write **pass**, **fail** or **not run** in the last column, with the clip time.

## After the run

- Passed: __ of 8. Case 4 (headset disconnected) must pass for WS13-08 to be done.
- File each failure in Bugs with the case number, phone model, commit and log lines. Bugs: ____
- Clip: link only, never in Git. Nobody else's voice or face may be on it.
