# v1.4.1 publication (4 November 2026)

The user authorized GitHub publication of the verified local build. The APK and source archive are published with SHA256SUMS.txt. Earlier “local only” entries below record the state when those checks ran. No source-code behavior changed during release preparation.

# Local verification — PhotoToDocs 1.4.1

Checked on 2 November 2026. This local build adds in-app update downloads and direct Share PDF. No GitHub commit, push, tag or release upload was performed.

- All **82 JVM cases** pass. The **full 40-case Android suite** passes; the final updater refinements also pass all **10 focused update/UI cases**. Build and lint pass with **0 errors, 30 warnings and 1 hint**, primarily dependency/platform recommendations and KTX style suggestions. Evidence: direct-test-build.log (unit results; its initial lint failure was fixed), direct-final-build.log, direct-release-checks.log, direct-full-instrumentation.log and direct-updates-final.log.
- A separate **real DownloadManager integration case** downloaded the public **v1.3.0 APK (52,488,929 bytes)** from GitHub, checked its published checksum and installed signing identity, and correctly rejected it as older than this 1.4.1 build. The installer was never opened. The download and test files were removed afterward. Evidence: direct-real-download.log; the test is opt-in via `-e realUpdateDownload true`.
- Synthetic transfers exercise progress, duplicate-start prevention, cancellation, storage failure, retry and recovery using the same persisted download ID. Tiny test-only signed APKs exercise the real Android archive parser: the newer matching signer is accepted and the foreign signer is rejected. Installer/settings intents are intercepted and cancelled; no fixture replaces the installed app. Tests simulate permission responses through an injected predicate rather than changing live app permissions. Android's permission change can kill the process, so a pending install is persisted and the test recreates the controller before continuing. Cached verified downloads remain installable after a later offline check, and installer-opening failures preserve the verified file.
- All **three direct PDF device cases** pass. Export → Share PDF generates a file and opens the native share chooser without a save dialog. Tests verify MIME type, content URI/read grants, unique files for repeated titles, cancellation cleanup and source preservation. The existing Save PDF print flow, Word/LaTeX exports, diagrams, editor, themes, navigation and account flows pass in the full suite. No real ChatGPT requests or allowance were used.
- The generated **six-page direct-share PDF** was parsed with pypdf and every page rendered with Poppler and visually reviewed. It contains four equation images and one diagram, selectable German/Chinese prose, all 85 table values exactly once, repeated table headings, captions and its final marker. Page margins and paper are white; equations and images are not clipped. Text checks normalize Unicode compatibility glyphs used by Android's CJK font mappings. Evidence: verification/direct-share-sample.pdf and verification/direct-page-*.png.
- PDF sharing uses native PdfDocument/StaticLayout, with one bounded software WebView for KaTeX math. It does not enable whole-document WebView drawing or create a full-document bitmap. Body text remains selectable; equations and diagrams are images. The separate Save PDF workflow retains Android's print layout and options.

The first updater test changed the live install app-op and Android terminated the test process; that test setup was replaced with deterministic permission simulation and intercepted intents. The first direct-PDF text check compared a compatibility CJK glyph without normalization; the visual glyph was correct, and normalized extraction now passes. These were corrected before the final successful runs.

Version **1.4.1 / code 8** retains the established development signer and ARM64 packaging. The phone build is recorded in direct-phone-build.log. Task-owned emulator and build processes are stopped after verification. Install this local APK once to obtain the downloader. Future in-app updates require a newer published release containing PhotoToDocs-debug.apk and SHA256SUMS.txt. A real completed in-place upgrade to a future published version remains a phone/release check; tests deliberately never install fixture APKs. Current public v1.3.0 is correctly treated as older.

---

# Local verification — PhotoToDocs 1.4.0

Checked on 2 November 2026. The latest navigation pass uses the Ocean blue-to-teal gradient in Light, with white icons and a white active circle with blue ink. Dark retains its cool slate capsule and blue-gray surfaces. The dock overlays the full-height notes list, with no painted footer and no input handler in the surrounding gaps. Bottom content padding lets the last row scroll fully above it. Both light gradient endpoints have at least 5.02:1 contrast with white icons. The real Light list and end-of-list screenshots were visually reviewed in verification/floating-notes-{ocean,end}.png. The blue-gray Dark theme, long-note editor fix and existing diagram support are preserved. This update is local only; no GitHub commit, push or release upload was performed.

