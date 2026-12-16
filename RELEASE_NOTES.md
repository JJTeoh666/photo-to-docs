# 1.8.0 — Faster, one-tap offline OCR

- **About 3× faster offline OCR.** A key/value-cache version of the Pix2Text equation decoder gives exactly the same LaTeX without re-reading every earlier token. On the Honor X9d an average page without page layout went from 17.2 s to 5.5 s, with the same or better accuracy.
- **Fewer runaway equations.** The decoder stops when it starts repeating itself and marks the equation for review; huge or runaway boxes are no longer retried with a wider crop.
- **One Offline OCR pack (200 MB).** Text, equation detection, equation recognition and page orientation download together, with one progress bar and one Remove. Downloads resume after a dropped connection or restart and are checked against pinned SHA-256 hashes.
- **Set up from the first scan.** The first time a page needs offline reading, the app asks once (size, Wi-Fi recommended, OK) and reads the page when the download finishes. Scan → text in the note takes 4 taps.
- **Upgrading from 1.7.0 keeps your models.** They are moved into the new pack; only the missing pieces (at most the 6.8 MB orientation model and the 29.9 MB faster decoder) are offered as an update.
- **New scans are read automatically** (Settings → Offline OCR → Read new scans automatically). Each photo has one **Transcribe** button that remembers your mode, plus **More**, and **Transcribe all pages offline** reviews pages one after another.
- **Reading continues in the background** with a progress notification and Cancel, and you can keep editing the note meanwhile. The queue survives the app being closed and resumes where it stopped. Honor/Huawei phones show a one-time hint for the Launch setting needed to keep reading with the screen off.
- **Page layout is optional and off by default** (separate 130.5 MB download). Phones with less than 4 GB of memory read pages without it.
- Lower peak memory (about 600 MB instead of 733 MB with page layout), ONNX Runtime 1.32.0, a stall watchdog instead of a fixed time limit, and a **Last offline OCR run** report in Settings → App details for bug reports (kept on the phone).
- Known limit: an equation left unresolved still has to be fixed or turned into an image before Accept. A review that never blocks Accept is planned next.

# Unreleased — Google Gemini provider (local)

- New AI provider: **Gemini**, using your own Google AI Studio API key for Photo to document and Edit with AI. The key is checked before it is saved, stored encrypted on the phone, and sent only in a request header.
- Model list loaded from Google (fast Flash default); clear errors for rejected, leaked, rate-limited or out-of-quota keys; cut-short replies never replace a note.
- ChatGPT and Gemini now share the same prompts. Diagram detection stays with ChatGPT or Qwen.
- Nothing uploaded or released; version stays 1.7.0.

# Unreleased — Offline OCR accuracy and page layout (local)

- Fix dark-desk photos being inverted; even out uneven lighting; straighten slanted lines; mask equations with paper colour; add margins to equation crops; retry unbalanced LaTeX once with a wider crop.
- Outline uncertain text lines in amber and list them in the review.
- Check model files once per app session instead of every scan; recognise text lines in batches; use up to 4 threads.
- Optional Page layout download (137 MB, Apache-2.0): auto-upright photos, headings, column reading order, figure/chart/table crops.
- Kept the current formula model after comparing Pix2Text MFR 1.5; XNNPACK left off after it crashed ONNX Runtime.
- Nothing uploaded or released; version stays 1.7.0.

# Unreleased — Better offline transcription (local)

- Scan page uses the on-device document scanner (edge detection, perspective correction, shadow clean-up, up to 20 pages), falling back to the camera while its module installs or without Google Play services.
- Offline mixed-page OCR joins wrapped lines into paragraphs using page geometry instead of making every line a paragraph.
- New Tidy with local AI in Review transcription: text-only clean-up by the installed Qwen/Gemma model in small parts, accepted per part only when equations, diagram references and nearly all words are preserved; Undo tidy available.
- Nothing uploaded or released; version stays 1.7.0.
# 1.7.0 — Mixed text and equation OCR (local)

- Add optional offline PP-OCRv6 Small text recognition plus equation-region detection, reusing installed Formula OCR. Additional model download is 75,763,693 bytes; combined model storage is about 194 MB.
- Separate words from inline/display equations, recognise each with its dedicated model, and merge by reading order without loading a chat model.
- Add numbered equation review boxes, one-pixel crop adjustment, add/remove, inline placement, manual LaTeX, image fallback, retry and editable transcription before acceptance.
- Reuse formula sessions across each page; preserve original photos and revision-check all accepted changes. Cancel and bounded inference stages retain completed draft results.
- Preserve surrounding prose beside tall inline fractions, escape literal OCR formatting/currency, and use Chinese-aware LaTeX exports.
- Keep all work local; no GitHub release uploaded. Honor X9D speed/memory, dense/curved layouts and broad handwriting quality still need phone trials.

# 1.6.0 — Formula OCR and last-page shortcuts (local)

