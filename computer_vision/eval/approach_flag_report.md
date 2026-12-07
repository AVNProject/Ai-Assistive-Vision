# Approach flag on labelled clips (WS06-05, AVN-44)

7 Dec 2026. Test: `android/app/src/test/kotlin/avn/app/vision/ApproachFlagTest.kt`
(`approach_flag_test` on the board). Clips: `tests/fixtures/approach/` (authored with
`scripts/make_approach_fixtures.py`, fixed seed) plus the WS05-03 clip `car_from_right.json`.
Each clip is one object, 1080x1920 portrait, one frame every 100 ms, replayed through the real
`IouTracker` with the shipped `config/tracker.json`.

**Flagged** means the flag was raised at some frame while the object was tracked; that is what
makes `TrackEventBuilder` send `vehicle_approaching` to the engine. The flag is a yes/no trend
only: no speed, distance in meters or time-to-collision is computed anywhere.

## The change: a 1 s window instead of 0.5 s

The flag compares the mean box area of the later half of a track's history with the earlier half.
With `historySize` 6 (0.5 s at 10 fps) the halves are only 0.3 s apart, so a car needed about +10 %
area every frame (about 2.6x per second) before it was flagged. The labelled clips showed what that
misses: a car growing 2.5x in 1.1 s straight ahead and a `transportation` box growing 2x on the left
were **not flagged at all**, and a bus growing 2.4x with two missed frames was flagged for one frame
only. Only the very fast `car_from_right` was flagged steadily.

`historySize` is now 10 (1 s). The growth thresholds (x1.35 standing, x1.65 walking), the 5
observations and the 350 ms minimum span are unchanged. A window of 8 still missed the
`transportation` clip, so 10 is the smallest that catches every labelled approach while standing.

## Results (historySize 10)

| Clip | Truth | User walking | Flagged | First flag | Frames flagged |
| --- | --- | --- | --- | --- | --- |
| `car_from_right` (WS05-03) | approaching | no | yes | 400 ms | 8 / 12 |
| `car_approach_center` | approaching | no | yes | 600 ms | 6 / 12 |
| `transportation_approach_left` | approaching | no | yes | 800 ms | 3 / 12 |
| `bus_approach_with_gap` (2 missed frames) | approaching | no | yes | 800 ms | 6 / 14 |
| `car_fast_approach_while_walking` | approaching | yes | yes | 600 ms | 6 / 12 |
| `car_approach_while_walking` | approaching | yes | **no (known miss)** | - | 0 / 12 |
| `car_parked_jitter` (+-5 % box noise) | not approaching | no | no | - | 0 / 14 |
| `car_receding` | not approaching | no | no | - | 0 / 12 |
| `car_passing_lateral` | not approaching | no | no | - | 0 / 14 |
| `car_parked_user_walking` | not approaching | yes | no | - | 0 / 12 |
| `person_approach` (grows 3x) | not a vehicle | no | no | - | 0 / 12 |
| `car_too_brief` (3 frames) | too short to tell | no | no | - | 0 / 3 |

5 of 6 approaches flagged, 0 of 6 non-approaches flagged. With historySize 6 the four standing-still
approaches gave 2 of 4 (`car_from_right`, and the bus for a single frame), also with 0 false flags.

## Known limits

- **Walking hides slow approaches.** `car_approach_while_walking` grows about 1.5x per 0.5 s, under
  the walking threshold of 1.65, which exists so a parked car does not alarm while the user walks
  towards it (`car_parked_user_walking`, about 1.2x, stays quiet). The same clip with the user
  standing is flagged. Only faster approaches (`car_fast_approach_while_walking`) are flagged while
  walking. Lowering 1.65 needs real walking clips, not authored ones.
- **The flag can drop again.** On a steady approach the relative growth per window falls as the box
  gets big, so the flag is on for part of the clip (3 to 8 frames above). The engine already spoke
  the alert at the first flag; whether the flag should latch until the track shrinks or is lost is
  open for the engine owner.
- **Authored clips, not recordings.** The paths are linear with small jitter. Real chest-mount
  clips (WS-04/WS-24) must re-run this table before Gate 2 numbers are quoted.
- A 1 s window means the first flag comes at 400 to 800 ms after the vehicle is first tracked.