- All 78 JVM tests and 16 web tests pass. Android lint has no errors (20 warnings and 1 hint, primarily existing dependency/platform recommendations).
- The latest limit/navigation pass reran all 78 JVM cases and 16 targeted Android cases successfully. Boundary checks accept 8,000 source characters and reject 8,001. A synthetic intercepted HTTPS request through the actual ChatGPT provider contains the complete 8,000-character source, with no truncation; no account requests or allowance were used. Pixel and native touch tests verify the gradient, dark slate colors and content/touch visibility through side gaps; real-app checks verify the list extends beneath the dock and the last note is reachable above it. Existing editing, search, selected-text AI, appearance and long-note position checks pass. Evidence: floating-build.log, floating-final-build.log and floating-final-instrumentation.log. The first test pass needed an unmerged accessibility-tree selector for the test's clickable backdrop and had a native typing timeout; the final full 16-case pass succeeds with diagnostic capture enabled and no typing/product-code change. The final lint result is zero errors, 20 warnings and one hint. Phone build evidence is in floating-phone-build.log.
- The long-note editor now keeps a native TextFieldState and explicit scroll state across keyboard-driven layout changes and Edit/Preview visits. A baseline regression check against the previous APK reproduced a viewport reset after Preview (the same tap moved from source offset 1162 to 784); the revised editor passes that check. Fourteen Android checks pass across long-note tapping/native typing, scrolling and reopening the keyboard, selected-text AI dialog behavior, existing editing/Undo/autosave, appearance and diagrams. The initial tap-only checks passed on the previous emulator build, so the phone's exact jump-to-bottom report was not independently reproduced. No forced scrolling to the last line is added. Evidence: editor-before-expanded.log, editor-fix-instrumentation.log and verification/long-note-{keyboard,typing,middle}.png. Screenshots were visually reviewed with the keyboard visible.
- The final note-switch protection also passes all nine long-note/editor checks (editor-final-instrumentation.log). Final build and lint pass with the same zero errors, 20 warnings and one hint. The ARM64 phone build is recorded in editor-phone-build.log. No GitHub upload was performed.
- All 26 Android instrumented cases pass; the final image-proportion changes also pass the three focused diagram/PDF cases. Tests use the installed Android Studio Medium Phone API 36.1 AVD with its unchanged 2048 MB RAM. The full suite covers existing account, editor, theme, update, OCR and export behavior plus the new diagram workflow.
- Diagram tests exercise the review dialog, caption changes, crop boundaries and actual pixels, atomic metadata reopening, preview image decoding, independence from removed photo pages, undo/reinsertion, recropping, Word/LaTeX exports and activity recreation. Stale or rejected proposals create no image assets.
- Synthetic HTTPS responses exercise the actual ChatGPT provider with ordered text/diagram JSON, normalized coordinates, completion markers and image bytes. No real ChatGPT account, credentials or allowance was used. Malformed responses and out-of-range coordinates are rejected.
- Notes search matches title/source and retains the selected tab/query when opening and returning from notes. Existing UI tests cover small viewports, typing and appearance changes.
- The saved five-page Android PDF contains an actual embedded diagram image. PdfRenderer pixel checks verify the red fixture in the file, while dark-mode paper remains white. The final diagram page was also rendered with Poppler and visually inspected. Crop and Notes UI screenshots are stored in verification/.
- Word export tests validate all package XML, drawing relationships, reading order and embedded media bytes. LaTeX ZIP tests validate main.tex and referenced image files. A desktop Word application and a LaTeX compiler were not run.

During testing, Chrome's initial setup initially blocked the browser callback test, and the AVD's software graphics renderer produced black screenshots. Account-free browser setup and a cold boot with host graphics resolved those test-environment problems. The crop test waits for its photo-loading-dependent Save crop button before clicking it. The dialog now reports photo decoding failures explicitly. Preview checks include visible image bounds and matching natural aspect ratio, in addition to successful decoding; sizing uses registered image dimensions rather than viewport-height units. Task-owned emulators and build daemons are stopped after final packaging.

