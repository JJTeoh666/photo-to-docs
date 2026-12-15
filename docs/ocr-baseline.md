# Offline OCR baseline

Tracked summary of [plan.md](../plan.md) Phase 0. Photos, ground truth and raw results stay in the git-ignored `benchmark/` folder; only the numbers below are kept here. How to run: [tools/ocr_bench/README.md](../tools/ocr_bench/README.md).

## Status

Measured on the Honor X9d on 13 Dec 2026 (below); Phase 1 results from 14 Dec 2026 are at the end. The tooling:

- `OcrTrace` times every stage (model loading vs model runs vs other work) and records peak native / Java heap memory; the last run is shown in Settings → App details and tips → Last offline OCR run.
- `OcrBenchmarkTest` (opt-in) runs the photos in the app's benchmark folder through the `app`, `v3` and `nolayout` variants.
- `tools/ocr_bench/score.py` computes text CER/WER, formula distance, reading order and the time breakdown.

## Emulator smoke run (tooling check, not the baseline)

13 Dec 2026, Android Studio Medium Phone API 36.1 (x86_64, 2 GB RAM) on the development laptop, app 1.7.0 + Phase 0 tooling, Mixed-page OCR + Formula OCR installed, no layout models (so `v3` was skipped). Two rendered fixture pages. Emulator timings only show proportions; they are not phone numbers. This run used the default arm64 build, so the native code ran through ARM translation (about 2.5× slower than an x86_64 build on the same emulator: 3.4–4.0 s vs 8.8–9.4 s for the simple page in the app).

| Page | Time | Equation share | Notes |
|---|---|---|---|
| Simple page (6 lines, 2 equations) | 7.9 s | 20% | Text and both equations exact (CER 0%, formula distance 0). Model loading 2.2 s (28%). |
| Dense page (11 lines, 20 equations) | 47.6 s | 92% | 21 equation reads (1 retry): encoder 10.2 s, decoder 33.1 s. The decoder took 1,018 steps but processed 36,845 token positions, about 36× what a KV cache would need (plan.md S1). |

Rerun with a native x86_64 build (same pages, `app` variant, `run-phone-benchmark.ps1`): median 7.7 s per page instead of 27.8 s, same accuracy, equation recognition 71% of the time. Translated run, over both pages: equation recognition was 83% of the time, the equation detector 5%, text recognition 4% and text detection 4%. Peak native heap 314 MB, Java heap 63 MB. Full report: `verification/phase0/emulator-smoke-report.md` (git-ignored).

**Emulator-only crash (root cause found, no app bug):** on the x86_64 emulator, tapping Text + formulas · offline with the app in front often aborted the app within about 4 seconds (`Scudo ERROR: corrupted chunk header … double free`, detected on `RenderThread` / `ReferenceQueueDaemon` while freeing text-layout or graphics memory). The unchanged v1.7.0 build (b1a4e4a) does the same. Cause: the default APK has only arm64 native code, so on the x86_64 emulator Android runs ONNX Runtime and the other native libraries through `libndk_translation` (`primaryCpuAbi=arm64-v8a`). Same session, same code, host GPU, app in front:

| Build | Runs | Crashed | Simple page |
|---|---|---|---|
| arm64 (translated) | 6 | 3 | 9.0–9.3 s |
| x86_64 (native) | 6 | 0 | 3.4–4.0 s |

