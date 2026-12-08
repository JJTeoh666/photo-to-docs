# Photo to Docs: a document workspace

Audience: students and people turning photographed notes/equations into editable Word and LaTeX documents. Native Android, Jetpack Compose. Primary job: capture, correct, export.

## Design plan and review

The UI/UX Pro Max search `document scanner productivity mobile --design-system` returned a fitting document-gray/scan-blue palette and functional minimalism. Its marketing-page hero/video pattern does not fit a repeat-use phone workspace. Replace it with direct capture controls and a document list. The existing cream/serif/sage marketing treatment also delays access to saved work; remove that treatment.

Use the scanner's blue frame as the distinctive visual motif, only in the capture area and empty state. Keep document rows quiet and use real source previews. Avoid promotional headlines, all-caps labels, arbitrary stats, decorative gradients and identical cards for every section.

## Selected themes

The user selected Figma A (Ocean) for Light and D (Graphite) for Dark on 28 October 2026. This replaces the earlier cobalt palette proposal. Settings → Appearance offers Light, Dark, and System, saved in local appearance preferences. System follows the phone; explicit Light/Dark override the phone while the app is open and after restart.

- Ocean canvas `#F4F8FC`, sheet `#FFFFFF`, ink `#173149`, secondary text `#52677B`, border `#D8E3ED`, accent `#184CB8`, soft surface `#E8F0FA`.
- Ocean gradient: `#184CB8` to `#087B85`, white foreground.
- Graphite (revised 2 November 2026 at the user's request): canvas `#111821`, sheet `#1C2633`, ink `#EEF3FA`, secondary text `#B7C5D6`, border `#45576D`, accent `#BDD1EA`, soft surface `#243244`. Higher surfaces step through `#2C3C50` and `#354558`; outlines use `#899DB5`. All component color roles, including tertiary and inverse surfaces, use cool blue-gray undertones instead of sage/green.
- Graphite gradient: `#263D57` to `#3A5676`, white foreground. Light accent buttons use `#17293F` foreground. The dark dock uses `#141C27`, border `#344357` and inactive icons `#C0CCDC`, with its white selected circle. The Ocean dock uses the same blue-to-teal gradient as the Ocean capture panels, with white inactive icons and a white active circle with blue ink.
- Gradients belong to capture panels and AI preview actions. Long notes and equation previews keep solid surfaces.

Type: bundled Manrope, 400/500/600/700. Friendly open letterforms suited to note titles and technical controls; 16/26 body, 14/22 supporting copy, 20/28 section headings, 30/38 screen headings. Source equations remain editable text; preview uses document type, with system font scaling and a readable measure.

Layout: left aligned, 20dp phone gutters, 760dp content maximum. Use 4/8dp rhythm; 8/16/24/32 spacing tiers. Corner hierarchy: 10dp small controls, 16dp rows, 22dp capture/settings panels. No decorative shadows. All actions at least 48dp high; flow rows wrap labels.

```text
Library                 Editor                 Settings
App mark    Settings    Back   Title   Export   Back  Settings
Documents               Edit Preview Photos    App updates + version
Photo actions / frame   [source or preview]    Local AI + state/action
Local AI status         [labeled toolbar]      Details (expandable)
Search (when useful)    AI edit, always visible Privacy + about
Document rows           Photo actions in tab
```

Editor keeps AI separate from tabs. Below 480dp of height (680dp with enlarged text), collapse secondary chrome and expose formatting through a reachable toolbar toggle. Below 280dp of available height, move views and formatting into a top-bar menu to preserve typing room. Below 160dp with the keyboard visible, focus on source text alone until the keyboard is hidden. Never claim a completed save from a timer; say “Saves automatically.”

Keep native text input state and the editor's scroll state outside conditional tab/layout branches. Tapping a passage sets the cursor there; keyboard resizing and returning from Preview preserve the editing position. Follow the cursor only as needed to keep it visible, without forcing a jump to the note's end. AI edits use the current selection from Edit, and the dialog explicitly says whether it will revise the selected text or the whole document.

Native outline vectors share 24-unit geometry and 2-unit strokes. Decorative icons have no descriptions; standalone actions do. Tabs use native selected semantics. Respect system light/dark, safe areas, reduced animation scales and font sizes. No custom automatic animation is needed.

## AI connection controls

Settings keeps the selected Ocean/Graphite tokens. Use native radio semantics for Local AI / ChatGPT; persist an explicit provider choice. Connecting an account does not select cloud processing. Show where submitted content goes beside AI requests. The ChatGPT card uses Continue with ChatGPT, account/model selection, Test connection, Manage usage, and Disconnect. A connected identity alone is not described as verified access. Show a successful model/time only after completed inference. Errors distinguish permissions, eligibility, usage caps, and temporary network failure. Local OCR/editing/exports remain reachable without sign-in.

## Notes and diagrams (v1.4)

Use an icon-only floating charcoal dock outside the editor, matching the user reference from 2 November 2026. Five controls: Home, Notes, Search notes, Settings, New note. Home/Notes expose selected tab semantics; the other three are shortcuts. The active tab sits inside a white 48dp circle; all controls have 48dp hit targets, accessible names and long-press tooltips. Keep the dock 68dp high, at most 420dp wide, with 20dp side and 12dp vertical margins above the system safe area. Use a restrained 4dp shadow only for this floating control; a fine border keeps it distinct in dark mode. Overlay the dock on the full-height scrolling list. Do not paint or intercept input in its side/bottom padding: only the capsule covers content beneath. Add bottom content padding of the dock height, its margins, safe area and a reading gap so the last row can scroll fully clear. The dock uses the Ocean blue-to-teal gradient in Light and cool slate in Dark. Keep icon contrast high and preserve the white active circle. Home retains capture and the five most recently edited notes. Notes has a dedicated title/content search and the full chronological list; preserve list/search state across note and Settings visits. Use the existing Ocean/Graphite surfaces and quiet document rows.

The editor has Edit, Preview, Photos and Diagrams tabs. Diagram proposals display numbered crop thumbnails in document order. Adjust opens a full-page boundary overlay, horizontal/vertical range controls, and a visible caption field. Offer Add missed diagram and remove-candidate actions before acceptance. Crop review and important failures use dialogs; do not reintroduce bottom snackbars. Keep all controls at least 48dp high. In compact landscapes keep tabs in the existing views menu.

## In-app updates and direct PDF sharing (v1.4.1)

Keep Check for updates and View GitHub releases separate from Download update. Show size, progress and Cancel inside the existing update card; show Install update only after verification. Errors and Retry stay inline. Remember downloads and permission-triggered restarts. Do not introduce bottom snackbars or silently install anything. A cached verified APK remains installable after an offline check.

Place Share PDF immediately above Share Word. Preparing PDF uses the existing cancellable busy banner, then the native share sheet. Generate white A4 pages with selectable 12pt serif text and 18 mm margins; render math and photos as bounded images. Keep the existing Save PDF print workflow available. Export snapshots never modify the note.

## Document typography control

Preview exposes a compact Text size row with labelled A− / A+ actions and a visible numeric point size (10–18 pt). Each action has a 48dp minimum height and an accessible decrease/increase name. State the scope as “Applies to this note and exports”. Respect system font scaling separately on screen. Preserve table words in narrow previews using a horizontally scrollable table container; PDF layouts wrap to paper width.

Each accepted diagram card has a labelled width slider (20–100% of page, 5% steps). Save on completed interaction; show the live percentage while dragging. Keep aspect ratio fixed and state that the width applies to Preview and exports.

## Local model picker (1.5.0)

Use an accessible single-choice radio list inside Local AI settings: Qwen3.5 2B Vision, Qwen3.5 0.8B Vision, Gemma 4 E2B. Each row shows size and installed/recommendation text. The selected model owns download/import/remove actions and progress. Explain the Qwen shorter-context and tighter-crop needs in plain language. Keep provider selection separate; block model management during work/transfers and keep all selection rows at least 48dp high.

## Mixed-page OCR review (v1.7)

Reuse Ocean light and bluegray dark tokens. Place optional model download/progress/cancel/remove in a dedicated Settings card, and Text + formulas · offline beside existing photo recognition controls. Review transcription uses a full-height scrollable dialog with an aspect-fit photo, numbered equation boxes and selected-equation controls. Crop ranges allow one source pixel; controls remain at least 48dp with labels independent of colour. Show inline/display placement, editable LaTeX, image fallback and explicit Update recognition after geometry changes. Keep Accept fixed outside the scrolling body, disabled while busy, geometry is stale or any equation is unresolved. Busy review offers Cancel; edited merged text requires confirmation before rebuilding. Keep the saved note unchanged until acceptance. Do not introduce bottom snackbars.