- Add optional offline Pix2Text MFR formula-to-LaTeX recognition (118 MB), independent of the selected AI provider. Crop to one equation, recognise in Photos, review, then accept into the note.
- Verify pinned model downloads; keep existing notes and other models separate. Formula OCR cannot edit prose or detect diagrams.
- Add accessible themed floating buttons that jump to the last photo/diagram. Preserve separate tab positions and leave clearance below the final item.
- Local APK and source only; no GitHub upload has been authorised.

# PhotoToDocs 1.5.2 — Qwen short-reply correction (local)

- Accept complete Qwen JSON replies without requiring an extra end-of-document marker. Short equation transcriptions can reach the existing review screen instead of falsely reporting an unfinished draft.
- Use JSON-only Qwen photo responses and a document-string envelope for Qwen text edits. Finish once the expected JSON object is complete.
- Preserve LaTeX escapes, note whitespace and diagram references. Reject truncated/wrong-shaped JSON and trailing garbage; notes change only after review/acceptance.
- Report genuine response-format failures accurately. Preserve the v1.5.1 worker reset, acceleration and timeouts, and the existing Gemma/ChatGPT checks.
- Reuse the installed model files. No additional model download is required.

The Honor screenshot confirms the earlier worker reached generation. The exact returned model text was not available; regression checks exercise representative short equation responses with and without markers. Retesting the same photo on the phone is still needed. This build remains local.

# PhotoToDocs 1.5.1 — Qwen photo-reading fix (local)

- Use GPU image encoding on Qualcomm phones with a CPU text decoder capped at four threads. Other devices keep CPU vision; explicit accelerator-load errors can retry in a fresh CPU worker.
- Isolate Qwen in a private per-request worker process. Cancel, native errors and timeouts reset that worker without closing notes or keeping a stalled native session alive.
- Show checking/loading/reading/writing stages with elapsed time and generated-character counts instead of an unchanged Reading page label.
- Bound native loading, first-output waiting, output stalls and total request time. Finish when the full document marker arrives even if a native terminal callback does not follow.
- Bound preliminary OCR work and preserve the note on all failures. Existing Qwen downloads and Gemma remain compatible.

The Honor X9D symptom was reported by the user; physical-phone performance is still awaiting confirmation. This build remains local; no GitHub upload was performed.

# PhotoToDocs 1.5.0 — Qwen local preview

- Optional Qwen3.5 2B Vision and 0.8B Vision alongside Gemma: offline text editing, photographed notes/equations, and reviewable diagram detection.
- Local-model selection, independent downloads/imports and removal; pinned checksums and safe download resumption. Existing Gemma files and partial downloads remain compatible.
- CPU Qwen execution with one fresh engine per request; free-memory checks and a shorter-context guard preserve notes on failures.
- Aspect-preserving square photo preparation with diagram coordinates mapped back to original pages. Original images remain unchanged.
- Model weights are separate downloads, excluded from APK/source. Actual inference quality and performance still require a physical ARM64 phone test.

This build stays local. Nothing has been uploaded to GitHub for v1.5.0.

# PhotoToDocs 1.4.1 — Notes, diagrams and in-app updates

- Browse all notes on the Notes page and search titles and content.
- Detect diagrams with ChatGPT or crop them manually offline. Review regions and captions before accepting; diagrams stay available after removing source photos.
- Resize each diagram to 20–100% of page width while keeping its proportions. Preview, PDF, Word and LaTeX use the saved size, including after recropping.
- Choose document text size in Preview using A− / A+ (10–18 pt). The choice saves with each note and applies to exports. Wide preview tables scroll sideways to keep words readable.
- Share PDF directly beside Share Word. Normal PDF text is selectable; equations and diagrams are rendered images. Save PDF remains available through Android's print workflow.
- Download future updates in Settings with progress, cancellation and retry. Downloads recover after reopening; verified APKs open Android's installation confirmation.
- Validate update checksum, package, signing certificate, Android requirement and newer version before installation.
- AI edits accept up to 8,000 source characters. Long-note editing preserves the cursor and scroll position when opening the keyboard or returning from Preview.
- Updated floating navigation, Ocean gradient in Light, blue-gray colors in Dark, and transparent space around the navigation capsule.
- Word embeds diagrams; LaTeX exports with diagrams include a ZIP containing the TEX source and image files.

## Install or update

Download **PhotoToDocs-debug.apk** and install over your current app. The signing certificate is unchanged, preserving notes and settings. This development-signed build supports Android 8+ on ARM64 phones. Install this version once manually to gain in-app downloads of future newer published versions. Android still asks you to approve installation.

Previously generated raw `\small` text is not a formatting instruction in Markdown prose: delete that line in Edit and use Preview → Text size.

Diagram detection accuracy depends on the chosen model and photo. Crops are raster images; labels and shapes inside them are not editable vectors. Local AI supports manual cropping; automatic diagram detection uses ChatGPT.

## Validation

85 JVM tests and 16 JavaScript tests passed; lint reported zero errors. Android Studio emulator runs passed 12 distinct cases covering appearance, sizes, diagrams, PDF saving/sharing and persistence. Exported PDF body text was checked at 10 and 12 pt; rendered diagram width, centering and proportions were measured at 50% and 100%. Earlier updater checks include a real Android DownloadManager download and downgrade rejection. See VERIFICATION.md for details and remaining phone checks.

