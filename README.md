# PhotoToDocs

A personal Android app for turning photographed study notes into documents you can edit yourself, with local Gemma or Qwen, with dedicated offline text/formula OCR, or with your ChatGPT plan, then export as PDF (`.pdf`), Word (`.docx`), or LaTeX (`.tex`).

Local version **1.7.0** adds **Text + formulas · offline**: equation detection, PP-OCRv6 Small printed/handwritten text recognition, cropped equation recognition and an editable transcription review. Version **1.6.0** added single-equation Formula OCR and floating last-page buttons in Photos and Diagrams. Previous version **1.5.2** fixes short Qwen replies being rejected because they lacked a custom ending marker. Version **1.5.1** fixed Qwen photo reading stalls and added a separate cancellable AI worker, timed processing stages and Qualcomm image acceleration. Version **1.5.0** added Qwen3.5 2B Vision and 0.8B Vision for offline photo transcription, text edits and diagram proposals. It includes a persistent local-model selector, separate resumable model downloads/imports, and preserves existing Gemma installations. The latest published GitHub release remains v1.4.1 until another upload is authorized.

Download the APK and source archive from [GitHub Releases](https://github.com/JJTeoh666/photo-to-docs/releases/latest). The repository and release downloads are public.

## Install and use

1. Download `PhotoToDocs-debug.apk` from [Releases](https://github.com/JJTeoh666/photo-to-docs/releases/latest), or copy the local `dist/PhotoToDocs-debug.apk` to your Android phone, then open it. Allow installation from that file manager when Android asks. This is a development-signed APK for personal use.
2. Choose an AI provider in **Settings → AI provider**. For ChatGPT, follow the sign-in instructions below; no Gemma download is needed. For local AI, scroll to **Local AI**, choose **Qwen3.5 2B Vision** (about **3.15 GB**), **Qwen3.5 0.8B Vision** (about **1.30 GB**), or the existing **Gemma 4 E2B** (**2.59 GB**), then download/import the selected model. Use Wi-Fi and keep the app open while downloading; interrupted downloads can resume. Allow the selected download size plus at least 256 MB of spare storage, with additional space for photos.
3. Choose **Take photo** or **Gallery**. On **Photos**, arrange pages and crop or rotate each photo if needed.
4. Choose **AI: text + math** to transcribe text and equations. **Basic text** works immediately using bundled ML Kit and is intended for printed text; it does not reconstruct mathematical layout.
5. Review the suggestion and accept it. Compare equations with the uncropped photo. Recognition can make mistakes, especially with handwriting, blur, small symbols, or complex layouts.
6. Use **AI edit** to request changes. Use **Edit** for Markdown and LaTeX source and **Preview** to see formatted text and equations. Notes save automatically to the phone. Select a passage before requesting an AI edit, or edit the whole note. Each request currently accepts up to 8,000 source characters and an 800-character instruction.
7. Use **Export → Share PDF** to generate a PDF and open the share menu directly. **Save PDF (.pdf)** still opens Android's print screen: choose **Save as PDF** and a destination. Word and LaTeX can also be saved or shared from Export. Reopen saved notes in the app to continue editing them.

With Gemma installed and Local AI selected, photo transcription and AI edits work offline without a login. ChatGPT requires internet and your browser sign-in. Basic OCR, manual editing, previews, and exports work without either AI connection. This build targets ARM64 phones with Android 8 or newer; 8 GB or more RAM is recommended for Gemma. Its GPU failure triggers a CPU retry. Selecting ChatGPT releases an idle local engine without deleting its model.

## Mixed text and equations without a chat model

1. **Scan** a page. The first time, the app asks once: **Set up offline reading** (a one-time **200 MB** download, Wi-Fi recommended). Tap **OK**: the **Offline OCR** pack downloads in the background (it resumes after a dropped connection or a restart, with progress in a notification and in the app) and the scanned pages are read as soon as it finishes. **Settings → Offline OCR** has the same pack with one progress bar and one **Remove**. Storage size is not peak RAM.
2. After a Scan, new pages are read by themselves (turn this off in **Settings → Offline OCR → Read new scans automatically**). In a note’s **Photos** tab, each page has one **Transcribe** button, which uses the last mode you chose; **More** has AI text + math, Basic text, Formula → LaTeX, Find diagrams and Select diagram. **Transcribe all pages offline** reads every page, one review after another. Offline reading uses neither the selected chat model nor a ChatGPT account.
3. In **Review transcription**, compare the numbered equation boxes with the photo. Select a box to adjust its edges, inline placement or LaTeX; add missed equations or remove false detections. Choose **Update recognition** after changing boxes. Unchanged equation results are reused; surrounding prose is reread to avoid keeping obsolete equation masks.
4. Unfinished equations can be retried, corrected manually or kept as a photo crop. Inspect the editable transcription, then choose **Accept transcription**. Until acceptance the saved note is unchanged. If you edit the merged text, rebuilding recognition asks before replacing those edits.
5. Export with the existing PDF, Word or LaTeX controls. Chinese LaTeX exports use `ctexart` and should be compiled with XeLaTeX with ctex/Fandol fonts installed. Word and PDF are generated directly on Android.

English, German, Malay and Chinese share one compact text recogniser. Printed and handwritten content use the same pipeline; handwriting quality varies. German/Malay photo handwriting has not yet been evaluated. Review every equation and compare small symbols with the photo. Detection uses upright, axis-aligned text regions: strong skew, curved writing, dense tables, unusual columns and diagram labels can need manual correction. This mode transcribes; use the separate AI editor for rewriting or solving questions.

Processing runs one page and one crop at a time, with two CPU inference threads. Progress identifies text/equation stages and Cancel interrupts active inference. Completed draft regions remain reviewable after cancellation; update recognition before accepting an incomplete draft. Missing, damaged or timed-out regions are reported rather than guessed. Failed whole-page detection may require retrying or using the single-equation/basic-text actions. The ordinary **Basic text** action and other AI providers remain available. Models are optional separate downloads, never embedded in the APK/source archive.

## Better offline results (local, unreleased)

- **Scan page** replaces Take photo. It opens Google Play services' on-device document scanner: it finds the page edges, straightens perspective, offers shadow/stain clean-up, and can scan up to 20 pages in one go, each added as a photo. Gallery images can also be imported inside the scanner. The scanner module is installed by Google Play services. If it isn't on the phone yet, the app requests it in the background and opens the plain camera that time; phones without Google Play services always use the camera.
- **Paragraphs from offline OCR.** Text + formulas · offline no longer turns every printed line into its own paragraph. Wrapped lines are joined when the page geometry shows they continue the same paragraph: the line above reaches the right margin, the next line follows closely at the same size and left edge, and neither is an equation, a list item or a line ending with a colon. Anything uncertain stays separate.
- **Tidy with local AI** (in Review transcription) sends only the OCR text, never the photo, to your installed Qwen or Gemma model in parts of up to 1,200 bytes. The model joins broken sentences, marks headings and formats lists. A part is used only if every equation and diagram reference is identical and at least 85% of the original words survive with little added; otherwise that part stays as OCR read it. The result stays editable, **Undo tidy** restores the OCR text, and your note changes only after **Accept transcription**. This works with either AI provider selected, but it needs a downloaded local model and an ARM64 phone.

Why not tile the photo for Qwen instead? Qwen gets one padded 512×512 image, so the page width always maps to 512 pixels. Strips across the full width would be at most about 1.4× sharper on a portrait page and need one model run each. Reading with OCR at full resolution and letting Qwen tidy only the text avoids that limit.

## Offline OCR accuracy update (local, unreleased)

These changes apply to **Text + formulas · offline**:

- **Pages on a dark desk are no longer inverted.** The app now decides whether a page is light-on-dark from the middle of the photo, not its outer edge.
- **Uneven lighting is evened out.** When the brightness of the paper varies across the page (shadows, a dim corner), the app divides out a smooth paper estimate before reading. Evenly lit pages, such as scanner output, are left unchanged.
- **Slanted lines are straightened.** Text lines more than 2.5° off horizontal are cut out along their own angle. Close lines are less likely to merge (PaddleOCR's default detector thresholds: 0.3, 0.5 and 1.5 unclip).
- **Cleaner equation masking and crops.** Equations are hidden from the text reader with the surrounding paper colour instead of pure white, and equation crops get a 6–12 px margin.
- **LaTeX check.** Unbalanced braces, `\left`/`\right` or `\begin`/`\end` trigger one retry with a wider crop; if it still fails, the review warns you.
- **Uncertain lines are outlined in amber** on the photo and listed under **Uncertain text**. Select one to highlight it.
- **Faster repeat scans.** Model files are checked with SHA-256 once per app session (and again after any change) instead of on every scan. Lines are recognised up to 6 at a time, and ONNX Runtime uses up to 4 threads.

Upgrading from 1.7.0 keeps the models you already downloaded: they are moved into the new pack on first start, so only what is missing (at most the 6.8 MB orientation model and the 29.9 MB faster equation decoder) is offered as an update. Phones with less than 4 GB of memory read pages without keeping models warm between pages and without the layout model.

The Offline OCR pack also **turns sideways or upside-down photos upright** first (PP-LCNet page orientation). The upright copy becomes the page's working photo, like the Rotate button; the review says when this happened.

### Page layout (optional download, 131 MB)

**Settings → Offline OCR → Page layout** downloads PP-DocLayoutV3 (Apache-2.0). It stays off until you turn on **Use page layout**, because it adds about 4 seconds per page and did not improve accuracy on the test pages. When on, Text + formulas · offline also:

- **reads multi-column pages column by column**, following the layout model's reading order.
- **marks titles as headings** (`#` for a document title, `##` for section titles) and joins lines only within the same text region.
- **keeps figures, charts and tables as photo crops.** They appear as **Figure 1**, **Table 1** and so on in the review, and their labels are not read as body text. Adjust or remove each box before accepting.

On the laptop emulator, layout added about 3.5 seconds to a page. Expect a few seconds on a phone; this has not been measured on the Honor X9D.

### Considered but not changed

- **Pix2Text MFR 1.5 formula model:** on 24 rendered test equations (12 printed, 12 in a handwriting-style font) it made 3 handwriting-set mistakes against 4 for the current model. It was also about 25% slower and produced noisier LaTeX (`\!`, `\mathtt`). Not worth a second 120 MB download.
- **Cached ("KV-cache") formula decoding and INT8 compression:** neither formula model has an official version with these. Building one would mean converting and hosting model files ourselves.
- **XNNPACK acceleration:** it crashed ONNX Runtime 1.23.2 with a native memory fault on the first model, and ONNX Runtime 1.32.0 on the Honor X9d the same way, so it stays off.
- **Text-line orientation model:** page-level orientation covers sideways photos; flipping single lines risks turning correct lines upside down.

## Connect your ChatGPT plan

1. Open **Settings → AI provider → Continue with ChatGPT**. Sign in and approve the app's ChatGPT plan permission in your system browser. Return to PhotoToDocs after the browser confirms receipt. The attempt expires after five minutes and can be cancelled.
2. The app loads your account's models. Luna is selected when `gpt-6-luna` is offered; otherwise choose one from the returned list. **Load models** refreshes the list.
3. Tap **Test connection**. It sends a small text request using your plan allowance. A completed response displays the model and verification time. Successful sign-in or a model list alone does not establish eligibility.
4. Select **ChatGPT** as the AI provider when you want to use it. Signing in leaves the existing provider unchanged. Photo transcription and AI edit now use the selected ChatGPT model, with the same accept/reject review as local AI.

OpenAI documents this flow for eligible Plus/Pro users and personal projects running locally. Account/workspace restrictions, serving-region policy, model availability, and usage limits can affect access. The app distinguishes ineligibility, a usage limit, and temporary failures. **Manage usage** opens ChatGPT's usage controls. No fallback to another provider or billing path occurs automatically.

You can add/switch account registrations, reconnect, or disconnect in Settings. Tokens are encrypted with an Android Keystore key under non-backed-up private storage. Disconnect attempts remote revocation and clears local tokens; if offline, it tells you revocation was not confirmed. Disconnect the app in ChatGPT Settings too in that case. A cancelled or process-terminated sign-in starts fresh; pending authorization codes and PKCE secrets are not persisted.

The local build has automated browser-callback, cryptography, and synthetic API tests. Developer testing does not use your real account credentials or perform a real model request. Your reported phone screenshot confirms sign-in and model listing worked; successful inference still requires Test connection on your phone. See [OpenAI's OAuth guide](https://developers.openai.com/siwc/token-sharing-open-source/sign-in), [models/inference](https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference), and [account/session management](https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions).

If v1.2.0 showed **ChatGPT did not return a response stream**, install v1.2.1 and tap Test connection again. The old app rejected any successful reply whose content-type header did not start with the exact lowercase stream type, without reading that reply. The fix accepts valid event streams even with unusual headers, and completed Responses JSON objects. Incomplete results still cannot become proposals. Other failures show HTTP status, reply format, and an available request ID without exposing the response body or credentials. The old message alone does not establish an account restriction or identify what the server returned.

## Use your Google Gemini API key (local, unreleased)

1. Create a key at [Google AI Studio → API keys](https://aistudio.google.com/apikey) (**Settings → AI provider → Gemini → Get a key in Google AI Studio** opens it). Restrict the key to the **Generative Language API**: Google rejects unrestricted standard keys.
2. In **Settings → AI provider**, select **Gemini**, paste the key and tap **Save & check key**. The app lists the models the key can use and saves the key only if Google accepts it. A fast Flash model is chosen by default; pick another from the list, or tap **Load models** to refresh it.
3. **Test connection** sends one short request. Photo to document and Edit with AI then use Gemini with the same accept/reject review as the other providers. Diagram detection and tidying offline OCR are not offered with Gemini; photo transcription falls back to text and equations only.

The key is encrypted with an Android Keystore key in non-backed-up private storage and is sent only to `generativelanguage.googleapis.com` in the `x-goog-api-key` header, never in a URL. **Remove key** deletes it from the phone; delete it in AI Studio too if you no longer need it. Errors say whether the key was rejected, blocked as leaked, rate-limited or out of quota, or whether Gemini was unavailable, without showing Google's reply text. A reply that stops early (length limit, safety stop, dropped connection) never replaces your note. Requests are not retried automatically.

Privacy: with Gemini selected, submitted photo pixels, OCR hints and document text go to Google. On the free tier Google may use this content to improve its products and human reviewers may read it, so do not send sensitive notes; see the [Gemini API terms](https://ai.google.dev/gemini-api/terms). Usage counts against your own key's limits.

## Formula OCR without a chat model (1.6.0 local)

1. Formula OCR is part of the **Offline OCR** pack (above): the official [Pix2Text MFR v1](https://huggingface.co/breezedeus/pix2text-mfr) encoder and vocabulary plus its KV-cache decoder from [jjteoh01/pix2text-mfr-kv](https://huggingface.co/jjteoh01/pix2text-mfr-kv), separate from Gemma/Qwen.
2. In **Photos**, add an image and **Crop** it to one equation. Choose **More → Formula → LaTeX** under that photo (it then becomes that button's mode). The recogniser runs on this phone after setup; it does not send the photo to a server or use the selected AI provider.
3. Check the suggested LaTeX against the image, then accept it. The existing preview, editable Word math, LaTeX and PDF exports handle the accepted equation.

This model recognises formula images rather than entire mixed-text pages. It cannot follow editing instructions or detect diagrams. Use **Basic text** for prose; your existing ChatGPT/Qwen/Gemma choice remains available for AI edits and broader photo tasks. Formula OCR uses a trained image encoder and a specialised token decoder, rather than a general chat LLM. Small, blurry, inverted or crowded equations can still fail. Start with one clear equation and compare every symbol.

Photos and Diagrams now have a themed floating down-arrow button when the last item is below the current view. It jumps directly to the final photo/diagram; both tabs keep independent positions when switching tabs or recreating the activity.

## Interface

The document workspace uses bundled Manrope typography and labeled outline controls. **Settings → Appearance** offers **Light** (Ocean, blue to teal), **Dark** (Graphite, slate and blue-gray), and **System** (follow the phone). The choice applies immediately and stays saved after restarting the app. Capture panels and AI preview actions use the selected gradient; notes and document previews use readable solid surfaces. Search saved notes by title or content in the Notes tab. AI edit and Export stay beside the editor navigation; Edit, Preview, and Photos use clear selected tabs. A compact toolbar preserves editing room with the keyboard open and in landscape. On short displays, Document views and formatting opens the tabs and editing actions from one menu. When a landscape keyboard leaves very little room, the editor focuses on your text; hiding the keyboard restores the controls.

## Notes and diagrams

The floating navigation dock uses the Ocean blue-to-teal gradient in Light and cool slate in Dark. It overlays the list, so the clear side gaps show content underneath and let touches pass through. You can scroll the last note fully above the dock. It uses five icons: **Home**, **Notes**, **Search notes**, **Settings**, and **New note**. The selected Home/Notes icon has a white circle; long-press an icon for its label. Search opens and focuses the Notes search field.

In **Edit**, tap a passage to place the cursor there. The editor keeps your position as the keyboard opens and when you return from Preview. To edit part of a long note with AI, long-press a word in Edit and drag the selection handles, then tap AI edit. The dialog says **Revise the selected text** when a selection is active. Each request accepts up to 8,000 selected source characters; selecting text in Preview does not set the AI edit range.

**Home** contains photo capture and five recent notes. **Notes** contains all saved notes with title/content search, sorted by last edit. Returning from a note or Settings preserves your selected tab, search and list position.

With ChatGPT or a Qwen vision model selected, **AI text + math** also detects diagrams, graphs, circuits and sketches. Review the ordered text and diagram thumbnails, choose **Adjust crop** to correct boundaries or captions, remove false detections, or **Add missed diagram** from a saved page. Accept to save text and diagrams together. Accuracy depends on the selected model and photo quality; compare labels and boundaries with the page.

For an already transcribed photo, use **Photos → Find diagrams**. This inserts only the detected diagrams at your last editor cursor, or at the end when no cursor was selected. **Select diagram** lets you crop a region manually without any AI or connection. The **Diagrams** editor tab lets you recrop, change captions, remove references from the note, or reinsert a saved crop. Removed references remain available for undo/reinsertion until the note is deleted.

Diagrams are stored as local image crops, independent of the Photos list. Removing or rotating a photo does not remove accepted diagrams. The note source contains standalone `![Caption](attachment:<id>)` references; keep these references when manually moving content. The crop remains an image, rather than editable vector shapes or diagram labels. AI edits preserve registered references by default; check **Allow this request to remove diagrams** only when that is part of your request.

PDF and Word include inserted diagrams. Notes containing diagrams use **Save LaTeX + images (.zip)** or Share LaTeX to create a ZIP containing `main.tex` and an `images/` folder. Unzip and compile `main.tex` with the images alongside it. Notes without diagrams keep the single `.tex` export. Image previews and all exports work offline after acceptance.

## Editing and exports

- The saved document is Markdown with inline `$x^2$` / `\(x^2\)` and display `$$...$$` / `\[...\]` equations. Formatting buttons insert the source syntax.
- Headings, paragraphs, bold/italic, lists, and simple Markdown tables are supported. Preview and all exports use the same parser.
- **Share PDF** generates offline A4 pages with 18 mm margins and selectable normal text, headings, lists and tables. Equations use the bundled KaTeX renderer and are embedded as images; diagram images and captions are included. A separate layout paginates the shared PDF without opening a save dialog. **Save PDF** retains Android's print screen, with paper/orientation/page choices and the existing preview-based layout. Both use white paper in dark mode, and invalid equations remain visible as TeX. PDF is a formatted copy; continue editing the note or use Word/LaTeX for an editable export.
- Word exports are actual OOXML documents with editable text, tables, and native Office Math (OMML) equations. An unsupported or invalid equation is preserved as clearly marked editable TeX text with “Equation needs review.” It is never silently dropped.
- LaTeX exports are standalone `article` documents using `amsmath` and `amssymb`. Compile them in a LaTeX editor. Preview renders document content and equations; it is not a complete TeX page compiler. Arbitrary custom packages/macros are outside the supported subset.
- AI results are proposals. Accept/reject and undo are available. A proposal cannot overwrite text edited while generation was running; rerun it on the current revision instead.
- This version edits photo-created notes. Importing existing `.docx` / full `.tex` projects and importing external Word changes are not implemented.

## Check for updates

Open **Settings → Check for updates** to compare your installed version with the latest stable GitHub release. **Download update** downloads its APK inside the app, with size, progress, Cancel and Retry controls. Android continues the transfer in the background. Once its checksum, app signature, version and Android compatibility are verified, tap **Install update**. Android may ask you to allow PhotoToDocs to install apps, then asks you to confirm the update. The app remembers the download and pending installation even if that permission change restarts it. A verified download remains available if a later check is offline. **View GitHub releases** remains a separate browser option. No GitHub account or token is required; checks and downloads start only when you tap their buttons.

This local 1.5.2 APK includes the downloader. Future updates need a newer published GitHub release with matching APK and SHA256SUMS.txt assets. Until one is published, this local build reports that it is newer than the public release. There are no silent installations.

Install updates over the existing app rather than uninstalling it to keep notes and the downloaded model. Published APKs from this workspace use the same development signing key. A build made elsewhere with a different signing key cannot update the existing installation. Update checking follows [GitHub's latest-release API](https://docs.github.com/en/rest/releases/releases#get-the-latest-release).

## Local models

Choose Gemma or either Qwen vision model in Settings. See **Qwen local model setup** below for Qwen sizes, context limits and phone testing.

Runtime: `com.google.ai.edge.litertlm:litertlm-android:0.18.0`.

Existing Gemma artifact: [`litert-community/gemma-4-E2B-it-litert-lm`](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm), file **`gemma-4-E2B-it.litertlm`**. Web-only and device-specific NPU variants are different files and will not pass the import check.

- Pinned revision: `1caa527c1e88b55f046fcd8d2b4265606680663d`
- Exact size: `2,588,147,712` bytes
- SHA-256: `181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c`
- [Pinned download](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/1caa527c1e88b55f046fcd8d2b4265606680663d/gemma-4-E2B-it.litertlm)

The app checks size and SHA-256 before installation. Downloads resume into a `.part` file with validated HTTP range responses. Model weights are not included in the source or APK. You can remove the model from Settings independently of your notes.

With Local AI, photos, note content, and inference stay on the phone. When ChatGPT or Gemini is selected, submitted photo pixels, OCR hints, and document text are sent to OpenAI or Google for the requested AI action. Notes and original photos remain saved locally. Storage is app-private and Android cloud backup is disabled. Uninstalling removes notes, model, saved ChatGPT connections and the saved Gemini key, so save exports you need to keep.

The ChatGPT integration calls the documented Responses API directly from this phone. It does not run Codex App Server or require a laptop companion. The loopback listener accepts only the matching browser callback on `127.0.0.1`; the app's global HTTP prohibition remains enabled.

## Build

Requirements: JDK 17+ (Android Studio's JBR works), Android SDK platform 36/build-tools, Node.js for rebuilding the bundled preview assets, and internet for initial dependencies. Compatible versions are pinned in the build files; the Gradle wrapper verifies its distribution checksum.

On Windows:

```powershell
.\build.ps1
```

The helper discovers the installed SDK and Android Studio JDK, and keeps its debug key and build caches in the project. Output: `app/build/outputs/apk/debug/app-debug.apk`.

You can override discovery with `-SdkPath 'C:\path\to\Android\Sdk' -JdkPath 'C:\path\to\jdk'`. After a successful build, run `./package.ps1` to refresh the APK, source archive, and checksums in `dist/`.

The default build contains only `arm64-v8a` native code (for phones). For the x86_64 Android Studio emulator, build x86_64 instead: `.\build.ps1 -Tasks @('assembleDebug', '-PpreviewAbi=x86_64')`. An arm64-only APK still installs on the emulator, but its native libraries then run through ARM translation: offline OCR is about 2.5× slower and the app can crash with native heap corruption while OCR runs on screen. This does not happen with the x86_64 build or on a phone.

On other systems set `JAVA_HOME`, `ANDROID_HOME`, and `local.properties`, then run:

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug
```

To rebuild offline preview assets:

```sh
cd web
npm ci
npm test
npm run build
```

Assets are already included, so Node is not required for an ordinary Android build. The corresponding third-party source and notices are in `app/src/main/assets/licenses/`; see `THIRD_PARTY_NOTICES.md`.

With a connected test phone/emulator, first regenerate the small update-test APK fixtures using your own debug signer (never install those fixtures):

```powershell
.\build.ps1 -Tasks @('assembleDebug')
.\app\src\androidTest\fixtures\build-update-fixtures.ps1
.\build.ps1 -Tasks @('connectedDebugAndroidTest')
```

The real GitHub download test is opt-in with instrumentation argument `realUpdateDownload=true`; it downloads the public APK and validates it without installing. Other update tests use local fixtures and intercepted installer intents.

An x86_64 emulator UI/export test build is supported with `-PpreviewAbi=x86_64`; local AI deliberately requires an ARM64 phone. Emulator checks do not establish phone inference speed or photo accuracy.

## Source map

- `ai/`: model installation, HTTP resumption, integrity checking, native inference, and cancellation.
- `chatgpt/`, `gemini/`: the two cloud providers (ChatGPT plan sign-in; Gemini API key, transport and streaming). Shared prompts are in `ai/AiPrompts.kt`; `data/KeystoreFile.kt` encrypts their saved credentials.
- `data/`: atomic note storage, revision-safe suggestions, and photo preparation.
- `documents/`: shared source parser, preview, PDF, Word, and LaTeX exporters.
- `ui/`: Compose library, editor, photo controls, and setup.

See `VERIFICATION.md` for the checks performed on this build and the remaining phone-specific checks.

### Document text size

Open a note → Preview → Text size. Use A− / A+ to choose 10–18 pt (12 pt by default). The size saves with that note and applies to PDF, Word and LaTeX exports. Android accessibility text scaling still applies to the screen preview. Wide preview tables scroll sideways instead of squeezing words into individual letters. Delete any previously generated `\small` line in Edit; prose is Markdown and does not execute raw LaTeX layout commands.

### Diagram size

Open a note → Diagrams → Width slider (20–100% of page width). Proportions stay fixed. The saved width applies to Preview, Save/Share PDF, Word and LaTeX, including after recropping. Resizing never changes the original photo or cropped image pixels.

## Qwen local model setup (1.5.0 local preview)

In Settings choose **Local AI** as provider, then select a model under **Local model**. Choosing or downloading a model does not switch the AI provider. Both Qwen choices include vision; text-only bundles with similar filenames cannot be imported in their place.

| Model | Optional download | Use |
| --- | --- | --- |
| Qwen3.5 2B Vision | 3,152,378,448 bytes | Recommended starting point for 12 GB+ phones |
| Qwen3.5 0.8B Vision | 1,303,671,472 bytes | Smaller download and lower memory use; review recognition carefully |
| Gemma 4 E2B | 2,588,147,712 bytes | Existing supported model; preserves legacy files and partial downloads |

Only explicitly requested models download. Multiple models can stay installed, but Qwen runs one separate worker process per request and stops it afterward. The decoder stays on CPU; Qualcomm phones use GPU vision with CPU fallback after an explicit accelerator-loading error. Switching is unavailable during AI work or model transfers. Deleting a model removes only its own complete/partial files. The old Gemma filename is preserved; existing Gemma files/partial downloads keep Gemma selected on first upgrade.

Qwen uses LiteRT-LM 0.18.0 with thinking disabled, a four-thread CPU decoder, one image and a 4,096-token context, reserving output up to 2,048 tokens. A conservative UTF-8 byte-based preflight budget includes system text, prompt framing and image tokens. The existing 8,000-character app ceiling remains, but Qwen can require much smaller selections, especially for non-Latin text. Source is never silently truncated or automatically split. Incomplete output and malformed diagram JSON cannot change a note.

Photos are aspect-preserving white-padded 512×512 copies; diagram boxes map back to the original page before review/cropping. Original photos are unchanged. Small writing and dense layouts may need a tighter crop. All proposed regions remain adjustable before acceptance. Model quality, actual speed, CPU vision compatibility, and memory consumption must be checked on the user's ARM64 phone; no physical phone was connected during development.

Initial free-memory checks require at least 4 GB available for 2B or 2.5 GB for 0.8B, and Android's low-memory flag must be clear. These are conservative starting checks, not performance guarantees. Qwen uses GPU vision on Qualcomm phones; unsupported devices keep CPU vision. An explicit GPU initialization error can retry once in a fresh CPU worker, within the same overall time limit. There is no automatic cloud fallback. Gemma retains its existing GPU/CPU behavior.

Pinned model definitions, revisions and SHA-256 hashes are in `ai/ModelCatalog.kt`. Downloaded model weights are never included in the APK, source archive or Git repository.

An optional physical-phone instrumentation test can be run with `-e realQwen true -e class com.jjteo.phototodocs.ai.QwenPhoneTest` after installing both Qwen models on that phone. It checks independent edits and a generated text/diagram image. Normal emulator runs skip this test and never download model weights.

## Qwen photo-reading fix (1.5.1 local)

The previous build kept its entire Qwen image path on CPU, hid all stages behind Reading page, and could wait indefinitely for a native completion/cancellation callback. The user's Honor X9D stayed there for over five minutes; the exact device-level cause was not reproduced on a physical phone.

The new build accelerates the image encoder on Qualcomm phones while keeping the decoder on CPU. Model verification, worker loading, image/text reading, and generated-character progress are visible with elapsed time. The native worker does not own saved notes or account state; it receives only the request prompt and prepared image, and can be stopped safely even if model initialization or generation blocks. It is private to the app, and can only open pinned app-private model files and prepared cache images.

Limits: model-file verification 120 seconds; worker connection 15 seconds; model loading or first-output preparation 90 seconds per stage; no new generated text 45 seconds; all worker attempts together 180 seconds. A complete Qwen JSON response returns the draft without waiting for an extra native terminal callback. Unlike v1.5.1, a custom end-of-document marker is not required for Qwen JSON replies. Timeouts and Cancel stop/reset the worker and preserve notes. Ordinary OCR gets a 20-second hint budget for AI requests (an unavailable hint is omitted); basic text recognition has a 45-second limit.

Install this APK over the current app to retain downloaded Qwen weights and saved notes. Honor X9D inference speed/quality still needs a phone check. If it fails, the new stage label/error identifies where it stopped.

## Qwen short-reply correction (1.5.2 local)

The user's Honor screenshot showed Writing draft with 81 generated characters after four seconds, then the app's incomplete-draft error. This error came from the shared custom-marker check, not a demonstrated token/context limit. Qwen can finish a short JSON reply normally without adding `<<<END_DOCUMENT>>>`.

Qwen photo prompts now ask for a single JSON blocks object only. Text edits use a JSON document string. Complete objects, optionally wrapped in a closed JSON code fence or followed by the old marker, are decoded and sent to the normal review flow. The worker recognizes closed expected JSON directly; it does not need the model to emit a second termination signal. Escaped LaTeX, line breaks, whitespace and registered diagram references are preserved. JSON text is not shown as a partial document preview.

Cut-off JSON, open code fences, wrong-shaped replies and trailing explanations are rejected. An empty blocks array is a completed detection result but cannot erase a note; the existing no-content/no-diagram message applies. Gemma and ChatGPT retain their existing completion checks. New Qwen format failures report a response-format problem instead of claiming every short reply needs a smaller photo.

Install the update over the existing app; previously downloaded Qwen models remain compatible and do not need downloading again. Phone inference quality still needs confirmation with the same photo after this update.
