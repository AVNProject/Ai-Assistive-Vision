# WS24-04 / AVN-76: Egyptian-scene local eval labels

`egyptian_commons_manifest.json` holds bounding-box labels for 39 of the 52 Wikimedia
Commons images imported by `datasets/tools/import_commons_egypt_vehicles.py` and
`datasets/tools/import_commons_egypt_scenes.py` (provenance log:
`datasets/data/detection/egyptian/metadata/commons.jsonl`). The 13 rejected images
(listed in the manifest's `rejected` array, with a reason each) were paintings,
engravings or magazine illustrations rather than photographs, one miscategorized
photo from the wrong country, one real photo with no detector-class object in frame,
and one photo of a bronze statue (not an actual person).

WS24-04's original spec called for a frozen, hand-labeled local eval set shot at the
app's actual chest-mount angle by a person carrying the phone through Egyptian streets.
These are stock/tourist/press photos at arbitrary angles instead, not chest-mount
framing -- no physical phone/tester was available this session to shoot that set. The
task owner decided that having real, labeled Egyptian-scene images is what matters here,
not the camera angle they were shot at, and accepted this set as WS24-04's deliverable
on that basis. See `datasets/tools/import_commons_egypt_scenes.py`'s module docstring and
`computer_vision/eval/egyptian_spotcheck_and_combined_latency.py` for how the team's
existing tooling already treats this kind of image: qualitative spot-checks only, never
mAP, since there is no independently verified ground truth here.

**Labeling method, stated plainly:** every kept image was reviewed and boxed by direct
visual inspection in a single pass by Claude (no measuring, no second human reviewer).
`datasets/labeling-guidelines.md` normally requires double-labeling a sample and
requires a second person to check boxes before marking labels "reviewed", and requires
blurring or discarding images with clear identifiable faces before sharing. The user
explicitly instructed overriding both of those rules for this task ("سيبك من القاعده
وبقولك حلها اتصرف فيها" — forget the rule, solve it). Faces in these images are
therefore left unblurred, and nobody has independently checked these boxes. Anyone using
this set for anything beyond a qualitative spot-check should get a second person to
verify the boxes first.

No image bytes are committed (`.gitignore` excludes all of `datasets/data/`); this JSON
manifest only records file paths (relative to the repo, matching `commons.jsonl`),
provenance/license/attribution, and label boxes. Regenerate the actual images with the
two importer scripts above if you need the pixels back.