# PhotoToDocs 1.3.0 — PDF export and ChatGPT

Export formatted notes as PDF and edit without the bottom snackbar notifications. This release also includes Sign in with ChatGPT and the response-format fix confirmed working on the user's phone.

## PDF and quieter editing

- Export → Save PDF (.pdf) opens Android's print screen. Select Save as PDF and choose where to save it.
- Offline PDF pages include the note title, formatted text, equations, lists, and tables. They use white pages in either app theme and default to A4 with 18 mm margins.
- Paper/orientation changes trigger a fresh layout. Long display equations scale to the printable width. Invalid equations stay visible as marked TeX.
- Cancelling a PDF export preserves the note; exporting again starts a new print session.
- Removed bottom messages after photo import, applying AI changes, saving exports, and cancelling tasks. Progress and actionable errors remain visible in their existing locations.

## ChatGPT response-format fix

- Fixes the generic "ChatGPT did not return a response stream" failure for valid responses with different header casing, missing/mislabelled stream headers, or completed JSON Responses objects.
- Still rejects incomplete JSON results, interrupted streams, server errors, and HTML/web pages. It sends no automatic retry or alternate model request.
- Unexpected replies now include safe HTTP status, content type, body-shape category, and an available request ID. Raw response bodies, tokens, and account details are not included in diagnostics.
- Preserves existing account connections when updating. If an earlier build showed a connection error, tap Test connection again after installing this version.

## Sign in with ChatGPT

- Continue with ChatGPT opens OpenAI sign-in in your phone's browser, with PKCE and a loopback-only callback.
- Credentials are encrypted using Android Keystore and excluded from backups and source packages.
- Add/switch account registrations, load account-specific models, reconnect, manage usage, and disconnect.
- Test connection completes a small AI request and records the model/time; sign-in alone is not presented as verified eligibility.
- Settings → AI provider explicitly selects Local AI or ChatGPT. Signing in does not switch providers automatically.
- ChatGPT handles photos and selected-text/whole-note edits without installing Gemma. Submitted content is sent to OpenAI; local AI remains available offline.
- Responses stream as reviewable drafts. Interrupted/incomplete responses and stale edits cannot overwrite a saved note.
- Preserves Ocean Light, Graphite Dark, manual editing, OCR, previews, and native Word/LaTeX exports.

## Install

Download **PhotoToDocs-debug.apk** below and install it over your existing app. It uses the same signing key as v1.0.0/v1.0.1, preserving saved notes and the downloaded model. Allow installation from your file manager if Android prompts you. This is a development-signed APK for personal use, targeting **Android 8+ on ARM64 phones**; 8 GB or more RAM is recommended.

For ChatGPT, open **Settings → Continue with ChatGPT**, complete browser consent, return to the app, choose a model, and tap **Test connection**. Then explicitly select **ChatGPT** as the provider. Eligible account access is determined by OpenAI; no real account login or cloud inference was performed during development. The test uses a small amount of your plan allowance.

For offline AI, open **Settings → Local AI** to download/import the approximately **2.59 GB Gemma 4 E2B model**. Allow around 3 GB of free storage plus space for photos. Model weights are separate from the APK. Local AI needs no account or API key.

## Included

- Camera/gallery import, page ordering, crop, rotation, and original-photo comparison.
- Bundled printed-text OCR, immediately available without downloading the AI model.
- Local AI photo transcription and selected-text/document editing with reviewable suggestions.
- Manual Markdown/LaTeX editing, preview, undo, revision protection, and local autosave.
- Offline PDF exports, genuine Word `.docx` files with editable text, tables, and native equations, plus standalone `.tex` exports.
- Exact editable TeX retained when an equation cannot be converted safely to Word.

## Downloads

- **PhotoToDocs-debug.apk** — installable Android app.
- **PhotoToDocs-source.zip** — source code and bundled third-party source/notices, excluding signing keys and build caches.
- **SHA256SUMS.txt** — SHA-256 checksums for the APK and source archive.
- **README.md** — setup, usage, and build instructions.
- **VERIFICATION.md** — completed checks and phone-specific checks still required.
- **THIRD_PARTY_NOTICES.md** — dependency notices.

## Verification and limitations

**68 JVM tests and 13 Android device tests pass**, with **0 lint errors**. The PDF test saves a five-page document through Android's file picker, checks cancellation and source preservation, and verifies white pages in dark mode. The generated PDF was also rendered and visually reviewed; equations, tables, Chinese text, and all 28 prose sections remained within its margins. Regression checks cover editing, photo import/OCR, themes, and Word/LaTeX exports. See **VERIFICATION.md** for details and earlier ChatGPT checks.

Cloud inference tests use synthetic responses. Eligibility and model quality depend on your phone/account; development did not access your phone's credentials or complete a real model request.

Gemma inference, full model transfer/resumption, memory use, and GPU/CPU fallback still require testing on your physical phone. No physical phone was connected during development. Handwriting, difficult equations, and complex page layouts require manual review. This version edits notes created in the app; importing existing Word files or complete LaTeX projects is outside this release.
