# Wake word spike (TD-002)

Runs openWakeWord and Porcupine on the same recorded clips and prints one comparison table per engine. It answers the accuracy questions of TD-002 (misses, false triggers per hour, detection delay, processing cost). Battery needs the phone, see the last section.

The recordings and the results stay on your computer. `.gitignore` here excludes `clips/`, `results/`, `*.wav`, `*.ppn` and `.env`, and `docs/branching.md` forbids committing recordings.

## Setup (PowerShell, Python 3.12)

```powershell
cd scripts\wakeword_spike
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt
python -m unittest test_metrics
```

Porcupine needs an AccessKey from the Picovoice Console. Set it for this window only and never write it in a file:

```powershell
$env:PICOVOICE_ACCESS_KEY = "<your key>"
```

## Record the clips
Use 16 kHz, mono, 16-bit WAV. Convert anything else with `ffmpeg -i in.m4a -ar 16000 -ac 1 -sample_fmt s16 out.wav`. Only record people who agreed to it.

**Positives** (`clips\positive`): one clip per utterance of the wake phrase. At least 60 clips: 3 speakers, 2 distances (about 0.5 m and 2 m), 10 repeats. Include some with moderate street noise. Trim each clip to about 0.5 s of silence before the phrase and 0.3 s after it. The tool assumes 0.3 s at the end (`--tail-pad`); if you trim differently, pass the real value, because detection delay is measured against the end of the phrase.

**Negatives** (`clips\negative`): recordings that never contain the wake phrase, at least 2 hours in total:
- 30 min walking outside with the phone in a pocket and in the hand
- 30 min near traffic and at crossings
- 30 min of TV, podcasts and talking that include words that sound like the phrase
- 30 min in a cafe or a crowd

**Same phrase for both engines.** Both ship a built-in `alexa`, so the bake-off uses it. The product phrase is chosen later, and the effort of making a custom phrase for each engine is logged separately (see the decision record).

## Quick check that the setup works
Not a result, only a check. These are the public sample clips of the openWakeWord project:

```powershell
New-Item -ItemType Directory -Force clips\positive, clips\negative | Out-Null
Invoke-WebRequest https://raw.githubusercontent.com/dscripka/openWakeWord/main/tests/data/alexa_test.wav -OutFile clips\positive\alexa_test.wav
Invoke-WebRequest https://raw.githubusercontent.com/dscripka/openWakeWord/main/tests/data/hey_mycroft_test.wav -OutFile clips\negative\hey_mycroft_test.wav
python spike.py --engine openwakeword --model alexa --positives clips\positive --negatives clips\negative --tail-pad 0
```

Expected: 1 positive, 1 hit, 0 false triggers. The first run downloads the openWakeWord models. Delete these two files before recording your own clips.

## Run both engines on the same clips

```powershell
python spike.py --engine openwakeword --model alexa --positives clips\positive --negatives clips\negative --settings 0.3 0.5 0.7 0.9 --out results\openwakeword.json
python spike.py --engine porcupine --keyword alexa --positives clips\positive --negatives clips\negative --settings 0.3 0.5 0.7 --out results\porcupine.json
```

`--settings` are openWakeWord thresholds and Porcupine sensitivities. Each row is one point on that engine's trade-off between misses and false triggers. Compare the engines at the same miss rate, for example the row nearest to 5% misses.

| Column | Meaning |
| --- | --- |
| Miss rate | Share of positive clips with no detection |
| False triggers per hour | Detections in the negative recordings divided by their length (a 2 s cooldown makes one utterance count once, `--cooldown`) |
| Latency median and p95 | Detection time minus the end of the phrase. Negative means it fired before the phrase ended |
| Real-time factor | Processing time divided by audio time on this computer. A cost indicator, not battery |

The wake word target in `architecture.md` WS-11 is detection latency under 200 ms. The laptop numbers compare the engines with each other; the phone decides whether the target is met.

## What this does not measure
- **Battery.** Measure it on the test phone with each engine's demo app (Porcupine's official Android demo, a community Android port for openWakeWord). Same conditions for every run: unplugged, screen off, same brightness and radios, 1 hour each. Run a baseline with no app, then each engine, and note the battery percentage at the start and at the end. If the phone and the demos are not available yet, say so in the decision record rather than estimating.
- **Phone microphone behaviour.** Clips recorded on the test phone are closer to real use than clips from a laptop microphone.
- **Custom phrase effort.** Log the hours it takes to produce a model for the real phrase with each engine.
- **Early triggers on positive clips.** A detection anywhere in a positive clip counts as a hit, including one in the silence before the phrase. Such a hit shows a latency far below zero (for example under -500 ms for a typical phrase). Look at the lowest values of `latencies_ms` (sorted) in the JSON output; a cluster of large negative values means false triggers are hiding as hits.

## Files
| File | Purpose |
| --- | --- |
| `spike.py` | Command line: runs one engine over the clips and prints the table |
| `engines.py` | openWakeWord and Porcupine adapters, WAV reading, clip streaming |
| `metrics.py` | Detections, miss rate, false triggers per hour, latency (pure functions) |
| `test_metrics.py` | Unit tests for the metrics and the clip timeline |
