# Offline OCR overhaul plan

Date: 13 December 2026 (revised after codebase & platform audit, then corrected after review) · Scope: the **Text + formulas · offline** pipeline (`MixedOcr`, `FormulaOcr`, model downloads, review screen) · Target phone: Honor X9d (Snapdragon 6 Gen 4: 1×A720 2.3 GHz + 3×A720 2.2 GHz + 4×A520, Adreno 810, 8–12 GB RAM, MagicOS)

This is a plan only. No app code was changed while writing or revising it.

---

## 1. Summary

Offline OCR works, but it does not yet behave like a finished product:

- **It is slow and memory-heavy** mainly for four reasons. The equation recogniser re-reads the whole LaTeX it has written so far for every new token, so its cost grows with the square of the equation length. Every page reloads 194–331 MB of model weights from storage (deliberately closing each session before opening the next to cap peak RAM). The text recogniser batches up to 6 lines regardless of width—allocating up to ~180 MB of `[N, T, 18,710]` softmax floats inside ONNX Runtime per batch, then copying all of it again onto the Java heap (`OnnxTensor.getFloatBuffer()` returns a heap copy) before scanning it one float at a time in Kotlin. All stages run one after another on one page at a time.
- **It needs too many manual steps.** The user makes two required downloads in Settings (193.5 MB) plus an optional third for page layout (137.3 MB; 331 MB total) across three separate cards, picks a per-page button from six, waits in the foreground under a global `busy` lock, and—whenever equations fail or boxes move—resolves them and presses "Update recognition" before Accept is allowed.
- **Reliability and licensing gaps:** the work runs in `viewModelScope` with no background queue or foreground service, so leaving the app can kill it. A hard 180 s page limit fails dense pages (and currently leaves `mixedRegionsDirty = true`, locking review on partial results). Downloads cannot resume because `.part` is deleted in `finally`. Finally, the current equation detector (`pix2text-mfd`) carries conflicting MIT model-card / **AGPL-3.0 Ultralytics** ONNX metadata (`THIRD_PARTY_NOTICES.md`), which blocks redistributing or mirroring its weights until resolved or replaced.

The plan has eight phases (0–7). **Measure first (Phase 0, starting with a lean 10–15 photo set), and decide the equation detector right after it.** Then take the quick speed and memory wins that do not change any model (Phase 1). **Replace the equation recogniser with a small model that uses a KV cache (Phase 2).** This is the biggest speed gain. Next comes one-tap setup, updater-safe model hosting, and a background OCR queue in the app's own foreground service (Phase 3), followed by a confidence-driven review screen that never blocks Accept (Phase 4). Whether Apache-2.0 `PP-DocLayoutV3` can replace `pix2text-mfd` is decided at the end of Phase 0, because the download pack, its size target and the hosting plan depend on it. Further accuracy work (Phase 5) and hardware-acceleration experiments (Phase 6) are gated by the benchmark.

Target experience: **Scan → OCR runs by itself in the background → "2 things to check" → Accept.** That is about 4 taps instead of about 10–14.

---

## 2. How it works today

```
Settings: download Formula OCR (117.7 MB) + Mixed-page OCR (75.8 MB) [+ optional Page layout (137.3 MB)]
                                         │
Photos tab ─ per page ─ "Text + formulas · offline"  (AppViewModel.transcribeMixed)
   │  ai.unloadEngine()
   ├─ [layout installed] PP-LCNet orientation: new session, re-decode photo at 1024 px; if turn != 0, rotate + save file
   └─ MixedOcr.operate()  (Dispatchers.IO, one Mutex, 180 s page / 45 s stage limits)
        1. verify SHA-256 of every model (cached per process only)
        2. decode photo at 2800 px → composite / dark-paper invert / even out lighting (Kotlin)
        3. [layout] PP-DocLayoutV3 (130.5 MB) at 800×800       – new session, then closed
        4. pix2text-mfd equation detector (44.6 MB, AGPL/Ultralytics metadata) at 768×768 – new session, then closed → overlap resolution
        5. mask equations with paper colour → PP-OCRv6-small det (9.9 MB) ≤1536 px – new session, then closed → DB post-process
        6. PP-OCRv6-small rec (21.2 MB), batches of up to 6 lines × 48 px (no width cap) – new session, then closed → greedy CTC over 18,710 classes in Kotlin
        7. pix2text-mfr encoder (87.5 MB) + decoder (30.1 MB) – new sessions, then closed
             per equation: encoder once, then decoder re-run on the WHOLE prefix for every token (no KV cache)
             LaTeX structure check → retry once with a 2.5× wider crop
        8. merge by geometry / layout order → Markdown
Review dialog (MixedOcrReview): 2 RangeSliders per box, "Update recognition" after box edits, resolve any failed equations, optional LLM tidy, Accept → appended to note (rejected if note.revision changed)
```

