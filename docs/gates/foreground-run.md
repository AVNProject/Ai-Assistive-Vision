# AVN-112 · WS03-10 · Service acceptance

Use the team phone with explicit camera consent and a real camera binding. Note the device, Android release, build revision and run ID. Use synthetic objects and no bystanders. Keep logs restricted. No microphone recordings, screenshots or frames belong in the evidence.

1. With no eligible permission, attempt start. Expect a clean stop and no camera start. With only microphone permission, expect no camera pipeline, and `camera` and `detection_pipeline` as DOWN on the Debug screen. Grant the camera without pressing Start again: expect both as OK and one warning for a test object.
2. Enable camera permission and consent, then start twice. Check one service, one pipeline and one speech output. Confirm there is no repeated message for one event.
3. Lock the screen for 30 minutes. At 5 and 30 minutes inspect service uptime and process ID with `adb shell dumpsys activity services avn.app` and `adb shell pidof avn.app`. Verify real processing using the team's frame counters. Record any restart and degraded state. A live PID alone does not demonstrate frame processing.
4. Stop from the app. Check that foreground notification, wake lock and camera use end after leaving the activity. Restart while visible and repeat a test detection. A refused background restart must stop without a retry loop.

| Check | Evidence ID | Result |
| --- | --- | --- |
| No permission and no camera type | Pending | Pending |
| Camera granted after the start | Pending | Pending |
| Repeated starts, one speech output | Pending | Pending |
| 5 minutes and 30 minutes | Pending | Pending |
| Stop and restart | Pending | Pending |