Remaining phone checks: try real ChatGPT transcription on your own diagrams and verify boundaries/reading order with the selected model. Model accuracy and account-specific vision support are not established by synthetic responses. Local AI diagram detection is not included; manual diagram selection and saved previews/exports work offline. Diagrams remain raster crops, not editable vector objects. Install the local APK over the existing app to retain notes and sign-in.

---

# Verification — PhotoToDocs 1.3.0

Checked on 29 October 2026. Release version 1.3.0 packages the verified development APK as `PhotoToDocs-debug.apk` with the accompanying source archive and checksums.

## 1.3.0 PDF export and notification removal

The final debug APK, instrumentation APK, all 68 JVM cases, and lint pass. Lint reports 0 errors, 19 warnings, and 1 hint. The working ChatGPT response-format fix is preserved; no real account requests or token inspection were used for this change.

The APK manifest reports version 1.3.0 / code 6. Its signing certificate matches the established development signer, so it can update the existing installation. The task-owned emulator was stopped after verification; no project Gradle/compiler Java processes remained.

The new Android device test exercises Export → Save PDF, explicitly chooses Android's Save as PDF destination, cancels the first attempt, retries, and saves through DocumentsUI. The note source stays unchanged. In Graphite Dark, the resulting five-page PDF has white paper, nonblank pages, and its original title and source content. The test cleans up only its own note and restores the previous theme.

The app-generated `verification/sample.pdf` was pulled from the emulator, parsed with pypdf/pdfplumber, and rendered with Poppler. All five rendered pages were visually inspected. The document includes fractions, radicals, integrals/sums, a matrix, aligned equations, a long equation scaled to the available width, a table, accented/Chinese text, and visible TeX for an invalid equation. All 28 prose sections and the final marker survived extraction; text remains within the printable margins. PDF extraction checks normalize Unicode ligatures and compatibility glyphs.

The save destination resets initial print margins on this installed image. The exporter applies at least 18 mm margins on every layout and uses a consistent 72 DPI PDF coordinate system; the vector text/math remain scalable. This avoids the clipped layout observed with this WebView's printer-resolution margin handling. Rendering waits for the offline scripts and fonts; cancellation and completion release its temporary WebView. No network requests are needed for the export.

Removed the application's SnackbarHost and routine notices for photo import, accepted AI changes, saved exports, and cancelled tasks. Important recovery errors retain the existing error dialog; progress remains in the existing busy banner. The photo pipeline test no longer calls the removed notification method.

All 12 additional Android regression cases pass: offline equation/Word/LaTeX conversion, native typing, undo, preview, autosave and reopening, search/tabs, settings, basic photo import/crop/rotate/OCR/acceptance, and all three appearance cases. Together with the new PDF case, 13 device tests pass on the existing Studio AVD at its unchanged 2048 MB RAM setting.

Logs: `pdf-final-build.log`, `verification/pdf-device-test.log`, and `verification/pdf-regression-tests.log`. The sections below record the earlier 1.2.x work unless explicitly marked as rerun.

## 1.2.1 response-format check

The phone screenshot establishes that the 1.2.0 app rejected a successful HTTP response at its strict stream content-type check. It does not show the actual status code, content type, response body, or request ID. The user reports the same failure on Wi-Fi and mobile data. No developer access to their account tokens or server response was obtained.

The hotfix checks media types case-insensitively, detects valid event streams with missing/incorrect content types, and accepts only completed Responses objects/events from JSON replies. It retains the document completion marker requirement. Error responses keep their known error code and show safe HTTP/type/request-ID metadata; raw body content is not shown. There are no automatic retries or model/billing fallbacks.

The hotfix build, all 68 JVM tests, and lint pass. Ten new tests reproduce mixed-case, missing and mislabelled stream headers, completed JSON, incomplete JSON rejection, HTTP-200 JSON errors, HTML replies, detail-only admission errors, unrelated JSON, and stream failure diagnostics. Privacy assertions verify that arbitrary response-body content is not echoed in errors. The focused Android provider test passes on the Studio emulator: it sends the actual prepared JPEG, reads streamed photo output and completed JSON editing output, retains the completion marker requirement, and leaves the original photo unchanged. Responses/credentials are synthetic. Logs: `response-fix-build.log`, `response-fix-test-build.log`, and `verification/response-fix-device-test.log`.

The remaining sections record the earlier 1.2.0 feature verification unless explicitly marked as a hotfix rerun.

