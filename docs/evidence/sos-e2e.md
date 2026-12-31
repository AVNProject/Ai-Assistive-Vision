# Test report: SOS end to end to a team phone (WS21-10, AVN-289)

**Status: not run yet.** This is the worksheet for the run. Result: Blocked until the two rows marked "blocks" are done.

Date: ____ | Run by: ____ | Workstream: WS-21 | Gate: G3 | Build or commit: ____ | Result: ____

## Before the run

| Needed | State |
| --- | --- |
| SOS state machine, location, SMS sender and speech joined (AVN-287) | Code done, tested with fakes only |
| Voice phrase and SOS button that call `Sos.trigger` (AVN-282, Mostafa O.) | **blocks**: today nothing in the app's UI or voice starts SOS |
| Failure handling: no permission, no signal, no GPS (AVN-288, Mostafa O.) | **blocks** the failure rows only |
| Two Android phones with SIM cards and credit; the receiving one belongs to a team member who agreed | |
| Real speech for the countdown (AVN-162, AVN-167): merge those branches, or read the countdown in the log | |

## Safety rules for this run

- Only team numbers. The sender refuses every number that is not in settings, and emergency numbers in all builds.
- Tell the person holding the team phone before each run. Nobody should react to a test message as if it were real.
- Blur the phone number and the map point in screenshots. Link them; never commit them.

## Set up

1. From `android/`: `./gradlew :app:installDebug "-Pavn.realSeams=sos,sms,location,tts"`.
2. In the app: Settings, "Emergency contacts (comma separated, team phones only)": the team phone's number with `+20`.
3. Allow SMS, location and microphone. Stand outside until the phone has a GPS position.
4. Start a screen recording on the test phone and film the team phone.
5. Keep the log: `adb logcat | findstr "sos sms"`. It has states, counts and reasons, never the number or the text.

## Runs

The countdown is 10 s (`config/sos.json`). "Time" is from the end of the spoken trigger to the SMS on the team phone.

| # | Run | Pass when | Time | Result | Clip |
| --- | --- | --- | --- | --- | --- |
| 1 | Voice SOS, online | Countdown is spoken, one SMS arrives with a map link to where you stand, "SOS sent to 1 contact." | | | |
| 2 | Voice SOS, mobile data and Wi-Fi off | Same as run 1: SMS needs no internet | | | |
| 3 | Voice SOS again, online | Same as run 1. Runs 1 to 3 are the three recorded passes | | | |
| 4 | Voice SOS, say "cancel" in the countdown | "SOS cancelled." and **no** SMS within 2 minutes | | | |
| 5 | Voice SOS twice within 5 s | One countdown, one SMS | | | |
| 6 | Contacts empty | "SOS failed. No emergency contacts are set up." and no SMS | | | |
| 7 | SMS permission taken away | "SOS failed. The app is not allowed to send text messages." | | | |
| 8 | Airplane mode | "SOS failed. There is no mobile signal.", never "sent" | | | |
| 9 | Location off | The SMS still arrives, without a position, and the user is told the location was missing | | | |

## Measurements

| Metric | Target | Measured | Meets target |
| --- | --- | --- | --- |
| Recorded passes of voice SOS (runs 1 to 3) | 3 of 3 | | |
| SMS after a cancel (run 4) | 0 | | |
| Distance between the map point and the real place | note it, no target set | | |
| Countdowns nobody asked for during the whole session | 0 | | |

## False triggers

Write down each one: time, what was said or heard, and whether it was cancelled in time.

| Time | What was heard | Cancelled in time |
| --- | --- | --- |
| | | |

## Issues found

- BUG-____: ____

## Consent reference

Consent form ID of the person holding the team phone: ____. No names or numbers here.

## Conclusion

____

## What the laptop already proves

`SosServiceTest`, `SosStateMachineTest`, `SmsManagerSenderTest` and `FusedLocationProviderTest` cover the same rules with
fakes: the order of the steps, cancel, double trigger, no contacts, refusals and a missing location. They do not prove
that an SMS leaves a phone. Only this run does.
