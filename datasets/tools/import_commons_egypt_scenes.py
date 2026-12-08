#!/usr/bin/env python3
"""Import reusable Egyptian person/chair/bench image candidates from Wikimedia Commons.

WS24-04's committed deliverable (a frozen, hand-labeled, chest-mount-angle local eval set)
needs a person physically carrying the mount through Egyptian streets -- that part cannot be
done remotely, and no public image source fixes that: these are stock/tourist/press photos at
arbitrary angles, not the chest-height framing the detector actually sees in the app. This
script only widens datasets/tools/import_commons_egypt_vehicles.py's same license-safe pattern
from vehicles to the other two classes the real shipped detector also carries (see
android/app/src/main/resources/config/detector.json): person and bench, plus chair via café
scenes. It does not label images either: every imported record keeps "annotation_status":
"unlabeled", exactly like the vehicle import, and is useful only the same qualitative way
computer_vision/eval/egyptian_spotcheck_and_combined_latency.py already uses the vehicle photos
for -- "does this fire at all on a real local scene", never mAP (no ground truth exists here).

Shares the vehicle importer's fetch/license/provenance logic rather than reimplementing it, and
writes into the same manifest (datasets/data/detection/egyptian/metadata/commons.jsonl) so there
is one provenance log for every Commons-sourced image regardless of class.

Usage:
    python datasets/tools/import_commons_egypt_scenes.py [--max-per-category 25]
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
from pathlib import Path
from urllib.request import Request, urlopen

sys.path.insert(0, str(Path(__file__).resolve().parent))
from import_commons_egypt_vehicles import (  # noqa: E402
    ALLOWED_LICENSE,
    ROOT,
    category_files,
    clean_html,
    safe_name,
)

DEFAULT_OUT = ROOT / "datasets/data/detection/egyptian"
# Candidate class is a soft hint for what the photo probably contains, same convention the
# vehicle importer uses -- not a label. A Cafés-in-Cairo photo usually has chairs *and* people;
# the real class(es) present are only settled once a human labels the image.
CATEGORIES = {
    "person": "Category:People of Cairo",
    "chair": "Category:Cafés in Cairo",
    "bench": "Category:Benches in Egypt",
}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--max-per-category", type=int, default=25)
    args = parser.parse_args()
    if args.max_per_category < 1:
        parser.error("--max-per-category must be positive")

    image_dir = args.output / "images/commons"
    metadata_dir = args.output / "metadata"
    image_dir.mkdir(parents=True, exist_ok=True)
    metadata_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = metadata_dir / "commons.jsonl"
    existing: set[str] = set()
    if manifest_path.exists():
        for line in manifest_path.read_text(encoding="utf-8").splitlines():
            try:
                record = json.loads(line)
                existing.add(record.get("page_url", ""))
            except json.JSONDecodeError:
                continue

    added = skipped = 0
    with manifest_path.open("a", encoding="utf-8") as manifest:
        for class_candidate, category in CATEGORIES.items():
            for page in category_files(category, args.max_per_category):
                info = page["imageinfo"][0]
                ext = info.get("extmetadata", {})
                license_name = clean_html(ext.get("LicenseShortName", {}).get("value", ""))
                if not ALLOWED_LICENSE.match(license_name):
                    skipped += 1
                    continue
                page_url = info.get("descriptionurl", "")
                if not page_url or page_url in existing:
                    skipped += 1
                    continue
                image_url = info.get("thumburl") or info.get("url")
                mime = info.get("thumbmime") or info.get("mime", "")
                extension = {"image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp"}.get(mime)
                if not extension or not image_url:
                    skipped += 1
                    continue

                request = Request(image_url, headers={"User-Agent": "EgyptianAssistiveVisionDataset/1.0 (research project)"})
                try:
                    with urlopen(request, timeout=45) as response:
                        content = response.read()
                except Exception as exc:  # keep processing remaining files
                    print(f"Download failed: {page.get('title')}: {exc}")
                    time.sleep(2)
                    continue
                digest = hashlib.sha256(content).hexdigest()
                filename = f"{digest[:12]}_{safe_name(page.get('title', ''), extension)}"
                destination = image_dir / filename
                if not destination.exists():
                    destination.write_bytes(content)
                record = {
                    "file": str(destination.relative_to(ROOT)),
                    "sha256": digest,
                    "page_title": page.get("title", ""),
                    "page_url": page_url,
                    "source_file_url": info["url"],
                    "download_url": image_url,
                    "candidate_class": class_candidate,
                    "source_category": category,
                    "license": license_name,
                    "license_url": ext.get("LicenseUrl", {}).get("value", ""),
                    "author": clean_html(ext.get("Artist", {}).get("value", "")),
                    "credit": clean_html(ext.get("Credit", {}).get("value", "")),
                    "attribution": clean_html(ext.get("Attribution", {}).get("value", "")),
                    "downloaded_at_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    "annotation_status": "unlabeled",
                }
                manifest.write(json.dumps(record, ensure_ascii=False) + "\n")
                manifest.flush()
                existing.add(page_url)
                added += 1
                print(f"Imported candidate ({class_candidate}): {filename} [{license_name}]")
                time.sleep(2)
    print(f"Done: imported={added}, skipped_or_already_present={skipped}")
    print(f"Images: {image_dir}")
    print(f"Provenance: {manifest_path}")


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as exc:
        raise SystemExit(str(exc)) from exc