## Completed

| Check | Result |
| --- | --- |
| Android debug APK and instrumentation APK | Build passed |
| Kotlin/JVM unit tests | 68 passed for 1.2.1 |
| Offline equation-conversion Node tests | 14 passed |
| Android emulator instrumentation | 23 cases passed across regression and focused OAuth runs |
| Public GitHub update check | Live check on the emulator read the public release without credentials |
| APK update signing | Final v1.2.0 package checked against the established development signer |
| Android lint | 0 errors; remaining warnings concern pinned dependency versions, the ARM64-only target, and minor style suggestions |
| Actual Microsoft Word compatibility | Opened app-generated DOCX, edited text/equation formatting, saved, reopened; all 7 equation objects and their text survived |
| Actual LaTeX compilation | Representative app-generated `.tex` compiled successfully with pdfLaTeX |
| Visual review | Library/editor/preview screenshots and Word/LaTeX rendered pages inspected |

The emulator was the installed Medium Phone API 36.1 image (x86_64 with ARM64 translation), run in read-only mode. The shipped ARM64 APK was installed and launched successfully.

The existing emulator regression tests cover:

- Actual bundled WebView equation conversion and invalid-equation fallback.
- Representative native exports with fractions, radicals, powers, integrals/sums, matrices, aligned equations, and editable tables.
- Source editing, preview, disk autosave, reopening, and activity recreation.
- Rapid native key input preserving every character in the editor and saved file; undo and missing-model guidance while preserving manual editing.
- Library search by title and source, empty search results, selected tab semantics, and editing preserved across Preview/Photos/Edit. Preview verification waits for actual visible text, KaTeX output, and loaded fonts.
- A generated printed photo imported through the app, cropped, rotated, recognized by bundled ML Kit, reviewed as a proposal, accepted, and persisted to disk. Its uncropped original stayed unchanged.
- Appearance switching to Ocean Light and Graphite Dark, exact rendered canvas colors, saved preference on disk, activity recreation, System behavior, and actual WebView preview recoloring without changing the source.
- Settings navigation, installed-version display, Check for updates, busy-state duplicate prevention, available-update download actions, and retry/browser actions after failure.

Unit tests also cover stale AI proposals, atomic JSON persistence, delayed saves, damaged note recovery, XML/LaTeX escaping, malformed formulas, model HTTP range validation, incomplete AI output, and editing input limits.

Update tests cover numeric version comparison (including 1.10 versus 1.9), equal/older releases, draft/incomplete releases, unexpected links, offline errors, bad JSON, and GitHub rate limits. The Word/LaTeX compatibility checks below were performed on the unchanged export pipeline when v1.0.0 was built.

A real Word round trip caught an upstream converter bug that discarded an equality sign. The app now normalizes Word equation runs, validates symbol preservation, creates growing matrix delimiters, and retains unsupported math as visible editable TeX. Regression tests and the final Word round trip pass.

## UI verification

The broad viewport, font-size, and keyboard checks below were performed for the v1.1 workspace refresh. The new v1.2 connection card was separately reviewed at the emulator's normal phone viewport in Ocean Light and Graphite Dark.

Reviewed the library, editor, rendered preview, and Settings in light and dark themes. Ocean and Graphite foreground/background checks passed the 4.5:1 AA threshold, including text on the gradient endpoints. The selected Figma palettes have minimum checked ratios of 5.02:1 (Ocean) and 5.94:1 (Graphite). Controls use 48dp targets and native selected/disabled semantics; formatting icons have accessible names and Settings details announce expanded/collapsed state.

Checked a 375dp small-phone viewport, the emulator's normal 411dp viewport, and 800dp tablet portrait/landscape layouts. Tested system font scaling at 2.0 and all three Android animation scales at zero. Flow rows wrap actions and text; documents remain reachable by scrolling. In short landscape layouts, views/formatting use a menu. With the keyboard leaving less than 160dp of space, the text editor uses the available area; hiding the keyboard restores the controls. This typing case was checked visually after a toolbar-height issue was found and fixed.

The saved Appearance choice controls the app and Android system bar icon contrast. Preview follows the app theme colors and the system font scale, with a 65-character reading measure. The export pipeline itself is unchanged. Physical TalkBack exploration and phone keyboard variants have not been exhaustively tested.