Across all runs the translated build crashed 8 of 16 times in front (also with software GPU rendering) and never in the background or in the no-UI benchmark; the native x86_64 build never crashed. Phones run arm64 natively, so this does not apply to the Honor X9d; the user confirmed (13 Dec 2026) that offline OCR has never closed itself on the phone. Emulator testing now uses x86_64 builds (README Build section; `run-phone-benchmark.ps1` builds for the device's ABI, and the scorer warns when a run used translation). The bitmap recycling in `FormulaPagePreview` was checked and is not involved.

## Device

| Phone | SoC | RAM | Android | App | Layout models |
|---|---|---|---|---|---|
| Honor X9d (MTN-NX1) | Snapdragon 6 Gen 4 (SM6650), arm64 native | 12 GB | 17 | 1.7.0 + Phase 0 tooling, ONNX Runtime 1.23.2, 4 threads | installed |

## Baseline, 13 Dec 2026 (run 20261213-214515)

12 real pages taken by the user: 5 handwritten (whiteboard, paper, lined paper), 1 scanned handwritten worksheet, 4 photos of projected slides / screens with printed equations, 1 German worksheet on screen, 1 printed table with handwritten values. Ground truth was drafted by Claude from the photos and has not been checked by the user yet. Page distance is the whole page as one token stream (0 = perfect, 1 = nothing right).

| Variant | Median time per page | Mean | Page distance | Missed / expected equations | Model loading share | Peak native heap |
|---|---|---|---|---|---|---|
| `app` (today: layout + pix2text-mfd) | 17.1 s | 19.1 s (max 35.3 s) | 0.444 | 66 / 113 | 11% | 733 MB |
| `nolayout` (pix2text-mfd only) | 15.1 s | 20.8 s (one page 75 s) | 0.392 | 67 / 113 | 6% | 605 MB |
| `v3` (layout formula boxes, 10 pages) | 9.6 s + 4.0 s layout | — | 0.533 | 50 / 105 | 6% | 605 MB |

By page type (`app`): printed slides / screens 0.015–0.037 page distance on 3 of 4 pages (the fourth merged several lines into one equation box: 0.416); handwritten 0.24–0.89; the printed table 0.99 because tables are kept as images.

## Where the time goes (`app`, all 12 pages)

| Stage | Share of total | Mean per page |
|---|---|---|
| Equation recognition (`formula`) | 58.8% | 11.3 s |
| Page layout (`layout`, PP-DocLayoutV3) | 21.0% | 4.0 s |
| Text detection (`det`) | 6.3% | 1.2 s |
| Equation detection (`mfd`) | 6.1% | 1.2 s |
| Text recognition (`rec`) | 3.9% | 0.7 s |
| Everything else | 0.9% | 0.1 s |

The equation decoder ran 2,924 steps over 52 equation reads but processed 215,392 token positions, about 74× the work a KV cache needs (plan.md S1).

## Problems seen on real pages

- Whiteboard page: one equation box covered the whole page and the decoder repeated `\rho_{max}` for hundreds of tokens (35 s, page distance 0.89). There is no repetition guard.
- Projected slide: equation boxes merged several display lines into one `aligned` block that came out as garbage.
- Handwriting on thin paper: text showing through from the back is read as prose, including stray Chinese characters.
- Tables are kept as images, so their values are lost (plan.md Q4).
- Reading-order distance was 0 everywhere, but few pages had enough prose blocks to test it.

## Detector decision (Phase 0 item 5)

Comparison on the 10 pages where `v3` ran (the layout model found no layout on 2 whiteboard pages):

| Option | Page distance | Missed / expected equations | Detector time per page | Required download |
|---|---|---|---|---|
| (b) pix2text-mfd, no layout (`nolayout`) | 0.365 | 62 / 105 | 1.2 s | ≈ 136 MB with a ~60 MB formula model |
| today, pix2text-mfd + layout (`app`) | 0.428 | 61 / 105 | 1.2 s + 4.0 s | ≈ 273 MB with a ~60 MB formula model (331 MB today) |
| (a) PP-DocLayoutV3 formula boxes alone (`v3`) | 0.533 | 50 / 105 | 4.0 s | ≈ 165–230 MB |

Findings: V3's own boxes miss fewer equations overall (and did much better on the scanned worksheet, 0.157 vs 0.385), but they lost every equation on one handwritten page (page distance 1.0) and did worse on four others. The layout model costs 4 s and about 130 MB of native memory per page, and on this set it did not improve accuracy (0.428 with it, 0.365 without).

**Decision (13 Dec 2026, confirmed by the user): (b).** Keep pix2text-mfd (downloaded only from upstream, never mirrored). PP-DocLayoutV3 becomes optional and off by default; the small PP-LCNet orientation model (6.8 MB) stays in the default pack. Default offline pack: text det/rec 31.2 MB + pix2text-mfd 44.6 MB + orientation 6.8 MB + the Phase 2 formula model (about 60 MB) ≈ 143 MB. Re-test V3's equation boxes after Phase 2, because better equation recognition changes the comparison.

Caveats: 12 pages only; ground truth not yet user-checked; one `nolayout` page took 75 s (single run, variance not measured).

## Phase 1, 14 Dec 2026 (speed and memory, no model changes)

Same phone, same 12 pages, same ground truth. ONNX Runtime 1.32.0 (was 1.23.2), 4 threads. Raw runs: `benchmark/results/20261214-*` (git-ignored).

### What changed

| plan.md item | Change |
|---|---|
| 1.1 Session reuse | New `ai/OcrSessions.kt`: recently used sessions stay open within a budget of model-file bytes set by device RAM (256 MB from about 9 GB of RAM, 125 MB on a 6 GB phone, none below about 3.8 GB or on low-RAM devices). Least recently used sessions are closed first. The 130 MB layout model is never kept, and it closes all idle sessions before it opens, so the layout path never runs on top of warm models. Everything is closed after 3 minutes idle, when the app is hidden or memory is low (`onTrimMemory`, `onLowMemory`, `MemoryInfo.lowMemory`), before the local language model loads, and when OCR models are downloaded or removed. ONNX Runtime's memory arena is now off for the detectors and the text recogniser (one or a few large runs per page; a warm arena kept about 450 MB of text-detector activations) and on for the equation encoder/decoder (thousands of small runs). |
| 1.2 Recognition batches | A batch's padded width (lines × widest line) is capped at 3,200 px, one maximum-width line, so the `[batch, steps, 18,710]` output is at most about 30 MB instead of about 180 MB. ONNX Runtime writes that output into a reused direct buffer (pinned output) instead of `getFloatBuffer()` copying it to the Java heap. The step count is `(width + 3) / 8` (measured on the phone); the first batch of each page is still read the old way to confirm it, and a mismatch falls back to copying. CTC reads one time step at a time in bulk. |
| 1.3 Hash checks | Verified model files are remembered in `no_backup/verified-models.tsv` (path, size, modified time, SHA-256), so an app restart no longer re-hashes them. Download, removal and any session-load failure forget the file. |
| 1.4 Decode once, pixels, inversion | The orientation check decodes the page at 2,800 px and hands that bitmap to the page read, so an upright page is decoded once (a turned page is still saved and read again). The planar pixel conversion is one pass without per-pixel lambdas. Equation crops cut from a page are never inverted; only the standalone Formula → LaTeX photo keeps a dark-background check, now based on the median brightness of the whole crop instead of its border. |
| 1.5 Runtime | `onnxruntime-android` 1.32.0 (`-PortVersion=` tries others). XNNPACK and the saved optimised-model cache were tested and left off (below). |
| 1.6 Watchdog | `ai/OcrWatchdog.kt` replaces the fixed 180 s page limit: a page stops only when nothing finishes for 45 s (model run, text batch, equation or token), with a 10-minute backstop, 60 s per equation and 20 s per decoded token. After equation regions are found, a timeout keeps what was read as warnings in a reviewable draft; the view model also keeps a partly read page reviewable and acceptable instead of leaving it locked. |

`OcrTrace` also records the peak native heap per stage (`stagePeakNativeBytes` in the JSON) and counts reused sessions, pinned batches and saved decodes.

### Results

Accuracy is unchanged. In every Phase 1 run, every page's recognised text was identical to the 13 Dec baseline (`app` and `nolayout`, 12 of 12 pages each). The only differences were the random IDs of figure attachments. So nothing changed for the 1.2, 1.4 or 1.5 items either, and there are no changed lines to review.

**The phone was 25–40% slower today than on 13 Dec**, at 36–40 °C. The equation decoder did exactly the same work (4,229 steps), yet every pure model run took longer, including text and equation detection, whose code did not change. So the effect of each change is measured against a control run in the same sitting: the same build with session reuse off (`-Extra 'ocrSessionBudgetMb=0'`). Two such controls differed by 6% from each other, which is the noise level.

Same-sitting comparison, `nolayout` only (each page read once, cold first page):

| Run | Runtime | Mean per page | Pages 2–12 | Model loading per page | Peak native heap |
|---|---|---|---|---|---|
| Control (reuse off, arena on everywhere = before Phase 1) | 1.23.2 | 28.1 s | 26.6 s | 878 ms | 605 MB |
| Reuse, arena on everywhere | 1.23.2 | 24.7 s | 23.2 s | 77 ms | 1,120 MB |
| Reuse, arena off everywhere | 1.23.2 | 27.3 s | 24.9 s | 75 ms | 489 MB |
| Control again | 1.23.2 | 26.5 s | 24.0 s | 888 ms | 605 MB |
| Reuse, arena only for equations (**shipped settings**) | 1.23.2 | 25.3 s | 24.5 s | 71 ms | 615 MB |
| Control with the shipped arena settings | 1.23.2 | 25.9 s | 25.1 s | 1,036 ms | 310 MB |
| Shipped settings | **1.32.0** | 23.9 s | 22.8 s | 83 ms | 577 MB |
| + saved optimised models, first run (writes them) | 1.32.0 | 23.8 s | 22.8 s | 115 ms | 717 MB |
| + saved optimised models, second run (reads them) | 1.32.0 | 23.7 s | 22.7 s | 49 ms | 615 MB |
| + XNNPACK | 1.32.0 | crashed on page 1 | | | |

Final run with the shipped settings and both variants (run 20261214-014149), next to the 13 Dec baseline:

| Variant | Median per page | Page distance | Missed / expected equations | Peak native heap | Peak Java heap | First-page hash check |
|---|---|---|---|---|---|---|
| `app` (layout installed) | 19.3 s (baseline 17.1 s) | 0.444 (same) | 66 / 113 (same) | **595 MB** (baseline 733 MB) | 89 MB (same) | 13 ms (baseline 504 ms) |
| `nolayout` | 17.2 s (baseline 15.1 s) | 0.392 (same) | 67 / 113 (same) | **563 MB** (baseline 605 MB) | 96 MB (same) | — |

The final run's times are not comparable with 13 Dec (see above): the phone was at 40 °C and its slowest of the day.

### Findings

- **Session reuse removes about 0.9 s of model loading from every page after the first** on the default (no-layout) path, from 878–1,036 ms to 49–83 ms per page, at about 300 MB more native memory (warm weights plus the equation arenas). The layout path deliberately gives that up to keep its peak below baseline.
- **ONNX Runtime 1.32.0** read every page identically and was about 6% faster overall (equation decoding 200 s vs 216 s over the set). That is at the edge of run-to-run noise, but it was consistently faster and caused no problems, so it is kept.
- **Memory arena:** a warm session's arena keeps its largest activations. Turning it off for the detectors and the recogniser halves the peak without reuse (310 MB vs 605 MB). With reuse, the peak stays at or below baseline.
- **XNNPACK** crashed ONNX Runtime 1.32.0 on the phone (`SIGSEGV`, "possible buffer overflow" inside `libonnxruntime.so`, first page). It was therefore not just the emulator's ARM translation, and it stays off.
- **Saved optimised models** (ONNX Runtime offline mode) cut first-page model loading from about 990 ms to 590 ms, once per app start. They cost 193 MB of extra storage and slow the very first load. Loading is about 4% of the first page, so this is off; leftover copies are deleted when the app starts.
- **Recogniser output:** every pinned batch matched after the step formula was corrected, and `rec.copy` now runs only on the first batch of each page. This photo set has no very wide lines: the largest recogniser output was 19 MB, and no batch reached the 3,200 px cap. So the 180 MB spike the cap and the pinned output remove was not exercised here; unit tests cover it.

### Exit criteria (plan.md Phase 1)

| Criterion | Result |
|---|---|
| Second and later pages ≥ 2× faster | **Not met.** Phase 1 removes model loading (about 0.9 s, 4% of a page) and the first-page re-hash (0.5 s). The equation decoder (57–59% of the time) and the layout model (21–23%) are untouched. Phase 2 (decoder with a KV cache) and Phase 3 (layout off by default) are where the large gains are. |
| First page no slower | Met within noise. Its 0.5 s hash check is gone after the first app start. |
| Peak memory ≤ baseline | Met: native 595 MB vs 733 MB (`app`) and 563 MB vs 605 MB (`nolayout`); Java heap unchanged. PSS is only sampled at stage ends, so it is not compared. |
| Identical output for 1.1, 1.3, 1.6; no accuracy loss for 1.2, 1.4, 1.5 | Met: identical text on every page in every run. |

## Speed Steps A–C and the Phase 2 model trial, 14 Dec 2026 (evening)

Same phone, pages and ground truth. One debug build with switches, ONNX Runtime 1.32.0, 4 threads. The phone ran on battery, untouched, with a blank keep-screen-on page in front (debug builds only, otherwise MagicOS suspends the run). Every run started once the battery had cooled to 33 °C (35 °C for two runs); the warmest reached 39 °C. Raw runs: `benchmark/results/20261214-19*` to `-21*` (git-ignored). A control with Phase 1 behaviour ran first and again last: the two agree within 1% (mean 17.2 s and 17.3 s per page without layout), so the sitting was stable.

### What changed

| Step | Change | Kept? |
|---|---|---|
| A1 | The equation decoder stops when its last tokens repeat (an n-gram of 1–12 tokens repeated at least 4 times and over at least 24 tokens) and the equation is flagged for review. | Yes |
| A2 | No 2.5× wider retry after a stopped repetition, a reading past 200 tokens, or a box over 25% of the page. | Yes |
| A3 | Keep warm sessions that fit the budget next to the layout model instead of closing them all. | **No** (see below). The layout model still closes every warm session first. |
| A4 | Parsed vocabularies cached by path, size and modified time. | Yes (the parse was already about 30 ms) |
| A5 | ONNX Runtime thread count and `allow_spinning` benchmarked. | 4 threads, spinning on (unchanged) |
| A6 | `OcrTrace` samples memory once per equation and stage instead of on every decoder step. | Yes |
| B | PP-FormulaNet_plus-S (Apache-2.0) behind a `FormulaBackend` interface, sideloaded only. | **No**: built and measured, not shipped (below). pix2text-mfr stays. |
| C1 | CTC decoding: one finiteness check per time step, and recognition batches decoded in parallel. | Yes |
| C2 | Text-detection long edge 1,280 or 1,024 px instead of 1,536 px. | **No**, still 1,536 px (below). |
| C3 | Equation-detector input written straight into the letterboxed tensor. | Yes, but it saved nothing: the time is in the anti-aliased downscale. |

### Result: shipped settings against the same-sitting control

| | Control (Phase 1 behaviour) | Steps A + C (shipped) |
|---|---|---|
| `nolayout` mean / median per page | 17.2 s / 11.8 s | **12.2 s / 8.8 s** (1.41× / 1.33×) |
| `app` (layout) mean / median per page | 16.1 s / 13.8 s | **14.2 s / 11.7 s** (1.13× / 1.18×) |
| Equation stage, `nolayout`, 12 pages | 173.2 s (decode 149.1 s) | 116.9 s (decode 93.5 s) |
| Text recogniser CTC, `nolayout` | 3.3 s | 0.2 s |
| Peak native heap `app` / `nolayout` | 600 / 541 MB | 601 / 541 MB |
| Page distance `app` / `nolayout` | 0.444 / 0.392 | **0.418 / 0.366** |
| Formula distance (pooled), missed equations | 0.683, 67 / 113 | 0.683, 67 / 113 |

- Most of the gain is the repetition guard on two pages: on IMG_211304 an equation that repeated itself for 22 s now stops after 3 s, and on IMG_211615 a runaway equation and its wider retry took 70 s and now take 33 s. Those pages also read better: the repeated junk is gone, which is why page distance improves. Other pages are within noise.
- The layout path gains less because the layout model (about 3.7 s a page) and its model loading (about 1.5 s a page) are unchanged.

### A3: warm sessions next to the layout model (rejected)

Keeping the equation sessions warm alongside the layout model cut model loading from 18.3 s to 13.1 s over the 12 pages (0.4 s a page), but the layout model then ran on top of them: peak native heap **807 MB** instead of 600 MB. That breaks the memory limit (595 MB), so the layout model again closes every warm session first, on every phone.

### A5: threads and spinning (`nolayout`, pix2text-mfr)

| Setting | Mean per page | Battery start / max |
|---|---|---|
| 4 threads, spinning on (default) | **12.4 s** | 35 / 36 °C |
| 4 threads, spinning off | 13.5 s | 33 / 35 °C |
| 3 threads | 14.4 s | 33 / 35 °C |
| 2 threads | 19.4 s | 33 / 35 °C |

Every setting warmed the phone by about 2 °C over a run, so none ran cooler in practice; the fastest stays.

### C2: text-detection size (`nolayout`)

| Long edge | Mean per page | Detection, 12 pages | Peak native | Page distance | Text CER (pooled) | Screenshot page distance |
|---|---|---|---|---|---|---|
| 1,536 px (kept) | 12.4 s | 12.4 s | 585 MB | 0.366 | 0.665 | 0.380 |
| 1,280 px | 12.0 s | 8.8 s | 483 MB | 0.362 | 0.672 | 0.395 |
| 1,024 px | 11.6 s | 5.6 s | 419 MB | 0.360 | 0.650 | 0.431 |

1,024 px is 6% faster and uses 166 MB less memory, with the same overall accuracy, but the page with the smallest writing (the handwritten screenshot) gets worse, and the set has no small printed text to settle it. It stays at 1,536 px until the benchmark has small-print pages.

### Phase 2 trial: PP-FormulaNet_plus-S (not adopted)

The exported model was sideloaded to the phone for these runs and removed afterwards. Variants, `nolayout`, against the same-sitting control:

| Formula model | Download | Mean per page | Equation stage (encode + decode) | Formula distance (pooled) | Missed | Page distance | Peak native |
|---|---|---|---|---|---|---|---|
| pix2text-mfr (control) | 117.7 MB | 17.2 s | 173.2 s (23.3 + 149.1) | **0.683** | 67 | **0.392** | 541 MB |
| PP-FormulaNet `w8` | 61.1 MB | **4.8 s** | 28.5 s (14.2 + 12.4) | 0.719 | 67 | 0.417 | 562 MB |
| PP-FormulaNet 4-bit vocabulary | 44.7 MB | 5.3 s | 35.0 s (15.1 + 17.8) | 0.731 | 70 | 0.459 | 555 MB |
| PP-FormulaNet `int8mm` | 101.5 MB | 4.8 s | 27.9 s (13.1 + 12.8) | 0.724 | 67 | 0.451 | 635 MB |

By subset (`w8` against the control):

| Subset | Equations | Formula distance | Equation stage |
|---|---|---|---|
| Printed (3 pages) | 13 | 0.540 → 0.585 | 76.7 s → 6.2 s |
| Handwritten (8 pages) | 100 | 0.701 → 0.737 | 96.1 s → 21.8 s |

- **It reads worse.** On handwriting it often produces nonsense (for example `\fracfrac` or `\theta((x x x x d d))` on IMG_211828, where pix2text-mfr is close). PaddlePaddle's own inference engine gives the same output on those crops as the ONNX export, so the export is not the cause. On printed pages it reads the maths correctly but wraps boxed answers in `\boxed{…}` or `\left[…\right]`; removing those wrappers changes the pooled distance only from 0.719 to 0.716.
- **Its confidence does not flag the bad readings** (0.89–0.95 on the IMG_211828 nonsense). Falling back to pix2text-mfr below a confidence threshold only matches the control's accuracy when 49 of 69 equations fall back (laptop simulation), which gives up most of the speed.
- **Speed:** 6.1× on the equation stage overall, but most of that is the two runaway pages. On the dense pages it is 2.2× (39 equations), 3.5× and 3.7× (18 equations each), so the "≥ 5× on dense pages" exit criterion is not met either.
- The 4-bit vocabulary layers were slower on the phone (MatMulNBits) and less accurate; `int8mm` is no faster than `w8` and larger.

Exit criteria (plan.md Phase 2): ≥ 5× on dense pages **not met** (2.2–3.7×); accuracy ≥ baseline **not met** on printed or handwritten; download ≤ 60 MB **just missed** (61.1 MB; the 4-bit variant is 44.7 MB). The backend and export scripts stay in the code for a later model, with pinned sizes of 0 so no user receives it.

## Phase 2 done: pix2text-mfr with a KV-cache decoder, 14 Dec 2026 (night)

PP-FormulaNet read equations worse, so the equation stage was instead sped up by giving **the same pix2text-mfr model** a key/value cache. Its published decoder has none: every new token re-reads the whole sequence. No PyTorch weights are published, so [p2t_kv.py](../tools/ocr_bench/formula_export/p2t_kv.py) reads the weights out of the published `decoder_model.onnx` and writes the same decoder as two graphs:
- `p2t-cross.onnx` (4.7 MB): cross-attention keys and values, once per equation.
- `p2t-step.onnx` (25.1 MB): one token at a time with the cache.

The encoder and the vocabulary are unchanged. On the laptop, greedy decoding gave **identical tokens on 69 of 69 crops** (largest logit difference 7.6e-5) and was 8× faster.

### Variants on the phone (same sitting, Steps A + C on, 12 pages)

Raw runs: `benchmark/results/20261214-225032` (K0), `-230338` (K1), `-231324` (K2), `-232308` (K3).

| Run | Formula files | Mean / median per page, `nolayout` | Mean per page, `app` | Equation stage, `nolayout` (encode + decode) | Page distance `app` / `nolayout` | Formula distance | Missed | Peak native `app` / `nolayout` | Download |
|---|---|---|---|---|---|---|---|---|---|
| K0 control | pix2text-mfr, original decoder | 12.2 s / 8.8 s | 14.3 s | 117.0 s (22.6 + 93.4) | 0.418 / 0.366 | 0.683 | 67 / 113 | 600 / 568 MB | 117.7 MB |
| **K1 (shipped)** | **cached decoder, float32** | **5.5 s / 4.5 s** | **9.3 s** | **37.8 s (22.8 + 12.8)** | **0.418 / 0.366** | **0.683** | **67 / 113** | 600 / 547 MB | **117.4 MB** (29.9 MB new) |
| K2 | cached decoder, int8 | 5.3 s / 4.5 s | 9.1 s | 34.2 s (23.1 + 9.9) | 0.428 / 0.372 | 0.681 | 67 / 113 | 602 / 526 MB | 96.6 MB |
| K3 | int8 decoder and int8 encoder | 4.3 s / 3.8 s | 8.1 s | 23.0 s (11.9 + 10.0) | 0.429 / 0.381 | 0.678 | 66 / 113 | 601 / 464 MB | 33 MB |

- **K1 reads exactly like K0.** The page distance, formula distance, missed equations and decoder steps (3,407) are all the same. Equation decoding is 7.3× faster, the equation stage 3.1× and pages without layout 2.2× (17.2 s → 5.5 s against the Phase 1 control earlier the same day). Peak memory does not grow.
- **int8 is faster and smaller but changes results.** K2 and K3 read some equations differently. Their formula distance is slightly better, but page distance is worse on a few pages: IMG_211615 0.579 → 0.675 with K2, and IMG_212328 0.727 → 0.807 with K3. They were not adopted. K3's int8 encoder (11.9 s instead of 22.8 s) is the next speed-up to revisit, gated on accuracy.
- The encoder is now the largest part of the equation stage (about 60%). The layout model is still about 3.7 s per `app` page.

### Exit criteria (plan.md Phase 2)

| Criterion | Result |
|---|---|
| Equation stage ≥ 5× faster on dense pages | **Partly.** Decoding is 7.3× faster. The whole equation stage, including the unchanged encoder, is 3.1× faster. |
| Accuracy ≥ baseline (printed and handwritten) | **Met: identical output.** |
| Download ≤ 60 MB int8 | **Not met as written.** The total download is 117.4 MB, slightly smaller than before. Existing installs download only 29.9 MB. int8 (33 MB) is available but changes results. |

### End-to-end check through the real download (15 Dec 2026, 00:00)

1. The files were published to [jjteoh01/pix2text-mfr-kv](https://huggingface.co/jjteoh01/pix2text-mfr-kv) at commit `f6614b5735d55977cfe2388a2380193cf8565ff1`, and the app pins that commit, each file's size and its SHA-256.
2. On the phone, which already had the original Formula OCR files, Settings offered the update. **Get update** downloaded 29.9 MB from Hugging Face, and the files' SHA-256 on the phone matched the pinned values.
3. A benchmark run with no backend override and nothing sideloaded (F1, `20261214-235512`) used the cached decoder by itself (`formula backend: pix2text-mfr-kv` in every trace).
4. A closing control on the original decoder (F2, `20261215-000800`) agreed with the opening control K0 within 1%.

| Run | Mean / median per page, `nolayout` | Mean per page, `app` | Equation stage, `nolayout` | Page distance `app` / `nolayout` | Formula distance | Peak native `app` / `nolayout` | Battery start / max |
|---|---|---|---|---|---|---|---|
| K0 control (original decoder) | 12.2 s / 8.8 s | 14.3 s | 117.0 s | 0.418 / 0.366 | 0.683 | 600 / 568 MB | 33 / 37 °C |
| F1 downloaded K1 (default backend) | **5.5 s / 4.6 s** | **9.5 s** | **37.9 s** | 0.418 / 0.366 | 0.683 | 600 / 574 MB | 32 / 34 °C |
| F2 closing control | 12.3 s / 8.7 s | 14.4 s | 117.6 s | 0.418 / 0.366 | 0.683 | 600 / 541 MB | 34 / 37 °C |

Peak native heap without layout varies between 541 and 574 MB across these runs, whichever decoder is used. That is run-to-run spread, not a change from the decoder. With layout it stays at 600 MB.

## Phase 3a: one Offline OCR pack (15 Dec 2026)

No model changed. The default pack is 199,962,689 bytes (200.0 MB): text det/rec and dictionary 31.2 MB, pix2text-mfd 44.6 MB, PP-LCNet orientation 6.8 MB, pix2text-mfr encoder and vocabulary 87.5 MB, KV decoder 29.9 MB. Page layout (PP-DocLayoutV3) is a separate 130.5 MB download, off by default. On the Honor X9d the same page took 9.3 s with the original decoder (fallback on upgraded installs) and 7.0 s with the KV decoder. Details: plan.md Phase 3 status.

## Phase 3b: background OCR service and persisted queue (15 Dec 2026)

No model changed; OCR now runs in a foreground `OcrService` backed by a persisted per-page queue (`files/ocr-queue/`) and WorkManager `OcrResumeWorker` safety net, with insert-only proposal rebasing so notes remain editable during OCR.

- **Honor X9d (MagicOS) checks:**
  - Foreground service fell back cleanly from `mediaProcessing` (refused by policy) to `specialUse` (`0x40000000`).
  - Background reading with screen on completed all 10 pages, posted the `"ready to review"` notification (`4201`), opened the note on tap, and cleared `4201` on direct foreground open.
  - Screen locked on battery: MagicOS freezes the process (`cgroup.freeze=1`) and drops the wake lock after ~5 s under default "Manage automatically" Launch settings (even with FGS and battery-optimisation whitelist); switching Launch to manual ("Run in background" on) allows screen-off reading to continue. Added a one-time non-blocking Honor/Huawei banner and Settings → Offline OCR button opening App info (`InstalledAppDetails`) without adding a tap to first use; verified on Honor X9d.
  - Concurrent editing (typing during OCR + accepting 7 pages) kept user text without errors; notification Cancel dropped 2 queued pages while preserving 8 ready drafts.
  - Kill mid-queue (`kill -9` at 2/10 pages) preserved both `READY` drafts and 8 `QUEUED` jobs; relaunch resumed `OcrService` from page 3 without re-reading pages 1–2 and finished all 10/10 with zero crashes.
  - Kill during pack download (`kill -9` with a page `WAITING`) preserved downloaded files and the `WAITING` job; relaunch completed the remaining files and automatically transitioned `WAITING → QUEUED → READY` into `Review transcription` with zero crashes.
  - First use with no pack and `POST_NOTIFICATIONS` revoked remained **4 taps** (`Scan → Next → OK → Accept`, 22.5 s from `OK` to review on Wi-Fi), asking for notifications only *after* `Accept`.
- **Checks:** 246 JVM unit tests pass, `lintDebug` reports 0 errors, emulator (`Medium_Phone_API_36.1`) checks pass. Details: plan.md Phase 3 status.
