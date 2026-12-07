# Privacy review checklist (WS28-07)

Use this checklist for every release candidate and for any PR that adds a sensor, a cloud call, a log line,
a stored field or a new key. It turns the rules in `CLAUDE.md`, `android/CLAUDE.md`, `backend/CLAUDE.md`
and `docs/consent.md` into checks a reviewer can run.

## How to use it

1. Copy the table for your area into the PR body (or the release notes) and fill **Result** with
   `pass`, `fail` or `n/a` plus the evidence (test name, log excerpt, screenshot).
2. A `fail` on a **Must** item blocks the merge or the release. A `fail` on a **Should** item needs a
   Notion task and an owner before merging.
3. Do not mark an item `pass` from reading code alone when the **How to test** column names a test or a
   device step: run it and quote the real result.

Status column: what is true on `develop` on 7 Dec 2026 (after PR #100). "Open" means the check exists but
the code it checks is not built yet; the item still applies once that code lands.

## 1. Consent (WS28-01)

| ID | Check | Tier | How to test | Status (7 Dec) |
| --- | --- | --- | --- | --- |
| C1 | Nothing is granted on a fresh install; each `ConsentScope` starts off. | Must | Clear app data, open Settings: every switch off. `ConsentGuardTest.gateBlocksCameraWithoutConsent`. | Pass (test) |
| C2 | Each scope is separate: camera consent does not allow cloud uploads of frames, screen reading does not allow cloud screen summaries. | Must | `ConsentGuardTest.gateBlocksCloudCallWithoutConsent`. | Pass (test) |
| C3 | A revoke takes effect at the next start or call, with no app restart. | Must | `ConsentGuardTest.revocationIsHonouredOnTheNextCall`. | Pass (test) |
| C4 | A denied check is spoken through the engine (short sentence), never thrown, never silent. | Must | `ConsentGuardTest.everyScopeHasAShortSpokenMessage`; on device, revoke CAMERA and start the camera: the denial is spoken. | Pass (test); device step open |
| C5 | Every sensor start point is wrapped by `ConsentGuard`: camera (WS-04), wake word and STT (WS-11, WS-12), screen reading (WS-17, WS-18), face enrolment (WS-08). | Must | `grep -rnE "(guard|check)\(ConsentScope\.(CAMERA|MICROPHONE|SCREEN_READING|FACES)" android/app/src/main`: one hit per start point. | Open: the camera, microphone and screen start points do not call the guard yet (`docs/consent.md`, "Not done in WS28-01") |
| C6 | Consent text says what is collected, where it goes and how to revoke it, in plain words. | Should | Read each `ConsentScope.label` aloud with TalkBack. | Labels exist; review open |

## 2. Logs (WS-27, WS28)

| ID | Check | Tier | How to test | Status (7 Dec) |
| --- | --- | --- | --- | --- |
| L1 | No frame, screenshot, screen text, notification text or sender, transcript, OCR text or embedding is logged on Android. | Must | `NotificationSourceContractTest.notificationTextAndSenderAreNeverLogged`, `BackendClientTest.logsHoldMetadataOnly`; on device run a 5-minute session and `grep` the pulled `files/logs/avn.jsonl` for a seeded phrase. | Pass (tests); device grep open |
| L2 | Content keys are redacted by the logger itself, not only by careful callers. | Must | `JsonLinesLogger` replaces `CONTENT_KEYS` with `[redacted]`; `SafeLoggerTest` (PR #96) seeds names, numbers and messages and checks none reach the line. | Partly: key redaction on `develop`; value checks wait on PR #96 (AVN-271) |
| L3 | Backend logs hold the key id, never the key, and never request bodies with content. | Must | `pytest backend/tests/test_auth.py::test_logs_hold_key_id_never_the_key`. | Pass (test) |
| L4 | Logs rotate and stay on the phone; no log upload path exists. | Must | `JsonLinesLogger` caps the file (`MAX_FILE_BYTES`) and keeps one `.1`; `grep -rn "avn.jsonl" android/app/src/main` shows no upload. | Pass (code read + grep) |
| L5 | Field-test logs pulled from phones are stored outside Git. | Must | `tests/field_logs/*` is git-ignored; `git status` after copying a log shows nothing to add. | Pass (`.gitignore`) |

## 3. Faces (WS-08)

| ID | Check | Tier | How to test | Status (7 Dec) |
| --- | --- | --- | --- | --- |
| F1 | Face recognition is off unless the `FACES` scope is granted, and only people who agreed are enrolled. | Must | `ConsentGuardTest` covers the scope; enrolment flow asks for the person's spoken or written consent. | Open: enrolment not built; Gate 2 no-go proposed in PR #98 (AVN-209) |
| F2 | Only embeddings are stored, never face images or crops. | Must | `KnownPeople` table holds `embedding: ByteArray` and a name, no image column (`AvnDatabase.kt`); `FaceEmbedderContractTest` checks the embedder returns a vector only. | Pass (schema + test) |
| F3 | Strangers are announced as "someone you don't know", never described further. | Must | Engine scenario test once WS-08 lands. | Open |
| F4 | Deleting one person or everyone removes the embeddings at once, on the phone and the backend. | Must | Delete flow test (WS08 deletion task). | Open |

## 4. Screen (WS-17, WS-18)

| ID | Check | Tier | How to test | Status (7 Dec) |
| --- | --- | --- | --- | --- |
| S1 | Password fields are never read or sent. | Must | Screen fixture with an `isPassword` node: the snapshot text skips it. | Open: check when the real `ScreenReader` lands |
| S2 | `FLAG_SECURE` windows give an empty snapshot and no screenshot. | Must | TD-004 device test (AVN-100) with a banking app or a test activity that sets `FLAG_SECURE`. | Open (AVN-100 device part pending) |
| S3 | Deny-listed packages (banking, wallets) are never read, captured or sent. | Must | Unit test with a deny-listed package name once the deny-list lands; `ActiveWindowTracker.foreground` feeds the check. | Open |
| S4 | Only package and activity class names are kept about the app in front, never titles or text. | Must | `ActiveWindowTrackerTest.fiveAppSwitchesAreTrackedAndOwnAppAndSystemUiAreIgnored`. | Pass (test) |
| S5 | Every screen action is announced before it runs; send, delete, buy, pay, post, confirm are not performed. | Must | `ScreenActions` has no such method; review new action code. | Pass (interface) |

## 5. Notifications (WS-19)

| ID | Check | Tier | How to test | Status (7 Dec) |
| --- | --- | --- | --- | --- |
| N1 | Read-only: there is no reply, dismiss-with-action or send path. | Must | `NotificationSource` has only `pending()` and `markRead()`; `grep -rn "RemoteInput\|replyAction" android/app/src/main` finds nothing. | Pass |
| N2 | Only allowed apps are read; WhatsApp only by default; ongoing and system items are dropped. | Must | `AppFilterTest` (`testFilterAllowed`, `testFilterIgnoresSystem`). | In review: AVN-212 (`feature/android-notification-filter`) |
| N3 | Sender and text stay in memory, never in an `Event`, a log or the database. | Must | `NotificationSourceContractTest.aNotificationBecomesTheContractEventOnceTheEngineScoresIt`. | Pass (test) |
| N4 | Turning notification access off is detected and explained, not a silent failure. | Should | WS19-08 (AVN-217). | Open |

## 6. Cloud (WS-21, WS-22)

| ID | Check | Tier | How to test | Status (7 Dec) |
| --- | --- | --- | --- | --- |
| K1 | Every cloud call checks its consent scope before any network I/O. | Must | `BackendClientTest.noConsentMeansNoNetworkCall`; `ApiScreenSummaryClient` also checks `CLOUD_SCREEN` before calling. | Pass (test) |
| K2 | Cloud calls use HTTPS outside the emulator; cleartext is off in the manifest. | Must | `manifestPlaceholders["cleartext"] = "false"` in `app/build.gradle.kts`; field build `avn.backendUrl` starts with `https://`. | Pass (config); field URL check per release |
| K3 | The backend does not store frames or screen content; only the event log and opt-in embeddings. | Must | Read `backend/app/db/migrations/0001_initial_schema.up.sql`: no image, audio or screen-text column; `pytest backend/tests/test_db_migrations.py` green. | Pass (tests) |
| K4 | AI (VLM/LLM) answers are informational: never Critical or Warning, "I may be wrong" when unsure. | Must | Engine scenario tests for `AI_ANSWER` priority. | Review per release |
| K5 | Provider keys live on the backend only; the app never holds them. | Must | `grep -rnE "sk-[A-Za-z0-9]{16,}|api[_-]?key\s*=\s*\"[A-Za-z0-9]{20,}" android/` finds no key; the only key the app knows is the per-install `avn.apiKey` (P2). | Pass (grep) |

## 7. Keys and secrets (WS03-08, WS28)

| ID | Check | Tier | How to test | Status (7 Dec) |
| --- | --- | --- | --- | --- |
| P1 | No secret in Git history. | Must | CI job "Secret scan" (gitleaks over full history) is green on the PR. | Pass (CI) |
| P2 | The per-install API key and backend URL come from Gradle properties, never from a committed file. | Must | `app/build.gradle.kts` reads `avn.apiKey` / `avn.backendUrl`; `local.properties`, `.env*`, `*.jks` are git-ignored. | Pass |
| P3 | The backend logs the key id, never the key. | Must | Same test as L3. | Pass (test) |
| P4 | Spending limits are set on every provider key before a field test. | Must | Screenshot of each provider's limit page in the release evidence. | Per release |
| P5 | Model weights, datasets and field recordings are never committed. | Must | `.gitignore` covers `*.onnx`, `*.tflite`, `*.pt`, `datasets/raw/`, media files; `git ls-files | grep -E "\.(onnx|tflite|pt|mp4|jpg|wav)$"` is empty apart from fixtures. | Pass |
| P6 | Licence notices ship with the APK (AGPL detector, TD-001). | Must | `NOTICE.md` is bundled in the field-test APK. | Per release |

## Release sign-off

| Release | Reviewer | Date | Must items failed | Notes |
| --- | --- | --- | --- | --- |
| | | | | |