Key files: [MixedOcr.kt](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt), [FormulaOcr.kt](app/src/main/java/com/jjteo/phototodocs/ai/FormulaOcr.kt), [FormulaTokens.kt](app/src/main/java/com/jjteo/phototodocs/ai/FormulaTokens.kt), [MixedOcrGeometry.kt](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrGeometry.kt), [MixedOcrDraft.kt](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrDraft.kt), [MixedOcrModels.kt](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrModels.kt), [ModelCatalog.kt](app/src/main/java/com/jjteo/phototodocs/ai/ModelCatalog.kt), [AppViewModel.kt](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt), [NoteDocument.kt](app/src/main/java/com/jjteo/phototodocs/data/NoteDocument.kt), [MixedOcrReview.kt](app/src/main/java/com/jjteo/phototodocs/ui/MixedOcrReview.kt), [MixedOcrCard.kt](app/src/main/java/com/jjteo/phototodocs/ui/MixedOcrCard.kt), [PhotoToDocsApp.kt](app/src/main/java/com/jjteo/phototodocs/ui/PhotoToDocsApp.kt), [DocumentPreview.kt](app/src/main/java/com/jjteo/phototodocs/documents/DocumentPreview.kt), [GitHubUpdates.kt](app/src/main/java/com/jjteo/phototodocs/updates/GitHubUpdates.kt), [package.ps1](package.ps1), [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Already fixed in earlier work (do not redo): paper-coloured equation masking, padded equation crops, `minAreaRect` slanted lines, centre-based dark-page check (for `MixedOcr`), uneven-lighting correction, per-process hash cache, equation overlap resolution, triangle-filter downscaling before the equation detector, layout + orientation models, LaTeX structure retry, uncertain-line highlighting.

---

## 3. Problems found in the code

### 3.1 Speed

| # | Problem | Where | Effect |
|---|---------|-------|--------|
| S1 | **Equation decoder has no KV cache.** Each new token re-runs the decoder over `START + all tokens so far`. | [FormulaOcr.kt#L259-L263](app/src/main/java/com/jjteo/phototodocs/ai/FormulaOcr.kt#L259-L263) | For a 60-token equation the decoder processes 1+2+…+60 = 1,830 token positions instead of 60 (≈30× the work), attending over the full encoder output each time. A dense page with 20+ equations spends most of its time here. |
| S2 | pix2text-mfr publishes **ONNX only** (no PyTorch/safetensors), and its own card loads it with `use_cache=False`, so a KV-cache version cannot be re-exported from the published files. | upstream | S1 cannot be fixed by "just exporting with past"; it needs a different model (Phase 2). |
| S3 | **Every page creates 5–7 new ONNX Runtime sessions** with full graph optimisation and closes each before opening the next. About 194–331 MB is read and optimised again for each page. | [MixedOcr.kt#L149](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L149), [#L219](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L219), [#L282-L284](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L282-L284), [#L345](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L345), [#L395](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L395), [#L418](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L418), [FormulaOcr.kt#L206-L208](app/src/main/java/com/jjteo/phototodocs/ai/FormulaOcr.kt#L206-L208) | Seconds of fixed overhead per page, repeated for every page. Note: closing sessions early was intentional to bound peak RAM, so session reuse must be memory-bounded or stage-batched rather than keeping all 7 sessions open at once. |
| S4 | **Uncapped wide-line batching + per-float Kotlin CTC scan.** `mixedRecognitionBatches` packs up to 6 lines regardless of width, so 6 wide lines (3,200 px → T = 400) cause ORT's final `MatMul` + `Softmax` to allocate ~180 MB (up to ~360 MB native RAM) of `[batch, T, 18,710]` floats, then `result[0].floatBuffer` copies the whole tensor into a **Java-heap** `FloatBuffer` (`FloatBuffer.allocate`; the app has no `largeHeap`), and `mixedCtc` reads that copy one float at a time via `FloatBuffer.get(index)`. | [MixedOcrGeometry.kt#L186-L195](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrGeometry.kt#L186-L195), [MixedOcr.kt#L311-L320](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L311-L320), [#L596-L610](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L596-L610) | Native **and** Java-heap spikes on wide lines (a single ~180 MB heap allocation can throw `OutOfMemoryError`) plus per-element traversal overhead. Width-capping batches shrinks both. The heap copy disappears entirely if ORT writes into a pre-allocated direct buffer (pinned outputs, read via `getBufferRef()`) or if `ArgMax`+`ReduceMax` are added to the graph; neither removes ORT's internal `MatMul`+`Softmax` tensor, which only width-capping reduces. |
| S5 | The formula encoder runs **one equation at a time**, and a failed structure check **re-runs the whole equation** at 2.5× padding. | [MixedOcr.kt#L151-L171](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L151-L171) | Linear in equation count and doubled on retries. Encoder time is minor next to S1's quadratic decoder, so do not invest in batching `pix2text-mfr` right before replacing it in Phase 2. |
| S6 | Full-resolution preprocessing (2800 px, ~5–8 Mpx) runs in Kotlin (`composite`, `evenOutLighting`), and `mixedPixels` builds a `FloatArray` with a per-pixel lambda doing integer `/` and `%` 3× per pixel. | [MixedOcr.kt#L80-L82](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L80-L82), [#L558-L567](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L558-L567), [MixedOcrGeometry.kt#L244-L285](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrGeometry.kt#L244-L285) | Measure in Phase 0. Note: `PagePixels` itself has no per-pixel lambdas, and `evenOutLighting` already returns early without modifying pixels when lighting spread is low (`< 28`). |
| S7 | When layout is installed, orientation decodes the photo a **second time** at 1024 px and creates a new session on every page; when `turn != 0`, it also re-decodes, rotates, and saves a new JPEG before `MixedOcr.operate` decodes it again. | [MixedOcr.kt#L376](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L376), [AppViewModel.kt#L548-L562](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L548-L562) | Extra decode + session load on every page (and extra encode/write on rotated pages). Note: saving the rotated working file when `turn != 0` is still required so saved `draft.sourcePath` matches `OcrRect` coordinates in Review and `DiagramFiles`. |
| S8 | The first OCR after each app start hashes **194–331 MB** of models again. The cache lives only in memory. | [ModelCatalog.kt#L58-L70](app/src/main/java/com/jjteo/phototodocs/ai/ModelCatalog.kt#L58-L70) | Seconds of start-up delay on the first page. |
| S9 | **CPU only, fp32 only**, on ONNX Runtime 1.23.2. XNNPACK was dropped after an emulator crash and has not been retried on a phone or a newer runtime. That crash may be an artifact: arm64-only builds run through ARM translation on the x86_64 emulator, which also caused the emulator-only OCR crash found in Phase 0 (see docs/ocr-baseline.md). Retest with an x86_64 build or on the phone. | [ModelCatalog.kt#L76-L86](app/src/main/java/com/jjteo/phototodocs/ai/ModelCatalog.kt#L76-L86), [app/build.gradle.kts](app/build.gradle.kts) | Newer ONNX Runtime releases (1.24.1 through 1.32.0 on Maven Central) add Arm64 KleidiAI and depthwise-conv kernels not yet used. |
| S10 | Two heavy detectors: PP-DocLayoutV3 (130.5 MB, Apache-2.0) **and** `pix2text-mfd` (44.6 MB, MIT card / **AGPL-3.0 Ultralytics** ONNX metadata). V3's 25-class label set already includes `inline_formula` and `display_formula` ([MixedOcrGeometry.kt#L337-L339](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrGeometry.kt#L337-L339)). | MixedOcr.kt, [THIRD_PARTY_NOTICES.md#L34](THIRD_PARTY_NOTICES.md#L34) | Equations may be detected twice, and keeping `pix2text-mfd` blocks clean mirroring/redistribution. Testing whether V3 alone can replace `pix2text-mfd` solves both speed and licensing. |

### 3.2 Manual steps

| # | Step today | Where |
|---|-----------|-------|
| M1 | Open Settings and make **two required downloads** (Formula 117.7 MB + Mixed-page 75.8 MB = 193.5 MB) plus an **optional third** (Layout 137.3 MB; 331 MB total), across three separate cards. The Transcribe button just sends you to Settings when required models are missing. | [MixedOcrCard.kt](app/src/main/java/com/jjteo/phototodocs/ui/MixedOcrCard.kt), [PhotoToDocsApp.kt#L520](app/src/main/java/com/jjteo/phototodocs/ui/PhotoToDocsApp.kt#L520) |
| M2 | Choose among **six transcription buttons** per page (Text + formulas · offline, AI text + math, Basic text, Formula → LaTeX, Find diagrams, Select diagram). | [PhotoToDocsApp.kt#L519-L528](app/src/main/java/com/jjteo/phototodocs/ui/PhotoToDocsApp.kt#L519-L528) |
| M3 | Offline OCR runs **one page at a time**. "All pages" exists only for AI and Basic. Nothing starts after Scan. | [PhotoToDocsApp.kt#L497-L500](app/src/main/java/com/jjteo/phototodocs/ui/PhotoToDocsApp.kt#L497-L500) |
| M4 | You must **stay in the app and wait**. A single global `busy` flag blocks every other action, AND `acceptMixedDraft` / `EditProposal.applyTo` **rejects the draft if `note.revision` changed** while OCR was running—so letting users edit concurrently requires redesigning acceptance too. | [AppViewModel.kt#L662-L664](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L662-L664), [#L974-L991](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L974-L991), [NoteDocument.kt#L35](app/src/main/java/com/jjteo/phototodocs/data/NoteDocument.kt#L35) |
| M5 | **Accept is blocked** whenever any equation fails/remains unresolved, or after any box edit until you press "Update recognition" (`mixedRegionsDirty`). Also, a mid-page timeout leaves `mixedRegionsDirty = true`, locking review even though the error message asks the user to review completed regions. | [AppViewModel.kt#L542](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L542), [#L568](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L568), [#L656-L666](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L656-L666), MixedOcrReview.kt |
| M6 | Boxes are adjusted with **two `RangeSlider`s** (four thumbs). Uncertain lines are only listed as chips, and you fix them by editing the whole text field. | [MixedOcrReview.kt#L113-L125](app/src/main/java/com/jjteo/phototodocs/ui/MixedOcrReview.kt#L113-L125) |
| M7 | Joining lines and building lists needs a **1.3–3.2 GB local LLM** download ("Tidy"). | [AppViewModel.kt#L620-L641](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L620-L641) |
| M8 | Results are always **appended to the end** of the note, page by page. | [AppViewModel.kt#L673-L677](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L673-L677) |

### 3.3 Reliability, platform and distribution

| # | Problem | Where |
|---|---------|-------|
| R1 | OCR runs in `viewModelScope` with **no WorkManager or foreground service**, so leaving the app can kill it. The draft exists only in memory. The app currently has no `work-runtime-ktx` dependency, no `Application` subclass, and no `FOREGROUND_SERVICE*` or `POST_NOTIFICATIONS` manifest permissions (`targetSdk = 36`, `minSdk = 26`). | AppViewModel.kt `runTask`, [app/build.gradle.kts](app/build.gradle.kts), [AndroidManifest.xml](app/src/main/AndroidManifest.xml) |
| R2 | A **hard 180 s page limit and 45 s stage limit**. A slow phone or dense page fails even while still making progress, and mid-page timeout leaves `mixedRegionsDirty = true`. `OrtSession.run()` is a blocking JNI call that only stops early when `RunOptions.setTerminate(true)` is invoked. | [MixedOcr.kt#L431-L478](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L431-L478), [AppViewModel.kt#L542](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L542) |
| R3 | **Downloads cannot resume.** `.part` is deleted in `finally`, and `checkResponse` (which supports 206) is always called with offset 0. Only Hugging Face is configured. **Hosting constraint:** [GitHubUpdates.kt#L11](app/src/main/java/com/jjteo/phototodocs/updates/GitHubUpdates.kt#L11) / [#L67-L94](app/src/main/java/com/jjteo/phototodocs/updates/GitHubUpdates.kt#L67-L94) fetches `/releases/latest` and strictly expects a semver app release containing `PhotoToDocs-debug.apk` + `SHA256SUMS.txt`—publishing a non-prerelease model release on the main repo would break in-app updates for existing `v1.7.0` installs. | [MixedOcrModels.kt#L146-L177](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrModels.kt#L146-L177), [FormulaOcr.kt#L111-L141](app/src/main/java/com/jjteo/phototodocs/ai/FormulaOcr.kt#L111-L141), [GitHubUpdates.kt](app/src/main/java/com/jjteo/phototodocs/updates/GitHubUpdates.kt) |
| R4 | Peak memory: a 2800 px page (~30 MB ARGB) + masked copy + ~28 MB float input for 1536 px det + uncapped wide-line recogniser batches (~180–360 MB native RAM plus a ~180 MB **Java-heap** copy from `getFloatBuffer()`, S4) + resident model weights/arenas. Naively keeping all 5–7 sessions resident at once (~500–800 MB native RAM) would **worsen** OOM/LMK risk on 4–6 GB phones and the 2 GB AVD. | MixedOcr.kt |
| R5 | **Packaging & licensing constraints:** the debug APK is already 72.6 MB; [package.ps1#L14](package.ps1#L14) zips all of `app\src` into `PhotoToDocs-source.zip` (so placing models in `app/src/main/assets/` would bloat the source archive and contradict `THIRD_PARTY_NOTICES.md`). Also, `pix2text-mfd` cannot be mirrored/redistributed without resolving its AGPL-3.0 metadata. | [package.ps1#L14](package.ps1#L14), [THIRD_PARTY_NOTICES.md#L34](THIRD_PARTY_NOTICES.md#L34) |

### 3.4 Accuracy and quality

| # | Problem | Where |
|---|---------|-------|
| Q1 | Equation crops are **stretched to 384×384** (matching DeiT/pix2text-mfr training, but squashing long display equations). Handwritten equations are the weakest case. `FormulaOcr` reads raw unnormalized logits ([FormulaOcr.kt#L264-L274](app/src/main/java/com/jjteo/phototodocs/ai/FormulaOcr.kt#L264-L274)), so there is no per-equation probability/confidence yet, and `formulaPixels` still uses **border-only dark inversion** (`border / (384 * 4) < 110`, [#L314-L328](app/src/main/java/com/jjteo/phototodocs/ai/FormulaOcr.kt#L314-L328)), which can mis-invert tight crops or standalone `Formula → LaTeX` photos. | [FormulaOcr.kt#L264-L328](app/src/main/java/com/jjteo/phototodocs/ai/FormulaOcr.kt#L264-L328) |
| Q2 | Line confidence is the mean of the top probability, compared with a fixed 0.75 threshold. Nothing tries to re-read a low-confidence line. | MixedOcrDraft.kt, MixedOcr.kt |
| Q3 | No de-hyphenation ("exam-" + "ple"). Page headers, footers and page numbers flow into the text even though the layout model labels them. `escapeProse` currently escapes leading `-`/`+`/`1.` markers ([MixedOcrDraft.kt#L79-L87](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrDraft.kt#L79-L87)). | MixedOcrDraft.kt |
| Q4 | Tables and charts are always kept as images. | MixedOcrGeometry.kt `PICTURES` |
| Q5 | There is no benchmark set of real phone photos. Accuracy so far comes from rendered fixtures plus the emulator. Phone speed and accuracy are still unverified (see WORKING_LOG). | — |

---

## 4. What the research says (December 2026)

| Topic | Finding | What it means here |
|-------|---------|--------------------|
| Text OCR models | **PP-OCRv6** (June 2026) has three tiers: tiny 1.5M params, small 7.7M, medium 34.5M. Small/medium cover 50 languages (Chinese, English, Japanese and 46 Latin-script); tiny covers 49 (no Japanese). In-house results: small det Hmean 84.1 (v5 mobile 75.2), rec 81.3 (v5 mobile 73.7); tiny det 80.6, rec 73.5. ONNX Runtime on Apple M4: small 1.29 s/img, tiny 0.35 s/img. Official ONNX exports exist. | The app already uses **v6 small**, so keep it. **Tiny** is a possible "fast mode" for low-end phones (about 3.7× faster, but rec accuracy is about 8 points lower). |
| Formula models | **pix2text-mfr**: ONNX only, no KV cache, no PyTorch weights. **PP-FormulaNet_plus-S**: Apache-2.0, 57.9M params, En-BLEU 88.71, Paddle-format weights only (a community CoreML port uses ~30 MB encoder + ~15 MB decoder). Note: Paddle's static inference graph bakes autoregressive decoding inside a `Loop` op (`paddle2onnx` frequently fails on `Loop` and does not expose separate `past_key_values` inputs), so getting a clean split KV-cache ONNX requires a Paddle→PyTorch/Optimum port or custom dynamic-graph export plus a new tokenizer (replacing `FormulaTokens.kt`'s hardcoded Pix2Text BPE). **Texo** (Feb 2026, 20M params, 687-token vocab) has **AGPL-3.0** code (`alephpi/Texo`, with only a non-transferable LGPL-2.1 grant to one macOS app); its weights (`alephpi/FormulaNet`) state no licence. **TeXlet** (derived from PP-FormulaNet_plus-S + Texo method, 20M params, **21.6 MB int8 ONNX**, KV-cache greedy decoding, ~46 ms/formula on 4 CPU threads, HWE BLEU .874) is **AGPL-3.0-only**. | A 20–60M model with a KV cache should be **many times faster** than pix2text-mfr and 2–5× smaller. Licence decides: Apache-2.0 (`PP-FormulaNet_plus-S`, higher export effort) vs AGPL-3.0 (`TeXlet`, ready int8 ONNX). Training a clean-room Texo-style 20M distilled model from scratch requires GPUs/datasets and is out of scope for Phase 2. |
| Layout models | PaddleOCR table: PP-DocLayout-**S** 4.8 MB, 23 classes, mAP 70.9, CPU 18.5 ms (server CPU); **M** 22.6 MB, mAP 75.2; **L** 123.8 MB, mAP 90.4, CPU 503 ms. **Important schema difference:** PP-DocLayout-S/M have only a single generic `formula` class (no `inline_formula` vs `display_formula` split, weaker on inline math) and do not predict reading order. **PP-DocLayoutV3** (in use, 130.5 MB, Apache-2.0) has 25 classes **with separate `inline_formula` and `display_formula`** plus reading order; community **V3 FP16 ONNX** exports exist. | Test **V3 (fp32 or FP16) alone replacing `pix2text-mfd`** first—it preserves inline/display separation and reading order while removing `pix2text-mfd`'s AGPL-3.0 metadata. Only consider S/M + XY-cut if benchmark inline-formula recall holds up. If V3 becomes the only equation detector it turns into a **required** download (130.5 MB fp32 / ~65 MB FP16) and its CPU time is added to every page, so measure both before deciding (Phase 0 decision gate). |
| Runtime | `onnxruntime-android` on Maven Central has moved from 1.23.2 through 1.24.1–1.24.3, 1.25.x, 1.26.0 … up to **1.32.0** (metadata last updated 13 Nov 2026). 1.24.1 added Arm64 KleidiAI and depthwise-conv kernels; later releases report Arm64 fp16 GEMM/conv paths. INT8 + XNNPACK gains depend on QDQ vs QOperator format and device. **Graph caching:** ORT's documented *offline mode* saves the optimised graph (`setOptimizedModelFilePath`) and reloads it with all optimisations disabled to cut start-up time. The saved file is valid only for the same execution providers, options and hardware (layout optimisations bind it to the CPU it was saved on), so a cache written on the phone itself is the supported case; it must be rebuilt when ORT, the EP set or the model changes, and it roughly doubles disk use for cached models. `.ort` format ties files to an ORT build. | Upgrade to the current stable (1.32.0 at the time of writing; re-check before pinning) and test on the **Honor X9d**, not only the emulator. Benchmark-gate XNNPACK and INT8. Add the on-device graph cache in Phase 1 if Phase 0 shows session creation is a large share. |
| GPU / NPU | Community **PP-OCRv5 LiteRT** (Apache-2.0): fixed shapes (det 640×640, rec 48×320). On Snapdragon 8 Elite Gen 5: det NPU 8.6 ms / GPU 17.6 ms, rec 5.9 / 8.0 ms, GPU load 1.3 s. Note: the app's existing `litertlm-android` is the LLM runtime, not the general LiteRT Tensor API, so adding LiteRT for CNN OCR still introduces a second native runtime (APK bloat + possible symbol conflicts). | **Not a first step**—defer to optional Phase 6 only if CPU det/rec still dominates after Phases 1–2. |
| Document VLMs | **PaddleOCR-VL-1.5** (0.9B, Apache-2.0, OmniDocBench v1.5 94.5%) and newer **1.8** GGUF releases run in `llama.cpp` (~300 MB Q4_K_M LM). On a small ARM board 1.5 took 45 s for a 256×256 image. | Far too slow as the main pipeline on a mid-range phone. Research-only optional fallback alongside the Qwen3.5 0.8B VL the app already ships. |
| Gemini Nano (ML Kit Prompt API) | Alpha, accepts images, short device list (Pixel 10, Honor Magic 8 Pro, some vivo/Xiaomi). | Honor X9d is not supported. Not a core path. |
| Background work (`targetSdk = 36`) | Android 15+ (API 35+) adds `mediaProcessing` FGS (6 h / 24 h budget, `onTimeout`). **Critical platform rules:** (1) `mediaProcessing` does **not** exist on Android 14 (API 34)—API 34 needs a declared fallback (`specialUse` describes OCR better than `dataSync`, which is meant for data transfer; `shortService` is capped at about 3 minutes). (2) Starting any foreground service from the background (including WorkManager `setForeground()` after process death) throws **`ForegroundServiceStartNotAllowedException`** on Android 12–16. (3) Android's long-running-worker guide notes that from Android 16, WorkManager workers that use a foreground service can exhaust the app's job quota, and suggests starting the foreground service directly instead; whichever runs the work must call `RunOptions.setTerminate(true)` on `onTimeout` or cancel. (4) Android 13+ requires `POST_NOTIFICATIONS`; MagicOS (Honor X9d) aggressively kills background apps. | Run user-started OCR in the app's own foreground `Service`, started from the user's tap; use WorkManager only for model downloads and for non-foreground, one-page resume jobs after process death (or resume on next open). Test explicitly on Honor X9d MagicOS. |
| Evaluation | OmniDocBench uses normalised edit distance for text, **CDM** for formulas (renders both LaTeX strings and compares images), TEDS for tables, and reading-order edit distance. Pin the version. | Reuse these metrics for the app's own benchmark set. |
| Dewarping | UVDoc-style grid unwarping, plus a 2.0M-param mobile unwarping model (IEEE SPL, Dec 2026). | Only if the benchmark shows curved-page failures that the ML Kit scanner does not fix. |

Full source list in §11.

---

## 5. Goals and success metrics

Numbers are **proposals**. Confirm them after the Phase 0 baseline.

| Area | Today | Target |
|------|-------|--------|
| Setup | 2 required + 1 optional download in Settings (193.5–331 MB across 3 cards) | **1 inline consent tap** for the unified offline pack. Size follows the Phase 0 detector decision (with an Apache-2.0 formula model of ~60 MB int8): about **230 MB** if fp32 `PP-DocLayoutV3` replaces `pix2text-mfd`, about **165 MB** with V3 FP16, or about **136 MB** if `pix2text-mfd` stays and layout (+137 MB) remains optional. Optional APK core bundling only if decided in §10 #3 and kept outside `app/src`. |
| Taps from scan to text in note (1 page, first use) | about 10–14 | **≤ 4** |
| Multi-page | one page at a time, app in front | Batch queue, runs in background while user keeps editing, one review |
| Typical page (~25 lines, 5 equations), Honor X9d, warm | not measured | **≤ 8 s** total; progressive text as soon as recognition starts (**≤ 2 s** to first text only if the detector stage is that fast, or if text detection starts in parallel on the unmasked page and lines inside equation boxes are dropped afterwards) |
| Dense page (20+ equations) | close to the 180 s limit | **≤ 25 s**, never fails on time alone |
| Text accuracy (CER, printed/handwritten) | not measured | No regression; printed ≤ 2% CER |
| Formula accuracy (CDM / normalised edit distance) | not measured | ≥ today on printed **and** handwritten subsets |
| Robustness | killed when backgrounded; downloads restart; concurrent edit breaks Accept | Survives backgrounding (FGS from foreground); post-kill queue resumes safely via non-foreground per-page jobs; concurrent edits merge cleanly; downloads resume |
| Memory | possible spikes of 180–360 MB native + ~180 MB Java heap for wide recogniser batches | Peak PSS logged; width-capped batches, no full-output heap copy, memory-bounded session reuse; no OOM on 6 GB phone or 2 GB AVD |

---

## 6. Target design

### 6.1 User flow

```
Before (first use, 1 page):
Settings → Download ×2 (or ×3 with layout) → back → Scan → (Crop/Rotate) → pick 1 of 6 buttons
→ wait in app → (fix failed equations / edit boxes → Update recognition) → (download LLM, Tidy) → Accept   ≈ 10–14 steps

After:
Scan (N pages) ──► [first time only: "Set up offline reading · <size> MB · Wi-Fi" → OK]
               ──► OCR queue starts by itself, notification shows progress, app stays editable
               ──► "Pages ready · 2 things to check" → fix or skip each → Accept all                         ≈ 4 steps
```

### 6.2 Engine

```
OcrQueue (persisted jobs + JSON drafts, insert-only revision-safe note insertion)
  │  User-started: the app's own foreground Service (mediaProcessing on API 35+, specialUse on API 34), started from the tap or Scan result
  │  After process death: WorkManager non-foreground one-page jobs, or resume on next app open (never a background FGS start)
  └─ OcrEngine
       ├─ OcrSessions   memory-bounded session reuse (byte budget / LRU eviction or cross-page stage batching;
       │                checked via ActivityManager.getMemoryInfo + idle timeout + explicit unload when LocalAi loads)
       ├─ Stage: decode once (working res) → orientation from in-memory downscale (save rotated file only if turn != 0)
       │         → preprocess (fast planar mixedPixels, keep evenOutLighting early-exit)
       ├─ Stage: layout + formula boxes (Apache-2.0 PP-DocLayoutV3 alone if Phase 0/5 benchmark allows, removing pix2text-mfd)
       ├─ Stage: text det → text rec (width-capped batches, pinned direct output, bulk-array CTC)        ┐ progressive drafts
       ├─ Stage: formula rec (small KV-cache model, pluggable tokenizer, softmax confidence)                      ┘ streamed to UI
       ├─ Stage: second pass for low-confidence items (re-crop / optional VLM / optional cloud)
       ├─ Assemble: layout order + deterministic tidy (safe de-hyphenate, lists, optional header/footer drop)
       └─ OcrTrace: per-stage ms, session-load vs run ms, peak PSS, counts → diagnostics + benchmark JSON
ModelPack manifest (JSON): id, version, size, SHA-256, primary URL + updater-safe mirror (separate repo / prerelease / HF;
                           never main repo /releases/latest; never mirrors pix2text-mfd while AGPL-unresolved), legacy migration
```

---

## 7. Roadmap

Effort estimates are rough, for one developer. Each phase ends with JVM tests, emulator tests **and a run on the Honor X9d** of the benchmark set.

### Phase 0 — Measure first, then decide the detector (3–4 days for the starter set; expand iteratively)

*Status 13 Dec 2026: tooling done (`OcrTrace`, Settings diagnostics panel, `OcrBenchmarkTest`, `tools/ocr_bench`), checked on the emulator. Honor X9d baseline measured on 12 real pages (median 17.1 s/page, equations 59% of time, decoder ~74× redundant work); **detector decision (b), confirmed by the user:** keep pix2text-mfd (upstream download only), PP-DocLayoutV3 optional and off by default, orientation model in the default pack (≈ 143 MB with a ~60 MB formula model; with the Phase 2 formula model it is 200.0 MB, see Phase 3). See [docs/ocr-baseline.md](docs/ocr-baseline.md).*

1. **Lean starter benchmark set (10–15 real Honor X9d photos)** so baseline numbers land in 2–3 days without stalling on ground-truth annotation: 2–3 printed lecture notes with equations, 2–3 handwritten notes, 2 textbook / two-column pages, 2 slides/screens, 2 shadowed/dark shots, 2–3 Malay/Chinese/mixed pages. Each gets ground-truth Markdown + LaTeX. Expand toward 30–40 photos iteratively during Phases 1–5. Keep personal photos **out of git** (a git-ignored `benchmark/` folder or local path).
2. **`OcrTrace`**: per-stage timings (decode, preprocess, orientation, layout, equation detection, text det, text rec, `mixedCtc` scan, formula encoder vs decoder per equation, **cold session creation vs `session.run()`**), peak PSS, and line/equation counts. Also log `PP-DocLayoutV3`'s own `inline_formula` / `display_formula` boxes alongside `pix2text-mfd` for early consolidation data. Write to logcat and a hidden "OCR diagnostics" panel in Settings (Copy as text).
3. **On-device benchmark test** (instrumented, opt-in like `nativeMixed`) writing one JSON per page + a small **Python scorer** computing CER/WER, formula normalised edit distance (CDM optional via OmniDocBench), reading-order edit distance, and timing tables.
4. Record the **baseline** in a tracked file (`docs/ocr-baseline.md`); only the photos and ground truth stay in the git-ignored `benchmark/` folder.
5. **Detector decision gate (about 1 day)**: using the logged `PP-DocLayoutV3` `inline_formula` / `display_formula` boxes and the `pix2text-mfd` boxes on the starter set, choose what ships: (a) V3 alone (fp32 or FP16), (b) keep `pix2text-mfd` with layout optional (downloaded only from upstream, never mirrored), or (c) `PP-DocLayout-S`/`M` + XY-cut. Compare inline and display equation recall separately, per-page time on the Honor X9d, and the required download size. This fixes the pack contents and size target before Phase 3.

Exit: baseline timings, memory, and accuracy on the Honor X9d, showing the exact time share of session init, CTC decoding, preprocessing, layout/mfd, and formula decoding, plus a recorded detector decision and the resulting pack-size target.

### Phase 1 — Speed and memory wins without changing models (~1 week)

*Status 14 Dec 2026: implemented and measured on the Honor X9d (not committed).*

- **Done:**
  - 1.1 `OcrSessions`, a warm-session pool with a RAM-based budget. Layout is never kept. Arena off for the detectors and the recogniser.
  - 1.2 Batches capped at 3,200 padded px, pinned recogniser output and bulk CTC.
  - 1.3 Persisted hash checks.
  - 1.4 Decode once, planar pixels, and page crops never inverted.
  - 1.5 ONNX Runtime 1.32.0. XNNPACK crashed on the phone too. Saved optimised models were tested and left off.
  - 1.6 Stall watchdog with partial results kept reviewable.
- **Results:**
  - Text is identical on every benchmark page.
  - Peak native memory is 595 MB vs 733 MB with layout, and 563 MB vs 605 MB without.
  - The first-page hash check dropped from 0.5 s to 0.
  - About 0.9 s less model loading per later page.
  - About 6% faster from the runtime upgrade.
- **Not met, and not reachable within this phase's scope:** the "≥ 2× faster" exit target. Phase 1 changed only work outside the model runs, about 10–13% of page time in the Phase 1 traces (model loading 9.7% with layout and 0.2% without, plus vocabulary parsing and CTC). Even removing all of it could make pages at most about 1.15× faster (1 / 0.87). The rest was inside model runs that Phase 1 did not change: equation decoding 44% of page time with layout and 70% without (quadratic, no KV cache), equation encoding 10–12%, layout 22%, text and equation detection 11%, text recognition 4–5%. The 2× target belongs to Phase 2 (equation model) and Phase 3 (layout off by default). (Corrected 14 Dec 2026 from the trace JSON of run 20261214-014149; the earlier "loading about 4%" came from the no-layout control runs with session reuse off.)
- **Not exercised:** this photo set has no very wide lines, so the 3,200 px cap never split a batch.

See [docs/ocr-baseline.md](docs/ocr-baseline.md#phase-1-14-dec-2026-speed-and-memory-no-model-changes).

| Task | Files | Expected gain & safeguards |
|------|-------|----------------------------|
| 1.1 **Memory-bounded session reuse (`OcrSessions`)**: do **not** keep all 5–7 sessions resident simultaneously (~500–800 MB native RAM). Enforce a byte budget / LRU policy (e.g. evict 130 MB layout immediately, keep lightweight models warm) or **stage-batch across pages** for multi-page runs. Evict on idle timeout, low `ActivityManager.getMemoryInfo`, `Application.onTrimMemory(UI_HIDDEN/BACKGROUND)` (not relying on Android 14+-restricted running-memory trim levels), and whenever `LocalAi` loads. | MixedOcr.kt, FormulaOcr.kt, new `ai/OcrSessions.kt`, new `Application` class | Cuts repeated model loading (S3) without worsening peak RAM (R4) or crashing the 2 GB AVD |
| 1.2 **Width-capped recognition batching + faster Kotlin CTC (pure Kotlin, zero custom models)**: cap `mixedRecognitionBatches` by total padded width (e.g. `batch.size * maxWidth <= 2400`) to cut peak native `MatMul`+`Softmax` RAM by 3–6× immediately; **stop copying the output to the Java heap**: run the recogniser with a pre-allocated *pinned* output tensor backed by a reused direct buffer (`OrtSession.run(inputs, pinnedOutputs, runOptions)`, read through `getBufferRef()`; confirm the overload in the chosen ORT release) instead of `result[0].floatBuffer`, and scan it row by row with bulk `get(FloatArray)` into a reused `FloatArray(18710)`. **Gate** graph-level `ArgMax`+`ReduceMax` (which does not eliminate the internal `MatMul`+`Softmax` tensor and requires self-hosting a modified ONNX) on profiling showing CTC scanning or output transfer is still significant after this. | MixedOcrGeometry.kt `mixedRecognitionBatches`, MixedOcr.kt `readText`, `mixedCtc` | Shrinks the native spike, removes the ~180 MB heap copy (the likeliest `OutOfMemoryError`), and speeds up CTC with zero custom binaries |
| 1.3 **Persist hash verification**: write a `(path, size, mtime, sha256)` marker file in app-private storage after the first verified check; invalidate and re-hash on download, import, removal, or any ORT session-load failure. | ModelCatalog.kt `VerifiedModelFiles` | Eliminates 194–331 MB re-hashing on every app launch (S8) |
| 1.4 **Decode once, optimise `mixedPixels`, fix `FormulaOcr` inversion**: decode at 2800 px once and downscale in memory to 224×224 for orientation (removing the 1024 px decode); **still rotate and save the working photo when `turn != 0`** so `draft.sourcePath` stays aligned with `OcrRect` coordinates in Review and `DiagramFiles`. Replace `mixedPixels`'s per-pixel `FloatArray` lambda (`/` and `%` 3× per pixel) with a direct planar loop. Keep `evenOutLighting`'s existing early-exit (`spread < 28`) rather than skipping by scanner flag (ML Kit `SCANNER_MODE_FULL` allows unfiltered "Original" and gallery imports). Fix `FormulaOcr` inversion by scope: crops cut from a `MixedOcr` page are already normalised by `mixedPageBitmap`, so pass a flag and **never invert them**; only the standalone `Formula → LaTeX` photo keeps a dark-background check, based on the median brightness of the whole crop (ink covers a minority of pixels) instead of the border alone. A centre-only check would mostly sample ink. | MixedOcr.kt, FormulaOcr.kt, AppViewModel.kt | Fixes S6, S7, and Q1 border-inversion without breaking Review/diagram coordinates |
| 1.5 **Upgrade `onnxruntime-android`** from 1.23.2 to the current stable on Maven Central (1.32.0 at the time of writing; re-check before pinning); benchmark XNNPACK per model on the **Honor X9d** and enable only where faster and stable. If Phase 0 shows session creation is a large share, add ORT's documented offline-mode cache: save each optimised graph once on the phone (`setOptimizedModelFilePath`), reload it with optimisations disabled, key it by `ORT version + EP set + model SHA-256 + app version`, delete and rebuild it on any load failure, and budget ~2× disk for cached models. | app/build.gradle.kts, ModelCatalog.kt | S9, plus faster session creation (S3) without stale-cache failures |
| 1.6 **Stall watchdog + fix partial-timeout review lock**: replace the hard 180 s global page cap with per-stage / per-batch / per-token inactivity timeouts + per-equation limit, calling `RunOptions.setTerminate(true)` promptly on timeout/cancel. On partial timeout, keep partial draft **reviewable and acceptable** (clear `mixedRegionsDirty` for completed regions instead of leaving it `true` as `AppViewModel.kt#L542,#L568` does today). | MixedOcr.kt, FormulaOcr.kt, AppViewModel.kt | Fixes R2 and the locked-review bug on partial results |

*(Skipped intentionally in Phase 1: `pix2text-mfr` encoder batching—Phase 2 replaces `pix2text-mfr`, and S1's `O(N^2)` decoder is the real bottleneck.)*

Exit: second and later pages **≥ 2× faster** than baseline, first page no slower, peak PSS ≤ baseline; **identical output** for 1.1, 1.3 and 1.6; **no accuracy loss beyond noise (CER Δ ≤ 0.2 pt)** for 1.2 (batch composition and padding change), 1.4 and 1.5, with every changed line listed for review.

### Phase 2 — Fix the equation bottleneck (2–3 weeks)

*Status 14 Dec 2026: **done** with a KV-cache decoder for pix2text-mfr. It reads exactly as before, and pages without layout are 2.2× faster on the Honor X9d. The files are published on Hugging Face and the app downloads them; existing installs get them as a 29.9 MB update in Settings. Details: [docs/ocr-baseline.md](docs/ocr-baseline.md#phase-2-done-pix2text-mfr-with-a-kv-cache-decoder-14-dec-2026-night). Nothing committed to GitHub.*

- **Shipped:** [Pix2TextKv.kt](app/src/main/java/com/jjteo/phototodocs/ai/Pix2TextKv.kt) is the formula backend whenever its two files are installed. The original no-cache decoder stays only as the fallback on phones that installed it before. New downloads fetch the upstream encoder and vocabulary plus `p2t-cross.onnx` and `p2t-step.onnx` from `jjteoh01/pix2text-mfr-kv` (commit `f6614b5735d55977cfe2388a2380193cf8565ff1`, size and SHA-256 pinned): 117.4 MB in total, instead of 117.7 MB.
- **Result (same sitting):**
  - Equation decoding is 7.3× faster (93.4 s → 12.8 s over 12 pages), and the whole equation stage 3.1× faster.
  - Pages without layout went from 12.2 s to 5.5 s, and with layout from 14.3 s to 9.3 s.
  - Output is identical and peak memory is unchanged.
- **Exit criteria:**
  - Accuracy: met (identical output).
  - "≥ 5× on dense pages": met for decoding only. The unchanged encoder is now about 60% of the equation stage.
  - "≤ 60 MB": not met. The int8 variants (33–97 MB) changed results on a few pages, so they were not shipped.
- **Next:** an int8 or smaller encoder, checked for accuracy first (int8 halved encoder time but changed a few pages). After that, Phase 3, with layout off by default.

*Earlier the same day:* candidate A (`PP-FormulaNet_plus-S`) was built, measured and **not adopted** because it read equations worse ([details](docs/ocr-baseline.md#phase-2-trial-pp-formulanet_plus-s-not-adopted)). Notes from that trial:

- **Export:** `paddle2onnx` worked, and ONNX Runtime runs the exported `Loop`. The model's decoder already has a KV cache and predicts 3 tokens per step (at most 1,024 tokens). For the app the export is cut into `encoder` + a one-step model, so the app keeps its repetition guard, confidence, progress and cancellation (same tokens as the `Loop` on 69 of 69 crops). PaddlePaddle's own engine gives the same readings, so the export is faithful. Scripts: [tools/ocr_bench/formula_export](tools/ocr_bench/formula_export/README.md).
- **Phone result (`w8`, 61.1 MB):** pages without layout 3.6× faster on average (4.8 s vs 17.2 s). But the equation stage is only 2.2–3.7× faster on the dense pages (most of the 6.1× overall is two pages where pix2text-mfr ran away), and it **reads worse**: formula distance 0.540 → 0.585 on printed and 0.701 → 0.737 on handwritten equations, with nonsense on some handwriting. Its confidence (mean token probability) does not flag those readings, so a fallback to pix2text-mfr would give up most of the speed.
- **Exit criteria:** ≥ 5× on dense pages not met; accuracy ≥ baseline not met; ≤ 60 MB just missed (the 4-bit variant, 44.7 MB, is slower on the phone and less accurate). The risk in §9 ("faster but worse on handwriting") is what happened.
- **Kept in the code:** the `FormulaBackend` interface, [FormulaNet.kt](app/src/main/java/com/jjteo/phototodocs/ai/FormulaNet.kt) and the export scripts, for a later candidate. Its pinned sizes are 0, so no user receives it. Nothing needs hosting (§10 #2 stays open).
- **Shipped instead (Steps A and C):** a repetition guard that stops runaway equations, no wider retry after one, parallel CTC decoding. Pages without layout went from 17.2 s to 12.2 s on average with the same or better accuracy and unchanged peak memory.
- **Options considered after the trial:** (1) a KV-cache decoder for pix2text-mfr, rebuilt from its published ONNX weights (chosen and shipped, see above); (2) `PP-FormulaNet_plus-M` or another Apache/MIT model; (3) `TeXlet`, only if AGPL-3.0 is accepted.
1. **Candidate spike** (laptop + Honor X9d, same crops as the app):
   - **A. `PP-FormulaNet_plus-S` (Apache-2.0)** — preferred for clean licensing. **Try the cheap path first:** Paddle's static inference model runs decoding inside a `Loop` op; export it with `paddle2onnx` and, if ONNX Runtime runs that `Loop` correctly and fast on the phone, the whole cached decoding happens inside one `session.run` and no split decoder is needed. Only if that export fails or is slow, port the dynamic graph to PyTorch/Optimum (or a custom prefill/decode export) to get `encoder.onnx` + `decoder_with_past.onnx` with int8 weights; the Apache-2.0 CoreML port in §11 shows the model can be split. **Size:** 57.9M params is about 232 MB fp32 and about 60 MB int8, mostly the ~50k-token vocabulary embeddings, so the ≤ 60 MB target is tight for A. Either path also needs a pluggable `FormulaTokenizer` to replace [FormulaTokens.kt](app/src/main/java/com/jjteo/phototodocs/ai/FormulaTokens.kt)'s hardcoded 1,200-token Pix2Text ByteLevel BPE.
   - **B. `TeXlet`** (21.6 MB int8 ONNX, KV cache, strong on handwriting): **only if you explicitly accept AGPL-3.0.**
   - **C. Baseline** `pix2text-mfr` (control).
   - *(Out of scope for Phase 2: training a Texo-style 20M distilled model from scratch—`alephpi/Texo` is also AGPL-3.0, and clean-room distillation requires GPUs and large printed+handwritten formula datasets.)*
2. Measure ms per equation on the Honor X9d, CDM / edit distance on printed and handwritten subsets, download size, and licence. Pick the winner.
3. Match the winner's **exact preprocessing** (e.g. aspect-ratio-preserving pad + greyscale/margin trim for `PP-FormulaNet_plus-S` rather than 384×384 stretch).
4. Add **per-equation confidence**: apply Softmax over decoder logits (`FormulaOcr.kt#L264-L274` currently reads raw logits) to compute mean token probability. Retry wider only when confidence is low or LaTeX structure is unbalanced.
5. Ship via an **updater-safe host** (dedicated model repo, prerelease tag, or Hugging Face repo—never main repo `/releases/latest`). Keep `pix2text-mfr` fallback only behind a clean `FormulaBackend` interface (do not force users to download both models).

Exit: equation stage **≥ 5× faster** on dense pages, accuracy ≥ baseline on printed and handwritten subsets, formula download **≤ 60 MB** int8 (from 117.7 MB; tight for option A, see above).

### Phase 3 — One-tap setup, safe hosting, and background queue (about 3 weeks)

Phase 3a = items 1–6 (setup and flow, ~2 weeks). Phase 3b = item 7 (background execution and concurrent editing, ~1 week). The pack contents come from the Phase 0 detector decision.

*Status 15 Dec 2026: **Phase 3a (items 1–6) and Phase 3b (item 7) done** (committed locally as `a864da2` and `c9b60e7`, not pushed).*

- **Phase 3a — Pack:** a JSON manifest (`app/src/main/resources/ocr/offline-ocr-manifest.json`) defines the 200.0 MB "Offline OCR" pack (9 files) and the optional 130.5 MB layout pack. Every file is pinned to a commit, size and SHA-256; pix2text-mfd comes only from `breezedeus/pix2text-mfd`, the KV decoder from `jjteoh01/pix2text-mfr-kv` at `f6614b57…`. Files live in `files/offline-ocr/<id>/`. One Settings card has one progress bar, one Remove, the auto-after-Scan switch and the layout download with a "Use page layout" switch (off by default, unavailable below 4 GB).
- **Phase 3a — Migration:** on first start, files from `formula-ocr/`, `formula-kv/` and `mixed-page-ocr/` are moved (renamed, with their hash checks) into the pack. Duplicates, damaged files and old `.part` files are removed, and so are the emptied legacy folders. The original decoder is kept only until the KV decoder is complete. Without the KV decoder, OCR uses the original decoder and Settings offers the missing files as an update.
- **Phase 3a — Downloads:** WorkManager (network constraint, back-off, notification). Each file is resumed from its `.part` with `Range`; `checkResponse` accepts only a matching 206 (or restarts on 200), a 416 restarts the file, and every file is hash-checked before it is installed. Nothing uses this app's GitHub releases.
- **Phase 3a — Flow:** inline "Set up offline reading" question (size, Wi-Fi recommended, OK), after which the waiting pages are read when the download finishes. One Transcribe button per page (last mode remembered) plus More. "Transcribe all pages offline" reviews pages one after another. Auto-OCR after Scan when the pack is usable, otherwise the inline question; never text-only OCR.
- **Phase 3a — Phone (Honor X9d, 15 Dec 2026):**
  - Upgrade over the Phase 2 build moved all 10 files (330 MB) without a download, kept their hash checks, removed the three legacy folders and the obsolete decoder.
  - With the KV files set aside and the original decoder restored (a v1.7.0-like install), OCR ran on `pix2text-mfr` (9.3 s for the page; 7.0 s with `pix2text-mfr-kv`), and Settings offered a 30 MB update. "Get update" was force-stopped at 9.0 MB of the 25.1 MB step file; after relaunch it finished, passed its SHA-256, and the original decoder was removed.
  - First use with no pack: Scan → Next → OK → Accept. The 200 MB download plus OCR took 32 s from OK to the review on Wi-Fi.
  - **Taps from Scan to text in the note: 4** (Scan, scanner Next, OK, Accept), with the scanner's default Auto capture. The test used the scanner's gallery import instead of the camera, which adds 3 taps (Import, pick, Add); the scanner's Manual mode adds a shutter tap. Accept needs one more interaction when an equation is left unresolved (Phase 4 removes that block).
  - Emulator (2 GB AVD): fresh download force-stopped at 16.1 MB of the encoder, resumed with `HTTP 206 bytes 16092092-87496989/87496990` from Hugging Face; queue of 2 pages; layout switch shown as unavailable below the 4 GB floor.
- **Phase 3b — Background service, persisted queue and concurrent editing (15 Dec 2026):**
  - Shared `OcrQueue` in `PhotoToDocsApplication`, foreground `OcrService` (attempts `mediaProcessing` on API 35+, falls back to `specialUse` when `mediaProcessing` is refused by policy, holds a partial wake lock while reading, cancels active ONNX runs via `RunOptions.setTerminate(true)`), non-foreground one-page-per-run `OcrResumeWorker` safety net via WorkManager, per-page JSON drafts in `files/ocr-queue/`, and insert-only proposal rebasing (`EditProposal.rebasedOnto`) so notes stay editable while pages are read.
  - `POST_NOTIFICATIONS` is asked once *after* the first accepted offline transcription (never inside the 4-tap flow). Opening the app directly (or starting a new reading run) clears the `"ready to review"` notification (`DONE_ID = 4201`).
  - **Honor X9d (MagicOS) verification:**
    - Foreground service: phone refused `mediaProcessing` and fell back cleanly to `specialUse` (`0x40000000`).
    - Home with screen on: all 10 pages read in the background; `"10 pages are ready to review"` notification appeared, tapping it opened that note's review, and opening the app directly cleared notification `4201`.
    - Screen locked on battery: **MagicOS limitation** — MagicOS freezes the app (`cgroup.freeze=1`) and forces off the wake lock within ~5 s under default "Manage automatically" Launch settings, even with the foreground service and battery-optimisation whitelist. Switching the app's Launch setting to manual ("Run in background" on) allows screen-off reading to continue. Added a one-time non-blocking Honor/Huawei banner (`OcrBackgroundHintBanner`) and a Settings → Offline OCR helper (`Open app settings`) that open Android `App info` (`InstalledAppDetails`) without adding a tap to the 4-tap first-use flow; verified on Honor X9d (banner appeared during reading, did not block Review/Accept, opened App info, persisted `background-hint-dismissed=true`, and did not reappear on the next run).
    - Concurrent editing: typing into the note body while pages were being read and accepting 7 pages preserved the user's edits with zero errors.
    - Notification Cancel: dropped the 2 remaining queued pages, kept the 8 already-read drafts for review, and stopped the service.
    - Kill mid-queue (`kill -9` at 2/10 pages): both `READY` drafts and all 8 `QUEUED` jobs survived on disk with `OcrResumeWorker` scheduled; relaunch resumed `OcrService` in foreground without re-reading pages 1–2 and finished all 10/10 with zero crashes.
    - Kill during pack download (`kill -9` while a page was `WAITING`): downloaded files and the `WAITING` job survived; relaunch kept `WAITING` active (fixed a cold-start race in `OfflineOcrPack.init` and added `OfflineOcrWorker` release hook), WorkManager completed the remaining files, and the page transitioned `WAITING → QUEUED → READY` and opened `Review transcription` with zero crashes.
    - First-use 4-tap recheck (no pack, `POST_NOTIFICATIONS` revoked): `Scan → Next → OK → Accept` remained **4 taps** (22.5 s from `OK` to review on Wi-Fi; gallery import adds 3 picker taps vs default Auto capture), and the Android notification permission prompt appeared only *after* `Accept`.
  - 246 JVM unit tests pass; `lintDebug` reports 0 errors. All emulator checks passed (`Medium_Phone_API_36.1`).

1. **One "Offline OCR" pack + legacy storage migration**: JSON manifest, one Settings card, one progress bar, one Remove. Contents follow detector decision (b): text det/rec, pix2text-mfd (from upstream only), PP-LCNet orientation and the Phase 2 formula model (**200.0 MB**, corrected 15 Dec 2026: the earlier ≈ 143 MB assumed a 60 MB formula model; the Phase 2 set is 117.4 MB). PP-DocLayoutV3 is a separate optional download, off by default even when installed (a Settings switch). **Migrate/reuse existing `filesDir/formula-ocr/` and `filesDir/mixed-page-ocr/` files** on upgrade and clean up obsolete directories so `v1.7.0` users do not re-download 194–331 MB or keep orphaned files.
2. **Ask inline at first use** (size + "Wi-Fi recommended" + OK), then continue OCR when the download finishes. No trip to Settings.
3. **Resumable background downloads + updater-safe, license-clean mirror**: keep `.part`, send `Range`, use existing `checkResponse` 206 validation, run via WorkManager with a network constraint and notification. Host mirrors/custom artifacts on a **separate GitHub repo, prerelease tag, or Hugging Face repo** so [GitHubUpdates.kt](app/src/main/java/com/jjteo/phototodocs/updates/GitHubUpdates.kt)'s `/releases/latest` parser never breaks. **Do not mirror `pix2text-mfd`** until its AGPL-3.0 metadata is resolved or replaced.
4. **APK bundling policy (default: keep downloadable)**: the debug APK is already 72.6 MB (bundling ~38 MB fp32 pushes it past 110 MB), ML Kit ("Basic text") is already bundled for 0-tap Latin text, and running text-only PP-OCRv6 on math pages without equation weights mangles formulas. If core bundling is still chosen in §10 #3, inject weights via a Gradle generated-assets directory **outside `app/src`** so [package.ps1](package.ps1) never bloats `PhotoToDocs-source.zip` or violates `THIRD_PARTY_NOTICES.md`.
5. **One primary "Transcribe" button** per page, plus a "More" menu (AI, Basic, Formula crop, Find/Select diagram). Remember the last mode.
6. **"Transcribe all pages offline"** and **auto-OCR after Scan** (only auto-run when the offline pack is installed, or show the single inline setup prompt—never silently run text-only PP-OCRv6 over math pages).
7. **Background execution (Android 14/15/16 compliant) + concurrent editing** (Phase 3b):
   - **User-started OCR runs in the app's own foreground `Service`** in the main process, started directly from the tap or the Scan result while the app is in front (the existing `QwenWorkerService` shows the pattern). Android's long-running-worker guide notes that from Android 16, WorkManager workers using a foreground service can exhaust the job quota, and suggests a directly started service. Types: `mediaProcessing` on API 35+, `specialUse` on API 34 (with a `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` explanation; OCR is not a data transfer, so `dataSync` is the wrong label), none below API 34. On `onTimeout`, save the queue and stop within the allowed few seconds.
   - **WorkManager (`work-runtime-ktx`) only for deferred work**: resumable model downloads (network constraint) and resuming an interrupted queue after process death as **non-foreground, one-page-per-run** jobs, or on the next app open. Never start a foreground service from the background (it throws `ForegroundServiceStartNotAllowedException` on Android 12+).
   - Add an `Application` class (shared engine and session state), `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROCESSING`, `FOREGROUND_SERVICE_SPECIAL_USE`, and runtime `POST_NOTIFICATIONS` (API 33+).
   - Wire service `onTimeout`, user cancel and WorkManager stops directly to `RunOptions.setTerminate(true)` so blocking JNI `OrtSession.run()` stops immediately.
   - Persist drafts as JSON per page. **Replace the global `busy` lock for OCR AND relax revision checking for inserts only**: for insert-only OCR proposals (`oldText` empty), stop rejecting drafts when `current.revision != base.revision` ([AppViewModel.kt#L662-L664](app/src/main/java/com/jjteo/phototodocs/AppViewModel.kt#L662-L664)); check that the note and `pageId`/`sourcePath` still exist, then recompute the insertion point against the current note source (end of note, or the cursor position mapped through the user's edits). Keep the strict revision + `oldText` check in `EditProposal.applyTo` for AI edits that replace text.
   - Verify background survival on the **Honor X9d (MagicOS)**, not only the emulator.

Exit: first-time user goes from Scan to text in the note in **≤ 4 taps**. OCR keeps running when backgrounded on Honor X9d, concurrent note edits accept cleanly, and a killed app resumes without crashing.

### Phase 4 — Review that asks only what matters (1–2 weeks)

1. **Confidence-driven review**: "All clear" or "3 things to check". Each item shows a **zoomed crop**, the recognised text or rendered LaTeX, and **Keep / Edit / Use image**. Because KaTeX runs in an Android `WebView` ([DocumentPreview.kt#L43-L67](app/src/main/java/com/jjteo/phototodocs/documents/DocumentPreview.kt#L43-L67)), render LaTeX in **one reused `WebView` for the currently focused item** (or offscreen snapshots)—never mount one `WebView` per card in a scrollable Compose list.
2. **Accept never blocks + automatic re-read after box edits**: an unresolved equation becomes an image crop with a "check" marker. When a box is moved, resized, or deleted, **re-run recognition automatically after a short pause** (debounced). The existing `revise()` path already keeps LaTeX for unchanged boxes, re-reads only changed ones, and re-runs the text pass with the new masks ([MixedOcr.kt#L140](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L140), [#L262-L272](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcr.kt#L262-L272)), so shrinking or deleting a box recovers masked words and expanding one removes duplicate prose. After Phase 1 the full text pass should take a few seconds; add a local re-read of only the affected horizontal band only if timings show it is too slow. Then remove "Update recognition" and `mixedRegionsDirty`.
3. **Tap the page preview** to select a line or equation. Drag handles replace the two `RangeSlider`s.
4. **Multi-page review** with page tabs and "Accept all pages". Insert at cursor or append (user choice, remembered; revision-safe against concurrent edits).
5. **Deterministic tidy** (no LLM):
   - Safe de-hyphenation (guard against genuine hyphenated compounds like `self-contained`, numeric ranges like `10-20`, and CJK/code).
   - Join wrapped lines (already present), add headings from layout, and detect bullets / numbered lists—updating `MixedOcrDraft.escapeProse` ([MixedOcrDraft.kt#L79-L87](app/src/main/java/com/jjteo/phototodocs/ai/MixedOcrDraft.kt#L79-L87), which currently escapes leading `-`/`+`/`1.` markers) plus parser/exporter tests.
   - **Conservative/toggleable** `header` / `footer` / `number` removal (so tight phone crops never silently lose real top/bottom lines). LLM Tidy stays as an optional extra.

Exit: at least 50% fewer required interactions per benchmark page. Accept is always available, and moving/deleting boxes never loses or duplicates adjacent prose.

### Phase 5 — Accuracy and detector/layout consolidation (ongoing, benchmark-gated)

1. **Detector/layout follow-up** (the main choice is made at the end of Phase 0, item 5):
   - Re-check the chosen detector on the expanded 30–40 photo set, inline and display equations separately.
   - If `pix2text-mfd` was kept, keep it download-only from upstream and keep looking for an Apache-2.0 replacement: V3 FP16, or `PP-DocLayout-S`/`M` (4.8 / 22.6 MB) + XY-cut reading order (S/M have a single `formula` class, with no inline/display split and weaker inline recall).
2. **Second pass for uncertain lines**: re-crop with more padding or scale and keep the more confident result. Optionally send only flagged crops to Qwen3.5 0.8B VL (already supported) or the user's chosen cloud provider.
3. **PP-OCRv6 tier by device**: small (default) or tiny ("fast mode" for phones with ≤ 4 GB RAM).
4. Upside-down line detection, vertical text, and table recognition to Markdown (later).
5. Page dewarping, only if curved-page failures show up after the ML Kit scanner.
6. Language check: per-language CER on Malay, Chinese, and German pages.

### Phase 6 — Hardware acceleration experiments (optional, after Phases 1–2)

- **INT8 QDQ** static quantisation of det, rec, and layout, calibrated on the benchmark pages. Keep only if the Honor X9d shows a net gain with no CER regression.
- **LiteRT GPU (Adreno 810)** for det/rec, only if profiling still shows det/rec dominating after Phases 1–2. Cost: a second native tensor runtime separate from `litertlm-android` (APK size + native symbol check), fixed input shapes (rec width 320 requires splitting lines).
- **PaddleOCR-VL-1.5 / 1.8 GGUF** as a "re-read this crop" option: research only, due to speed on mid-range CPUs.

### Phase 7 — Product hardening (in parallel from Phase 3)

- Move strings into resources (the app reads 4+ languages but its UI is hard-coded English). Accessibility pass.
- **Low-memory mode**: choose working resolution (2000 or 2800 px), session-pool byte budget, and layout on/off default from RAM class.
- Save the last `OcrTrace` and error to a local file for bug reports (nothing sent over the network).
- Tests: unit tests for manifest, Range-resume, queue persistence, legacy directory migration, insert-only concurrent-edit acceptance, text recovery after box edits, de-hyphenation/lists/header removal, and `GitHubUpdates` non-interference; device tests for queue, review, and background execution; benchmark as an optional pre-release gate in `build.ps1`.
- Update README, VERIFICATION.md, RELEASE_NOTES.md, and THIRD_PARTY_NOTICES.md (new model licences; remove AGPL-3.0 notice if `pix2text-mfd` is retired).

### Timeline at a glance

| Week | Work |
|------|------|
| 1 | Phase 0 starter baseline (10–15 Honor X9d photos) + detector decision |
| 2 | Phase 1 speed/memory wins |
| 3–5 | Phase 2: candidate spike (`paddle2onnx` `Loop` export first, PyTorch port only if needed; `TeXlet` only if AGPL is accepted), integration, Honor X9d validation |
| 6–7 | Phase 3a: unified pack, legacy migration, resumable downloads, safe hosting, inline setup, single Transcribe button, batch + auto-OCR |
| 8 | Phase 3b: foreground OCR service, persisted drafts, insert-only concurrent accept, post-kill resume |
| 9–10 | Phase 4 review, automatic re-read after box edits, deterministic tidy; MagicOS/phone verification; release candidate |
| later | Phase 5 accuracy items, Phase 6 experiments (Phase 7 hardening runs alongside from week 6) |

About 10 weeks for one developer. Phases 2 and 3a can overlap only if a second person takes one of them.

---

## 8. Test and benchmark plan

- **JVM**: keep the 163+ existing tests green. Add tests for manifest parsing, Range-resume logic, queue persistence, legacy model directory migration, insert-only concurrent-edit acceptance (replace edits still strictly checked), text recovery after box edits, width-capped `mixedRecognitionBatches`, pinned-output CTC parity with the current decoder, safe de-hyphenation / list unescaping / header-footer filtering, and `GitHubUpdates` non-interference.
- **Emulator** (existing Medium Phone AVD, 2048 MB): UI flows for inline setup, auto-OCR after scan, background queue (including verifying low-RAM pool stays within 2 GB AVD), non-blocking review, multi-page accept, and concurrent editing while OCR runs.
- **Phone (Honor X9d / MagicOS)**: benchmark set before and after each phase (timings, peak PSS, CER, formula metric, reading order, thermal/battery on a 20-page batch), **plus** explicit background-survival and post-kill resume tests on MagicOS.
- **Regression rule**: a change ships only if the benchmark shows **no accuracy loss beyond noise** (agree a threshold, e.g. CER +0.2–0.3 pt) and delivers the speed, memory, or step-count goal it claims.

---

## 9. Risks and licences

| Risk | Mitigation |
|------|-----------|
| **Existing `pix2text-mfd` AGPL-3.0 / Ultralytics metadata** (`THIRD_PARTY_NOTICES.md#L34`) | **Never bundle or mirror `mfd-v20240618.onnx`** on GitHub Releases while its license is unresolved; decide at the end of Phase 0 whether Apache-2.0 `PP-DocLayoutV3` replaces it |
| **AGPL-3.0 formula models** (`TeXlet` and `alephpi/Texo`; also avoid DocLayout-YOLO and other Ultralytics-derived models) | Prefer Apache-2.0 (`PP-FormulaNet_plus-S`, PaddlePaddle models). Use `TeXlet` only after an explicit licensing decision |
| **Main-repo GitHub Releases mirror breaks in-app updater** (`GitHubUpdates.kt` parses `/releases/latest`) | Host custom exports and Apache/MIT mirrors in a **separate model repo, prerelease tag, or Hugging Face repo**—never as a normal latest release on `JJTeoh666/photo-to-docs` |
| **Bundled weights bloat APK (~110 MB) and `PhotoToDocs-source.zip`** (`package.ps1` zips all of `app\src`) | Default to downloadable packs; if bundling core models, use a Gradle generated-assets directory outside `app/src` |
| **Warm session pool causes OOM/LMK kills** (~500–800 MB if all 7 sessions stay open) | Enforce a byte budget / LRU or cross-page stage-batching; check `ActivityManager.getMemoryInfo` rather than relying on Android 14+-restricted `onTrimMemory` |
| **Recogniser output copied to the Java heap** (`getFloatBuffer()`, up to ~180 MB per batch; no `largeHeap`) | Width-capped batches + pinned direct output buffer (Phase 1.2) |
| **Android 12–16 `ForegroundServiceStartNotAllowedException`, Android 16 job quotas & MagicOS background killing** | Start the app's own foreground `Service` only from a foreground user action (API 35+ `mediaProcessing`, API 34 `specialUse`); resume after process death as non-foreground one-page WorkManager jobs or on next open; wire `onTimeout`/cancel to `RunOptions.setTerminate(true)`; test on Honor X9d |
| **A new formula model is faster but worse on handwriting** | Phase 2 gate on the handwritten subset; clean `FormulaBackend` abstraction |
| **Self-exported models (KV-cache export, optional graph-argmax) differ from upstream** | Parity tests on benchmark crops; pin SHA-256; record export scripts in `tools/` |
| **XNNPACK, INT8, newer ORT, or cached graphs are unstable on some phones** | Per-model opt-in with automatic CPU fallback; key the offline-mode graph cache by `ORT version + EP set + model SHA-256 + app version` and rebuild it on any load failure; test on Honor X9d |

---

## 10. Decisions needed from you

1. **Licence (`pix2text-mfd` & Phase 2 formula model)**: Is AGPL-3.0 acceptable for the app? If not, Phase 2 uses Apache-2.0 `PP-FormulaNet_plus-S`. Whether Apache-2.0 `PP-DocLayoutV3` replaces `pix2text-mfd` is decided from benchmark data at the end of Phase 0 (`pix2text-mfd` is never mirrored either way).
2. **Custom model hosting / mirror**: Where should self-exported models (Phase 2 KV-cache formula model, optional Phase 1 graph-argmax rec, and Apache/MIT mirrors) be hosted so `GitHubUpdates.kt`'s `/releases/latest` is unaffected? *(Recommended: a separate GitHub model repo, a prerelease tag, or a Hugging Face repo.)*
   - **Decided 14 Dec 2026: Hugging Face.** Self-exported models go to public model repos under the user's account, and the app pins each file to a commit SHA, its size and its SHA-256 (`resolve/<sha>/<file>`, never `main`). The first is [jjteoh01/pix2text-mfr-kv](https://huggingface.co/jjteoh01/pix2text-mfr-kv) (MIT, credits BreezeDeus). The app's GitHub releases are not used for models.
3. **Bundle core OCR in the APK vs one-tap download**: Keep everything in the unified downloadable pack *(recommended: avoids growing the 72.6 MB APK to ~110 MB, avoids mangling math on first scan, and ML Kit already handles 0-tap basic text)*, or bundle ~38 MB via a Gradle generated-assets directory outside `app/src`?
   - **Decided 15 Dec 2026: keep the models as a download**, not bundled in the APK. Nothing is added to `app/src` or the APK.
4. **Device floor**: Minimum RAM to support (decides working resolution, session-pool byte budget, and layout default).
   - **Decided 15 Dec 2026: 4 GB RAM.** Below that, OCR still runs, but without the warm-session pool and without the layout model. A phone sold with 4 GB reports about 3.5–3.8 GB of total memory, so the app draws the line at 3.3 GB (`OCR_RAM_FLOOR_BYTES` in `OcrSessions.kt`; `isLowRamDevice` phones are below it too).
5. **Auto-OCR after Scan**: On by default once offline models are installed?
   - **Decided 15 Dec 2026: on by default once the offline pack is installed**, with a Settings switch (Settings → Offline OCR → Read new scans automatically) to turn it off. Without the pack, Scan shows the one inline setup question instead; it never falls back to text-only OCR.
6. ~~**Pack size**~~ Decided 13 Dec 2026: option (b), PP-DocLayoutV3 optional and off by default (see docs/ocr-baseline.md). The "≈ 143 MB" assumed a 60 MB formula model; with the Phase 2 formula set (117.4 MB, full precision) the default pack is **200.0 MB** (199,962,689 bytes), and the optional layout pack 130.5 MB.

---

## 11. Sources

- PP-OCRv6 blog (tiers, accuracy, timings, languages): <https://huggingface.co/blog/PaddlePaddle/pp-ocrv6> · docs: <http://www.paddleocr.ai/main/en/version3.x/algorithm/PP-OCRv6/PP-OCRv6.html> · paper: <https://arxiv.org/pdf/2606.13108>
- PaddleOCR-VL: 1.5 paper <https://arxiv.org/abs/2601.21957> · llama.cpp support <https://github.com/ggml-org/llama.cpp/pull/18825> · 1.5 GGUF <https://huggingface.co/PaddlePaddle/PaddleOCR-VL-1.5-GGUF> · 1.8 GGUF <https://huggingface.co/PaddlePaddle/PaddleOCR-VL-1.8-GGUF> · edge timings <https://insiderllm.com/guides/paddleocr-vl-local-document-ocr/>
- PP-FormulaNet paper: <https://arxiv.org/abs/2503.18382> · PP-FormulaNet_plus-S: <https://huggingface.co/PaddlePaddle/PP-FormulaNet_plus-S> · CoreML port: <https://huggingface.co/twn39/PP-FormulaNet_plus-S-CoreML>
- Texo (20M formula model, AGPL-3.0): <https://arxiv.org/html/2602.17189> · <https://github.com/alephpi/Texo> · TeXlet (AGPL-3.0-only): <https://huggingface.co/aloudreader/texlet>
- pix2text-mfr (ONNX only, `use_cache=False`): <https://huggingface.co/breezedeus/pix2text-mfr> · TexTeller ONNX: <https://huggingface.co/onnx-community/TexTeller-ONNX>
- KV-cache ONNX decoders (merged decoder layout): <https://huggingface.co/Heliosoph/trocr-base-printed-onnx> · <https://discuss.huggingface.co/t/question-about-the-infernce-flow-for-optimum-exported-decoder-merged-onnx-model/111280>
- Layout models table: <http://www.paddleocr.ai/main/en/version3.x/module_usage/layout_detection.html> · PP-DocLayout paper: <https://arxiv.org/abs/2503.17213> · PP-DocLayoutV3: <https://huggingface.co/PaddlePaddle/PP-DocLayoutV3> · PP-DocLayout-S ONNX export: <https://huggingface.co/stefanj0/PP-DocLayout-S-ONNX> · V3 FP16 ONNX: <https://huggingface.co/stefanj0/PP-DocLayoutV3-FP16-ONNX> · PaddleX paddle2onnx: <https://paddlepaddle.github.io/PaddleX/latest/en/pipeline_deploy/paddle2onnx.html>
- ONNX Runtime: 1.24.1 release notes <https://github.com/microsoft/onnxruntime/releases/tag/v1.24.1> · Maven metadata (`onnxruntime-android` 1.24.1 … 1.32.0) <https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/maven-metadata.xml> · graph optimisations / offline mode <https://onnxruntime.ai/docs/performance/model-optimizations/graph-optimizations.html> · Java API (`getFloatBuffer` heap copy, pinned outputs) <https://github.com/microsoft/onnxruntime/blob/main/java/src/main/java/ai/onnxruntime/OnnxTensor.java>, <https://github.com/microsoft/onnxruntime/blob/main/java/src/main/java/ai/onnxruntime/OrtSession.java> · ORT format <https://onnxruntime.ai/docs/performance/model-optimizations/ort-format-models.html> · mobile tuning <https://onnxruntime.ai/docs/performance/mobile-performance-tuning.html> · XNNPACK/int8 field reports <https://github.com/LPStruiksma/atlas-gallery/pull/691>, <https://github.com/muxable/rtchat/issues/1502>
- LiteRT: PP-OCRv5 LiteRT <https://huggingface.co/litert-community/PP-OCRv5-LiteRT> · NPU docs <https://developers.google.com/edge/litert/next/npu>
- Gemini Nano Prompt API: <https://android-developers.googleblog.com/2025/10/ml-kit-genai-prompt-api-alpha-release.html> · <https://developers.google.com/ml-kit/genai>
- Foreground service types, WorkManager & timeouts: <https://developer.android.com/about/versions/15/changes/foreground-service-types> · <https://developer.android.com/develop/background-work/services/fgs/timeout> · long-running workers (Android 16 job-quota note) <https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running>
- OmniDocBench metrics: <https://raw.githubusercontent.com/opendatalab/OmniDocBench/main/README.md> · <https://benchmarking.nanonets.com/benchmarks/omnidocbench>
- Dewarping: UVDoc <https://arxiv.org/abs/2302.02887> · mobile unwarping (IEEE SPL 2026) <https://signalprocessingsociety.org/publications-resources/ieee-signal-processing-letters/2026/12/mobile-document-image-unwarping-structural-reparameterization-and-monarch-attention>
- Honor X9d specs: <https://m.gsmarena.com/honor_x9d_5g-14176.php>

Third-party numbers above are the authors' own and mostly from other hardware. Phase 0 replaces them with measurements on the Honor X9d.
