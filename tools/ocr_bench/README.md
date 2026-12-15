# Offline OCR benchmark

Phase 0 of [plan.md](../../plan.md): measure today's **Text + formulas · offline** pipeline on a real phone before changing it.

## What you need

- The phone with USB debugging on, and the offline models already downloaded in the app (Settings → Offline OCR, plus Page layout if you want the detector comparison). The files live in the app's private `files/offline-ocr/<model id>/` folders.
- 10–15 photos of real pages. Aim for a mix: printed notes with equations, handwritten notes, a textbook or two-column page, slides or a screen, a shadowed or dark shot, and Malay, Chinese or mixed-language pages.
- Python 3 on this laptop (standard library only; `pip install rapidfuzz` makes scoring faster but is optional).

## Folder layout (git-ignored)

```
benchmark/
  pages/
    p01-printed-motion.jpg      the photo, straight from the phone
    p01-printed-motion.md       what a perfect transcription would be
    p01-printed-motion.json     optional: {"category": "printed", "language": "en"}
  results/<run>/                written by the runner: device.json, <page>.<variant>.json, report.md
```

`benchmark/` is in `.gitignore`, so personal photos never reach git. Only summary numbers go into the tracked [docs/ocr-baseline.md](../../docs/ocr-baseline.md).

## Writing ground truth

Write the `.md` file the way the app writes Markdown:

- Paragraphs separated by a blank line, in reading order (left column before right column).
- Display equations as `$$ ... $$` on their own lines; inline equations as `\( ... \)` (or `$ ... $`).
- `#` / `##` for headings, `-` or `1.` for lists. Leave out figures and tables, page headers, footers and page numbers unless you want the app to keep them.
- Type what is on the page, including mistakes in the original; don't fix the author's spelling.

Tip: run the app once and copy its result into the `.md` as a starting point, then correct it against the photo.

## Run it

```powershell
.\tools\ocr_bench\run-phone-benchmark.ps1
```

Options: `-Variants app,v3,nolayout`, `-Serial <id>` when several devices are connected, `-SkipInstall` to reuse the installed build.

Experiment switches (plan.md Phase 1), recorded in the run's `device.json`:

- `-Extra 'ocrSessionBudgetMb=0'` turns warm-session reuse off (every page opens and closes each model, as before Phase 1). Use it as the control in the same sitting: the phone's speed drifts by 25–40% between days and with temperature, so compare runs made back to back, not with an older run.
- `-Extra 'ocrXnnpack=true'`, `'ocrArena=false'`, `'ocrOptimizedCache=true'` try the XNNPACK provider, no memory arena at all, or ONNX Runtime's saved optimised models.
- `-BuildProperties 'ortVersion=1.31.1'` builds against another ONNX Runtime release.

The runner installs the debug build over the existing app (same project debug key, so notes and models stay), hands the photos to the app's private storage with `run-as` (MagicOS does not let the app read files adb writes into `Android/data`), runs `OcrBenchmarkTest`, copies the results back and writes `benchmark/results/<run>/report.md`.

It builds for the connected device's CPU (`-PpreviewAbi=arm64-v8a` on a phone, `x86_64` on the Android Studio emulator). An arm64 build on the x86_64 emulator runs through ARM translation: it is about 2.5× slower and can crash, so the report shows a warning when that happened.

To score an existing run again:

```powershell
python -I tools\ocr_bench\score.py --truth benchmark\pages --results benchmark\results
```

## Variants

| Variant | What runs | Used for |
|---|---|---|
| `app` | Today's pipeline: page orientation, PP-DocLayoutV3 layout (if installed), pix2text-mfd equation boxes, text, equations | Baseline speed, memory, accuracy |
| `v3` | The same page re-read with PP-DocLayoutV3's own inline/display formula boxes instead of pix2text-mfd's | Detector decision (plan.md Phase 0 item 5) |
| `nolayout` | Today's pipeline without the layout model | Cost and value of the layout model |

## Metrics

- **Text CER / WER**: edit distance of the prose (math and images removed) divided by the ground-truth length.
- **Formula distance**: token edit distance of each true equation to its best-matching recognised equation, 0 = exact, 1 = missed.
- **Reading order**: how far the order of matched paragraphs is from the true order (0 = perfect).
- **Time and memory**: from the app's `OcrTrace` (model loading vs model runs vs other work, peak native and Java heap). Native and Java heap are sampled every 100 ms during model runs and after each step; PSS is read only at the end of each stage, so its peak can be lower than the native heap peak.

The same trace is shown in the app under Settings → App details and tips → Last offline OCR run.

## Tests

```powershell
python -I -m unittest discover -s tools\ocr_bench -p "test_*.py"
```
