# WS04-08 · Camera capture protocol · AVN-21

**Current evidence** — No clips recorded in this patch. Use only the approved offline test phone, a spotter and a controlled indoor course. Keep the assistant in test mode. Stop if the mount shifts, the phone overheats or anyone enters the area. Never use live traffic.

## Set up

1. Get specific permission for recording, storage, review and deletion from each adult in view before filming. Keep the consent record and deletion date in the restricted project store. Exclude bystanders, personal screens and identifying details. Use an empty set if consent is missing.
2. Fix the rear camera at the centre of the chest. Start at 1.30 m above the floor and 10 degrees down from horizontal. Measure the actual lens height and pitch for each take. These are proposed starting values. Check the horizon and floor are visible, secure the strap and keep the lens clear.
3. Use the same phone, landscape orientation, 720p at 30 fps where supported, audio off, location tagging off and cloud sync off. Record actual resolution, light and camera settings privately. Use a dedicated recording tool with permission. AVN must never persist camera frames.
4. Record 8–12 seconds per row. Start with two seconds still, keep the path clear and stop well before obstacles. Label using the anonymous case ID. No names in filenames.
5. Replay offline and check orientation, visibility, timing, no audio or identifying metadata, and expected labels. Retake failures. Store the six clips outside Git on encrypted restricted storage. Delete rejected takes and remove accepted takes on the agreed date or withdrawal.

## Required takes

| ID | Scene | Expected review |
| --- | --- | --- |
| C01 | Approach a stationary chair with a spotter | Chair track remains visible as it grows |
| C02 | Consenting adult crosses a clear walkway | Person track enters and exits |
| C03 | Toy vehicle rolls across the scene from one side | Mark direction and time in view, never infer road performance |
| C04 | Small group of consenting adults in a room | Review occlusion and duplicate tracks |
| C05 | Same stationary chair in dim light, operator stationary | Record missed detections and low-light behaviour |
| C06 | Empty indoor path, daylight | Count false warnings |

Copy the [manifest](../tests/fixtures/video/manifest.csv) outside Git. Fill measured values, consent status, private asset reference and SHA-256 only after checking the file. A planned row does not count as evidence.