## ChatGPT verification

New JVM tests exercise the RFC PKCE vector, first/returning registration URLs, callback state/client validation, declined consent, catalog parsing, eligibility/usage distinctions, JWT signatures/issuer/audience/nonce/expiry, rotating refresh serialization, cancellation during token commit, account separation, expired-session recovery, supported inference request fields, and offline disconnect. Stream tests cover multiline/CRLF events, visible text versus reasoning, canonical completion, late failure, interrupted streams, and the separate document completion marker.

Android checks exercise a real Chrome callback to the app's `127.0.0.1` listener, rejection of a forged state before a valid callback, Keystore-encrypted persistence/reopening, explicit provider persistence, and missing cloud connection preserving the note. Synthetic transport tests exercise the real photo/text provider and inline JPEG payload without contacting OpenAI or loading local weights.

The broad run passed the sixteen existing document/UI regression cases and six OAuth cases. The remaining browser lifecycle case caught a callback-socket cancellation error, which was corrected. All seven OAuth cases then passed together on the final APK, including returning from Chrome, activity recreation with the same ViewModel, and cancellation. Together with 58 JVM and 14 Node tests, this covers 95 passing automated cases. Raw logs are `verification/oauth-final-tests.log`, `verification/oauth-focused-tests.log`, `oauth-build.log`, and `verification/oauth-node-tests.log`; earlier failed diagnostic runs are retained for context.

A manual tap on Continue with ChatGPT reached OpenAI's actual browser sign-in page. No credentials were entered and no account authorization was completed. Public OIDC discovery was read successfully and matched the documented issuer, endpoints, JWKS location, and RS256 algorithm. **This does not verify this user's eligibility.** The app's Test connection must complete a real inference after their consent.

The app's global cleartext prohibition is unchanged. Only the native callback listener accepts HTTP, bound to loopback. Authorization transactions remain in memory; process termination discards them and requires fresh sign-in. Token records stay under encrypted non-backup storage, and no desktop Codex credentials were accessed.

`dist/examples/` contains files generated by the actual Android export pipeline. `dist/screenshots/` contains development emulator screenshots. Raw build/test logs and visual fixtures are in the ignored `verification/` directory and root `.log` files.

## Requires your phone

The Gemma model weights were **not downloaded or executed during development**. The app uses the real LiteRT-LM SDK, but model accuracy, generation speed, peak RAM use, and GPU/CPU fallback still require testing on your particular ARM64 phone. No physical phone was connected.

On first use, install the APK, download/import the pinned 2.59 GB model in Settings → Local AI, and try a clear photo with one simple equation. Then try a short selected-text AI edit. Review both suggestions before accepting them. After installation, turn off the network to confirm the complete local workflow on your device.

Camera capture through your installed camera app, external file-picker destinations, and Android's share sheet should also receive a quick device check. Emulator tests exercise actual photo processing and native exports but do not control third-party camera/storage apps.

The live multi-gigabyte transfer, interrupted transfer recovery on a phone, low-storage behavior, and memory-pressure behavior have defensive code and unit-tested protocol checks; they were not stress-tested with the full model. Handwriting and complex page layouts need manual review.

## Local text-size correction (3 November 2026)

Added per-note 10–18 pt typography, backward-compatible storage, Preview controls and export propagation. Added narrow-screen wide-table scrolling; raw LaTeX text-size commands are unsupported in Markdown prose, and AI instructions now state the supported format. See text-size test/build logs for final validation. Kept local, no GitHub upload.

Sizing validation completed: 85 JVM cases and 16 JavaScript cases passed; lint reported zero errors. An 11-case Android run passed, followed by a 2-case focused run after correcting the German test fixture and adding exported-diagram measurement (12 distinct Android cases across the runs). Checked real selectable PDF body text at exactly 10 and 12 pt with pypdf. Rasterized PDF diagrams measured 50% and 100% of the A4 text width, centered and with the original 1.8 aspect ratio. Preview controls/table screenshots were inspected; original note source and image bytes stay unchanged. Tests also cover width persistence through recropping and reopening, backward-compatible storage, Word drawing extents and LaTeX width propagation. The final phone APK is ARM64, signed with the existing development certificate. Emulator started for this task was closed after testing.
