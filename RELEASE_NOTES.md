# Dailies 1.16.14

Matches the **Agentic Assistance** floating overlay to your active **Light**, **Dark**, and pitch-black **AMOLED** (`#000000`) theme while preserving the **Neural Expressive** aurora aesthetic, eliminates tab-swipe choppiness when sliding across **Daily Hub → Logs → Settings** alongside Hub-wide memoization & IPC speedups, and accelerates the end-to-end AI pipeline with card-open TLS & board pre-warming, 1-tap quick-action chips, `Copy` reply action, cached-prefix Markdown streaming, and a `10×` faster `checkVisibility` DOM/SVG extractor. It installs over 1.16.13 and keeps all your games, scores, API key, and settings. If you're on 1.16.13, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Theme-Matched Neural Expressive AI Overlay (Light, Dark & Pitch-Black AMOLED).**
  - **Exact Light, Dark & `#000000` AMOLED surfaces**: Synced the floating AI card surface, pills, quick chips, and prompt bar with the app's live theme palette (`ThemePrefs`, including Dynamic Wallpaper, Gold, Ruby, and all 11 OKLCH presets). **AMOLED** mode renders a true `#000000` pitch-black reading/input canvas framed by corner-hugging neural aurora edge blooms, theme-tinted hairlines, and a rotating `SweepGradient` border; **Light** and **Dark** modes weave your active accent color into the 4 neural aurora orbs with high-contrast jewel-toned Gemini sparkles in Light mode and zero per-frame `FloatArray` GC churn.
  - **1-tap quick-action chips, `Copy` pill & focus-highlighted 3-line prompt**: Added 1-tap quick chips (`💡 Hint`, `🎯 Best move`, `🧩 Explain`, `✨ Solve` — auto-hidden when the keyboard is up), a self-clipboard-guarded header `Copy` pill that never triggers false share-result prompts, automatic prompt draft restoration on error, and up-to-3-line input editing.
- **Smooth `Daily Hub → Logs → Settings` Tab Swiping & App-Wide Performance.**
  - **Zero-reflow Pager attachment**: Fixed the `.parked` + `.hidden` off-screen tab state mismatch when chaining swipes across `Daily Hub → Logs → Settings`, eliminated synchronous 400-node `el.inert` style/AXTree rebuilds and write-before-read layout thrashing on Frame 1 of swipe attachment, staggered immediate `rAF` re-parking of both adjacent tabs, and paused dual fixed-bar `backdrop-filter: blur(...)` GPU readback only while tabs are actively translating.
  - **Memoized stats, deferred theme gamut loops & off-thread Android status caches**: Memoized `scoreStatsAndBests`, active-month `buildCalendarMonthData`, and `paginateHistoryByDay`, reused singleton `Intl.DateTimeFormat` formatters, skipped hidden `#modalTheme` OKLCH gamut loops during `renderSettingsControls()`, made background WebView prewarming touch-aware so it never contends with active swipes, and cached Android notification & SAF AutoBackup status off-thread.
- **End-to-End AI Latency, Streaming & Board Extraction Optimizations.**
  - **Card-open TLS 1.3 & clean-board pre-warming (`0ms` Send start)**: Pre-warms Android's `HttpURLConnection` TLS 1.3 keep-alive socket and pre-captures + off-thread JPEG-encodes the unobstructed game board before the AI card becomes `VISIBLE` (zero `INVISIBLE` card flicker and instant Send/chip launch).
  - **10× faster DOM/SVG extraction & visual-clue protection**: Switched `extractGameContext` visibility checks to native C++ `Element.checkVisibility()`, raised board cues to `240` with CSS class tile-state detection, grouped SVG `<text>`/`<tspan>` labels into 2D rows, protected `<canvas>`/photo clues from `503` image shedding, cached completed multi-turn Markdown `Spannable` prefixes (`O(current turn)` streaming), parallelized AICore model discovery (`3–4×` faster), and unlocked on-device Nano direct-answer streaming ~4× earlier via a fast refusal-prefix classifier.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.13

Hardens **Gemini Helium** (`gemini-helium`) against Google AI Studio Free Tier `503` high-demand spikes in **Agentic Assistance** with spaced spike-riding backoff (`1.6s → 3.6s` + jitter, zero latency penalty on healthy `t = 0ms` requests), `2×–4×` lighter multimodal vision prefill token slots (`560` → `280` → `0` tokens on rich DOM puzzle boards), and automatic last-resort brownout failover across separate Free Tier TPU pools (`gemini-4-hydrogen` → `gemini-3.8-flash` → `gemini-3.5-flash-lite`) while keeping **Gemini Helium** primary on every turn. It installs over 1.16.12 and keeps all your games, scores, API key, and settings. If you're on 1.16.12, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Gemini Helium (`gemini-helium`) `503` High-Demand Spike Resilience, Vision Prefill Slimming & Last-Resort Brownout Failover.**
  - **Spaced `503` spike-riding backoff & fixed unary gap**: Healthy requests continue firing immediately (`t = 0ms`) over `POST /v1beta/interactions` on `gemini-helium`. When Google returns `503` high demand, retries now wait `1.6s → 3.6s → 6.5s` (+ jitter, honoring explicit server `Retry-After` / `retryDelay` headers) across `/v1beta/interactions` → `:streamGenerateContent` → unary `:generateContent` instead of burning all 3 attempts inside `< 0.8s`, giving 3–6s Free Tier capacity dips enough time to clear on Gemini Helium itself.
  - **Progressive vision prefill token slimming (`1,120 → 560 → 280 → 0` tokens)**: Set explicit `"resolution": "medium"` (`560` vision tokens vs. the `1,120`-token unspecified default) on initial `/v1beta/interactions` screenshots, stepped down to `"MEDIA_RESOLUTION_LOW"` (`280` tokens, `640px` JPEG) + `"MINIMAL"` thinking on `503` Retry #1, and shed the redundant screenshot to **text-only (`0` vision tokens)** on final Helium unary Retry #2 whenever `<board_context>` already captured rich DOM puzzle text (`>= 200` chars) while preserving the `280`-token image for visual/canvas games.
  - **Automatic last-resort cross-pool brownout failover**: Kept `Gemini Helium` primary on every new turn (`Auto` and legacy saved Hydrogen profiles still route directly to `api:gemini-helium`), while adding a single-turn escape hatch across separate Free Tier model pools (`gemini-4-hydrogen` with `"MINIMAL" → "LOW"` thinking clamping → `gemini-3.8-flash` → `gemini-3.5-flash-lite`) strictly after all 3 `gemini-helium` attempts fail with `503`/`429` or hit Helium's daily RPD limit.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.12

Eliminates duplicate answers and multi-second response delays in **Agentic Assistance** by routing **Gemini Helium** (`gemini-helium`) directly to Google AI Studio's low-latency `/v1beta/interactions` endpoint on the first attempt, cancelling throttled `32ms` live-render frames on stream completion, and dropping unused thought-summary & double-rescale overhead. It installs over 1.16.11 and keeps all your games, scores, API key, and settings. If you're on 1.16.11, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Single-Answer Transcript Rendering & Interactions-First Gemini Helium Speedup.**
  - **Eliminated duplicate AI answers**: Cancelled any pending `32ms` throttled `postDelayed` live-stream render before recording the completed turn into `geminiHistory`, and restricted `/v1beta/interactions` `steps`/`outputs` summary parsing strictly to non-SSE unary payloads (`event_type == ""`) while filtering `thought` step text deltas so streamed replies are never rendered twice.
  - **Interactions-first routing (`t = 0ms`)**: Promoted Google AI Studio's official **`POST /v1beta/interactions`** endpoint (`model = "gemini-helium"`, `store = false`, `stream = true`, HTTP `keep-alive`) to **Attempt #1** instead of sitting behind 4 slow/congested legacy `:streamGenerateContent` / `:generateContent` calls, with instant in-place failover to `:streamGenerateContent` and unary `:generateContent` on `gemini-helium` (zero model downgrades) and stateless `<recent_conversation>` multi-turn context.
  - **2–4s interactive latency**: Disabled unused server thought-summary generation (`includeThoughts = false`), tuned adaptive thinking (`MINIMAL` for quick spoiler-free hints, `LOW` baseline for standard clues & visual trivia, `MEDIUM` strictly for explicit full-board multi-step requests), right-sized `maxOutputTokens` to `4,096`, scaled `PixelCopy` screenshots directly to `896px` (`JPEG 78`, single-pass hardware scaling), pruned hidden DOM subtrees in `O(1)` via `NodeFilter.FILTER_REJECT`, and matched `"end of file"` `SocketException`s for `120ms` dead-socket recovery.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.11

Fixes **Gemini Helium** (`gemini-helium`) timeouts, retry loops, and Free Tier `503`/`429` congestion in the in-game **Agentic Assistance** helper so Helium responds quickly and reliably on mobile without ever downgrading to other models. It installs over 1.16.10 and keeps all your games, scores, API key, and settings. If you're on 1.16.10, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Gemini Helium (`gemini-helium`) Reliability, Fast Mobile Payloads & Interactions API Failover.**
  - **Eliminated premature `18s` pre-upload disconnects**: Added `setFixedLengthStreamingMode` streaming uploads on all Gemini `POST` requests so Android's `HttpURLConnection` streams screenshots directly onto the socket instead of buffering them inside `responseCode`, and armed a full **`60s` post-upload first-token budget** (`45s` thought heartbeat / `95s` thinking cap) **only after** image upload finishes so mobile upload + multimodal Vision prefill never triggers false timeouts.
  - **3.5× lighter screenshots & right-sized adaptive thinking**: Scaled default screenshots to crisp `1080px` (`JPEG 82`, ~130 KB vs. ~550 KB `1600px`) with `768px` (`JPEG 76`) compact retries, right-sized `maxOutputTokens` to `16,384` to avoid Free Tier `64K` output-slot rejections, and tuned adaptive thinking (`LOW` for hints and single-clue/visual turns, `MEDIUM` for multi-constraint logic grids and follow-ups, `HIGH` for explicit multi-step board solves).
  - **Stopped retry storms & added immediate payload slimming**: Replaced rapid `500ms` 4-retry bursts with at most **2 spaced retries** using exponential backoff + jitter (`1.8s → 4.0s` on `503`/timeout, `2.5s → 5.5s` on `429`, honoring `Retry-After` / `retryDelay`, and failing fast with `0` retries on daily quota exhaustion), immediately stepping down to `LOW`/`MINIMAL` thinking, `768px` images, and zero thought-summary overhead on Retry 1.
  - **Official `/v1beta/interactions` Gemini Helium failover & clear diagnostics**: Added automatic failover to Google AI Studio's primary GA **Interactions API** (`/v1beta/interactions`, `model = "gemini-helium"`, `store = false`, `stream = true`) whenever legacy `:streamGenerateContent` / `:generateContent` pools return `503` high demand, while surfacing exact Google API status diagnostics (`503` high demand, `429` minute vs. daily quota, `403` access details) instead of masking them behind earlier timeouts.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.10

Upgrades **Agentic Assistance** in the WebView player to use free-tier **Gemini Helium** (`gemini-helium`) exclusively by default (upgrading all **Gemini 4 Hydrogen** profiles to Helium with zero downgrade fallbacks, `65,536`-token unified output, live thought-stream keep-alives, multi-layer timeout & `400`/`429` self-healing, and exact served model labels), and delivers a comprehensive 66-file codebase audit across storage reliability, NYT Games sync, share/link/OCR parsers, ad-blocking & prewarming, WebView game scripts, and UI responsiveness. It installs over 1.16.9 and keeps all your games, scores, API key, and settings. If you're on 1.16.9, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Gemini Helium (`gemini-helium`) Upgrade, Exact Model Labels & Zero-Fallback Resilience.**
  - **Upgraded all of `Gemini 4 Hydrogen` to `Gemini Helium`**: Removed `Gemini 4 Hydrogen` from the model selector and automatically migrated any saved Hydrogen preference to free-tier `Gemini Helium` (`gemini-helium`). When a Google AI Studio API key is saved, `Auto` now routes directly to `Gemini Helium`, skips unnecessary on-device AICore `prewarm()` binder startup, captures full `1600px` `PixelCopy` screenshots, and extracts up to `4,800` chars and `96` board/tile/virtual-keyboard (`data-key`/`data-letter`) cues.
  - **Always-Helium execution & timeout/error hardening**: Locked `Gemini Helium` to never fall back to weaker models (while manual non-Helium picks fail upward to Helium), raised Helium's output cap to `65,536` unified tokens (omitting unsupported `temperature`/`topP`/`topK`), enabled `includeThoughts: true` SSE keep-alive heartbeats with a heartbeat-aware stalled-shard watchdog (`18s` connect / `28s` thought heartbeat / `65s` cap), added `150ms` dead-socket fast retries with `Connection: close`, sanitized pasted clipboard API keys and UTF-16 emoji surrogate boundaries, added 5-stage in-place HTTP `400`/`MAX_TOKENS` & `429` `retryDelay` self-healing plus a unary `:generateContent` safety net, and added a `1.5s` `PixelCopy` capture timeout guard.
  - **Exact served model names everywhere**: Extracted live `modelVersion` from Gemini API responses and `getBaseModelName()` from Android AICore so the floating card title, `"Ask Gemini Helium..."` input hint, per-turn multi-turn chat badges, and Settings status (`Ready via Gemini API (Gemini Helium)`) always match the exact model used.
- **Storage, State, Backup & Session Reliability.** Hardened `HubStateStore` and `GameStore` atomic writes and `.bak` recovery, guarded `AutoBackup` against partial reads and excluded API key preferences from cloud Auto Backup (`backup_rules.xml` and `data_extraction_rules.xml`), serialized `InFlightGameSession` mutations cleanly, and bounded `PageCache` and `FaviconCache` disk/memory eviction.
- **NYT Games Sync, Scrapers & Share/Link/OCR Parsers.** Preserved historical `loggedAt` timestamps, early weekend 6 PM ET Crosswords, late-night Spelling Bee cycles, and NYT Sudoku difficulties during NYT sync; preserved unencoded `#NNN` puzzle numbers in `?text=` share URLs (`ShareLinkText`); made `WebsiteScraper` `<meta>` parsing attribute-order-independent with stronger title/reset extraction; and hardened `ScreenshotReader`, `ShareResultDetector`, and `SharedLinkParser` against edge-case inputs.
- **Networking, AdBlock, Prewarmer & Background Workers.** Strengthened `SafeHttp` SSRF, private-IP, and cross-protocol redirect checks; optimized `AdBlockEngine`, `CosmeticFilters`, `Surrogates`, and `tools/build_adblock.py` rule matching; bounded `GamePrewarmer` and `CatalogLinkChecker` concurrency and WebView cleanup; and hardened `DailyRefreshWorker`, `StreakReminders`, and `UpdateInstaller` lifecycle handling.
- **Game Player, Daily Hub UI & Web PWA Polish.** Made the in-game player top bar, dialogs, and Settings API key editor responsive on narrow screens and landscape/split-screen layouts; preserved leading spaces in ASCII/emoji share grids; hardened all injected WebView game scripts (`share-hook.js`, `timer-pause.js`, `mute-audio.js`, `dark-pages.js`, `cookie-hide.js`, `pull-refresh.js`, `select-menu.js`, `download-hook.js`); fixed `GeminiSparkleDrawable` animator cleanup; and tightened deterministic `web/build.mjs` & `web/sw.js` PWA caching.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.9

Upgrades **Agentic Assistance** in the WebView player with free-tier **Gemini Helium**, deep **`HIGH` thinking** across cloud models, fixed **Gemini 4 Hydrogen** streaming & multi-turn `thoughtSignature` replay, and intelligent multi-hop fallback; delivers all 3 phases of the full-codebase speed, stability, and UI audit; and refines Daily Hub results & Score History. It installs over 1.16.8 and keeps all your games, scores, API key, and settings. If you're on 1.16.8, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Agentic Assistance Overhaul (Gemini Helium, Hydrogen Fix & `HIGH` Thinking).**
  - **Added free-tier `Gemini Helium` (`api:gemini-helium`)**: New multimodal cloud model with `HIGH` thinking (`8192` output tokens) in **Settings → Game Enhancements → Agentic Assistance** and the fallback cascade (`Gemini Helium → 3.8 Flash → 4 Hydrogen → 3.6 Flash → 3.5 Flash-Lite`).
  - **Fixed `Gemini 4 Hydrogen` stalls & multi-turn failures**: Replaced the rigid 18s read / 35s stream cutoff with a two-stage thinking-aware SSE watchdog (`22s` initial / `35s` active-thinking / `75s` cap) and `45s` socket read timeout, added transient `429`/`503`/`529` retry-with-backoff before cascading to the next strongest model, and preserved `thoughtSignature` tokens across multi-turn Gemini 4 chats.
  - **Stronger puzzle reasoning**: Upgraded `Gemini Helium`, `Gemini 4 Hydrogen`, and `Gemini 3.8 Flash` to `HIGH` thinking (`Gemini 3.6 Flash` to `MEDIUM`) with live `"Thinking…"` progress and richer tile, keyboard, SVG/Canvas, and `1024px` board-snapshot extraction.
- **Cold-start, tab-swipe & 120Hz scroll smoothness.** Eliminated the white splash flash (`#121118` dark launch background), moved startup NYT sync and background workers (`6s` post-launch delay) off the launch cover, preloaded `GoogleSansFlex.woff2`, removed `Pager.prime()` touchstart WAAPI allocation and off-screen `opacity: 0.004` tab overlays, preserved warmed tabs across post-launch metadata saves, fast-pathed 1Hz rollover ticks, and moved `@JavascriptInterface` disk saves off the renderer thread.
- **Daily Hub, Copy All Results & Score History refinements.**
  - **Local-day Copy All Results**: **Results** (`Copy` / `Share`) on the Daily Hub now anchors each game to your current local calendar day, so playing a game that resets to tomorrow before local midnight (such as `00:00 UTC` or `22:00 America/New_York`) copies today's result instead of tomorrow's.
  - **Folded `"Done today"` when all games are completed**: On the **All** tab with **Group Finished Games** enabled, completed games stay folded inside **Done today** by default even when every game is finished.
  - **Cleaner Score History rows**: Removed the completion time badge next to each entry row in Score History.
- **Sync, player & reliability hardening.** Anchored NYT Spelling Bee sync to `03:00 America/New_York`, added `+1` early weekend Crossword and historical NYT Sudoku difficulty support, flushed pending WebView saves in `onPause`, handled WebView renderer crashes gracefully, excluded API key preferences from cloud Auto Backup, hardened in-game result/share detection (including end-screen countdowns with Share buttons), and polished narrow-screen player bars, chained tab swipes, and Calendar/History preview caches.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.8

Eliminates the remaining cold-start stutters when swiping between app tabs or opening Settings sections for the first time after opening the app. It installs over 1.16.7 and keeps all your games, scores, API key, and settings. If you're on 1.16.7, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Fixed cold-start Settings menu unfolding stutter.** Fixed a CSS `!important` specificity override (`.fold:not(.fold-open) > :not(.fold-head)`) that had kept Settings `.fold-body` containers at `display: none` until their first tap, pre-promoted `#viewSettings > .fold > .fold-body` to GPU compositor layers, rehearsed unfolding every Settings section for one frame under the launch cover so text shaping and GPU textures are pre-rasterized before you ever tap them, and paused the hidden Gemini sparkle gradient animation while Game Enhancements is closed.
- **Zero-stutter first tab swipes after app launch.** Moved `AndroidBridge.onHubReady()` to the end of `DOMContentLoaded` so launch-cover warmup runs *after* `initFolds()` and `themeSelect()` finish building the final Settings & Scores DOM; removed the `html.gesture-dragging` root class toggle and `el.inert` tab restyling that triggered full-document / 400-node style recalculations on swipe start and settle; removed the synchronous JNI call from `Pager.attach()`'s primed fast path; skipped hidden App Icon modal SVG rebuilds during Settings prep; and deferred post-launch timezone, catalog, reset-suggestion, ad-blocker, and game-prewarmer background tasks out past the initial interaction window.
- **No duplicate update notification while in the app.** Startup and pull-to-refresh update checks now show only the Daily Hub update banner (no extra in-app toast or startup phone notification; hourly background checks still notify when you're outside the app).
- **Fixed Calendar slight expansion during month swipes.** Matched `.cal-ghost` padding, box-sizing, and locked height to `#calendarDaysGrid` and switched `.cal-swipe` to `overflow: clip`, so the calendar stays pixel-locked and completely fluid while swiping between months.
- **Fixed Noillirk score recording.** Added Noillirk/altitude context to distance parsing and prioritized Noillirk/Krillion numeric scores over secondary times so Noillirk results (such as `520m` or bare numeric scores) record as number scores instead of times.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.7

Eliminates remaining scroll, tab-swipe, Settings-fold, Calendar, and Score History stutters across the app so every gesture runs at a locked 120Hz from the very first frame after launch. It installs over 1.16.6 and keeps all your games, scores, API key, and settings. If you're on 1.16.6, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Locked 120Hz Daily Hub scrolling & instant search.** Removed both permanent non-passive (`{ passive: false }`) `touchmove` listeners from `#gamesGrid` drag-reorder and Hub pull-to-refresh (attaching them dynamically only while an active drag or top-of-page pull is underway), unlocking true Chromium GPU compositor-thread scrolling. Scoped `.app-scrolled` to `#appHeader` instead of `<html>` (eliminating a full-document style recalc on scroll start), switched parked-tab realignment to native `scrollend`, removed top-bar `box-shadow` transition repaints, tuned the frosted top banner blur (`8px`), isolated game-card paints, skipped `backdrop-filter` when the bottom dock is solid, and made Daily Hub live search filter cards in place without rebuilding the grid.
- **Zero-stutter first tab swipe after app launch.** Kept **Scores** and **Settings** pre-parked on GPU layers immediately after launch warmup instead of tearing them down before the first gesture, and deferred post-launch ad-blocker and game prewarmer work by `600–800ms` so the first swipe gets uncontended CPU/GPU headroom.
- **Butter-smooth Settings menu unfolding.** Pre-promoted all Settings section cards to GPU layers, removed mid-tap `contain: strict` and dynamic `will-change` invalidations, fired the tick haptic synchronously before the first animation frame, and layered gliding sibling cards cleanly above the opening section.
- **Weekly-Recap-grade Calendar & Score History swipes.** Pre-cached adjacent Calendar months and Score History pages on idle for instant swipe startup, and reused the already-rasterized preview panel directly on `touchend` with `Pager.settleCurve` (matching Weekly Recap's exact 230–350ms glide) before swapping the real DOM invisibly on finish.
- **Smooth Material 3 Game Player transitions.** Added native fade-scale enter and exit animations when opening and returning from the in-app WebView game player.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.6

Removes the **Play Tomorrow's Puzzle (+1 Day)** date-spoofing enhancement, upgrades **Agentic Assistance** in the WebView player (zero-shift floating keyboard, multi-turn chat memory, deep Shadow-DOM & tile extraction, catalog puzzle rules, Nano refusal auto-escalation, 8.5s first-token failover to **Gemini 3.5 Flash-Lite**, adaptive thinking, and Stop/Copy controls), silences the startup NYT sync notification, simplifies the API key UI, and hardens Daily Hub progress, result detection, Game Enhancements, and 120fps animations. It installs over 1.16.5 and keeps all your games, scores, API key, and settings. If you're on 1.16.5, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Removed Play Tomorrow's Puzzle (+1 Day).** Removed the `+1 Day` toggle, NYT `+1d` sub-option, per-game Edit toggle, `+1d` badges/card highlights, and `date-spoof.js` WebView clock hook so games always run cleanly with your device's real clock.
- **Major Agentic Assistance & Neural Expressive overlay upgrade.**
  - **Zero-shift floating AI keyboard**: Typing in the AI prompt box now floats only the AI card above the keyboard while keeping the underlying game WebView completely unshifted and unresized (tapping the game or hitting Send tucks the keyboard away smoothly).
  - **Multi-turn memory, deep board extraction & catalog rules**: Remembers up to 6 turns per puzzle session for natural follow-up questions, extracts Shadow-DOM text, typed `<input>` values, tile `aria-label`/`data-state` cues, and `img[alt]` sprites in parallel with `1536px` screenshots, and injects the game's category & rules from the catalog via native `systemInstruction`.
  - **Smarter failover & Nano refusal escalation**: Cuts `Gemini 4 Hydrogen → Gemini 3.5 Flash-Lite` stall failover to an **8.5s first-token watchdog**, automatically escalates to `Flash-Lite` when on-device Nano declines a direct-answer request (while an API key is saved), adapts `Hydrogen` thinking between `LOW` and `MEDIUM` for logic grids, pre-warms AICore on open, and adds a live **`■` Stop** button + selectable/copyable answers.
- **No NYT sync toast on app startup & tighter NYT sync lock.** Startup NYT syncing still updates your daily solves silently before the hub appears without popping up a "Synced from NYT Games" toast. Strengthened NYT read-only lock across player `Log`, post-game prompts, expired-session badges, and Connections 4-row grid validation.
- **Cleaner Agentic Assistance API key settings.** Removed the "Get free key" link and automatically hide the API key input box and Save/Clear/Cancel buttons once a key is saved (visible under `Auto · On-Device` too when cloud fallback is configured, with a compact **Change** action).
- **App-wide 120Hz fluidity & zero-stutter motion overhaul.**
  - **Single-reflow dropdowns & exit animations**: Pre-measured Hub and in-game `<select>` dropdowns before DOM insertion to eliminate triple synchronous reflows, added directional Material 3 spring open + non-blocking GPU fade/scale close animations (including autocomplete menus), and promoted native `GameActivity` dropdown popups and overlays to 120Hz hardware layers.
  - **Live 1:1 two-panel swipe carousels & scroll-resilient tab paging**: Upgraded Calendar, Weekly/Monthly Recap, and Score History swipes so adjacent months, weeks, and pages render and track your finger 1:1 in real time (fixing the 24px Calendar ghost vertical offset and skipping redundant all-time score-stat recomputations on month turns), and kept tab swipes 100% primed immediately after vertical scrolling via GPU Y-offset transforms.
  - **GPU FLIP expansions, modal transitions & scroll isolation**: Added batched GPU FLIP animations to Score History `<details>` rows, nested Settings sub-menus, quick-action Notes, and `↑`/`↓` card moves; added smooth entrance & exit transitions across all dialogs and sheets; paused 1Hz countdown DOM ticks during active scrolls/gestures; and enabled Android 15+ LTPO 120Hz high-frame-rate hints + `overscroll-behavior: contain` across every scrollable box and list.
- **Evening-reset progress, WebView enhancements & hardening.** Kept `Today's Progress` stable across evening (e.g. 7:00 PM) resets and aligned the header `All done!` pill with `0 ready`; protected automatic result detection from clicking background buttons through open modals; and hardened Smart Timer Pause (`PointerEvent` tracking + `clearTimeout`), Mute Game Audio (`new Audio()`, capture-phase listeners, `OfflineAudioContext`, `speechSynthesis` lifecycle), Dark Game Pages (`prefers-color-scheme: dark` sync + reusable color probe), and 3-button/landscape edge-to-edge insets.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.5

Polishes **Game Enhancements** and **Automatic Result Detection**: automatically disables **+1 Day** on known server-clock games (Krillion, NYT Games, Nintendoku), fixes **Smart Timer Pause** freezing in-game animations (like Krillion's sinking sequence and Farflung's map pans), and fixes automatic result detection & copying when Smart Timer Pause or edge-to-edge mode is active. It installs over 1.16.4 and keeps all your games, scores, API key, and settings. If you're on 1.16.4, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Automatic +1 Day eligibility & per-game toggle.** Known server-clock games (**Krillion**, **PokéKrillion**, **NYT Games**, and **Nintendoku**) are now automatically excluded from `+1 Day` advancing so they no longer show a `+1d` badge after finishing today. Strengthened live duplicate-puzzle date detection for any other server-clock game, and added a per-game **Allow +1 Day** toggle inside **Edit Game**.
- **Smooth animations with Smart Timer Pause.** `timer-pause.js` now leaves `requestAnimationFrame`, `performance.now()`, and `setTimeout` running in real time while pausing `Date.now()`, `new Date()`, and `setInterval` (`>= 100ms`), so animations like Krillion's sinking effect and Farflung's map pans play smoothly while puzzle clocks still freeze when you're not typing or touching.
- **Fixed automatic result detection & copying.** Registered `share-hook.js` before `timer-pause.js` and switched its internal timers/clocks to unhooked real-time references so Smart Timer Pause can never stall result detection, and widened off-screen / edge-to-edge overlapped Share & Copy button detection.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.4

Fixes **Gemini 4 Hydrogen** getting stuck on `"Thinking..."` in Agentic Assistance and restricts Gemini API models strictly to free-tier models (**Gemini 4 Hydrogen** and **Gemini 3.5 Flash-Lite**). It installs over 1.16.3 and keeps all your games, scores, API key, and settings. If you're on 1.16.3, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Fixed Gemini 4 Hydrogen `Thinking...` hang.** Gemini 4 Hydrogen defaults to `thinkingLevel = HIGH` and counts internal thinking tokens against `maxOutputTokens` (plus low `temperature` can cause thinking loops). Updated `GeminiApiClient` to pass `thinkingConfig: { thinkingLevel: "LOW" }`, omit custom `temperature` on Gemini 4, and raise `maxOutputTokens` from `512` to `4096` so answers stream back in ~1–2 seconds.
- **Free-tier API models only (removed Neon & Carbon).** Removed `Gemini 4 Neon` and `Gemini 4 Carbon` from both the Settings selector and `GeminiApiClient` allowlist so the app can only ever access free-tier API models (`gemini-4-hydrogen` and `gemini-3.5-flash-lite`).

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore; Gemini API models work on Android 7.0+).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.3

Adds **Gemini API (BYOK)** support—letting you use **Gemini 4 Hydrogen**, **3.5 Flash-Lite**, **4 Neon**, or **4 Carbon** right inside the draggable Neural Expressive popup with your own Google AI Studio API key—plus fixes on-device Nano **error code 4** on photo-heavy games like Farflung and fixes Nano refusing to give direct answers. It installs over 1.16.2 and keeps all your games, scores, and settings. If you're on 1.16.2, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Gemini API (Cloud · BYOK) in Agentic Assistance.** Added a lightweight, zero-dependency streaming SSE client (`GeminiApiClient`) supporting **Gemini 4 Hydrogen** (`gemini-4-hydrogen`), **Gemini 3.5 Flash-Lite** (`gemini-3.5-flash-lite`), **Gemini 4 Neon** (`gemini-4-neon`), and **Gemini 4 Carbon** (`gemini-4-carbon`). Paste a free Google AI Studio API key in **Settings → Game Enhancements → Agentic Assistance** (stored locally on your device only, never exported in backups) with one-tap **Save**, **Test**, and **Clear** controls.
- **Automatic 4-step fallback ladder for on-device AICore error code 4.** When Android AICore rejects a request (`REQUEST_PROCESSING_ERROR`, `INVALID_INPUT_IMAGE`, `REQUEST_TOO_LARGE`, `NOT_SUPPORTED`, or `RESPONSE_GENERATION_ERROR`) before streaming begins, `GeminiNanoHelper` now automatically retries across: (1) `768px` screenshot + page text, (2) compact `512px` screenshot without scraped DOM text, (3) text-only with visible page text, and (4) minimal text-only with just the game name and your question.
- **Direct answers when asked & plain-English errors.** Updated `GeminiNanoHelper.buildPrompt` so Gemini Nano gives direct answers/guesses whenever you ask (only withholding the answer if you specifically ask for a hint or clue) and replaced raw numeric error codes with clear messages.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.2

Fixes on-device AI model detection (**Agentic Assistance** / Gemini Nano via Android AICore) on Pixel and other AICore-capable phones in release builds. It installs over 1.16.1 and keeps all your games, scores, and settings. If you're on 1.16.1, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Fixed ML Kit `ComponentRegistrar` constructor stripping under R8 full mode.** Added `-keep class * implements com.google.firebase.components.ComponentRegistrar { public <init>(); *; }` to `app/proguard-rules.pro` so `MlKitComponentDiscoveryService` can instantiate `CommonComponentRegistrar`, `TextRegistrar`, and `VisionCommonRegistrar` in minified release builds—fixing the `NullPointerException` when `Generation.getClient()` looked up `SharedPrefManager` from `MlKitContext`.
- **Upgraded `kotlinx-coroutines-android` to `1.11.0` & added AICore first-contact retry.** Probing now checks the default `Auto` AICore client first and retries once after `250ms` if AICore hits a first-contact binding race.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.1

Fixes an instant startup crash introduced in 1.16.0 on devices with Android AICore / minified release builds. It installs over 1.16.0 (or 1.15.3) and keeps all your games, scores, and settings.

## Changes
- **Fixed instant crash on launch.** Removed the eager startup call to `requestGeminiNanoStatus()` inside `renderSettings()` so Dailies never touches Android AICore / ML Kit GenAI on cold start—model scanning now runs lazily only when you open **Settings → Game Enhancements** with Agentic Assistance enabled (or tap **Rescan**).
- **Hardened Agentic Assistance coroutines & R8 rules.** Made `geminiScope` lazy with a `CoroutineExceptionHandler` in `HubActivity` and `GameActivity`, wrapped `GeminiNanoHelper` client creation and status checks in full `try/catch (Throwable)` guards, and added R8 keep rules for `com.google.mlkit.genai.**` and AICore `Parcelable` `CREATOR`s.
- **Minified release-APK launch smoke test in CI.** Added an automated install-and-launch check for the minified release APK on the Android 14 emulator so release-only startup crashes are caught before shipping.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.16.0

Added the new **Settings → Game Enhancements** suite—featuring smart per-game **Play Tomorrow's Puzzle (+1 Day)**, **Keep Screen Awake**, **Mute Game Audio**, **Smart Timer Pause**, a **Collapsible Game Bar**, and on-device **Agentic Assistance** powered by Android AICore—plus uniform icon and text spacing across all Settings menus. It installs over 1.15.3 and keeps everything, every setting included. If you're on 1.15.3, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Play Tomorrow's Puzzle (+1 Day) with Smart Unlock.** Only activates per-game after today's real puzzle is logged as Completed or Failed—unfinished games stay on today's real device clock. Eligible `+1d` cards on the Daily Hub display a dashed accent outline, `⏭ +1d` pill, and `Play +1d` button, auto-detect server-clock games if a `+1d` share duplicates today's puzzle, and include a sub-option to **Open NYT +1d games in Dailies** while keeping today's NYT games in the NYT Games app.
- **Keep Screen Awake, Mute Game Audio & Smart Timer Pause.** Added `FLAG_KEEP_SCREEN_ON` in the WebView game player, document-start audio muting (`<audio>`, `<video>`, Web Audio API, and `speechSynthesis`), and a settings-only Smart Timer Pause that advances in-game clocks only while actively typing or touching (compatible with `krillion.io` and composable with `+1 Day` date spoofing).
- **Collapsible Game Bar.** Added a Material 3 Rounded tuck-to-top bar toggle in the WebView player paired with a translucent pull-down pill to maximize play space.
- **On-Device Agentic Assistance.** Integrated Android AICore (`com.google.mlkit:genai-prompt`) with an **On-Device Model** picker submenu (`Nano 4`, `Nano 3`, `Gemma`, etc.), one-tap model download/rescan, animated waving multi-color Gemini sparkle in Settings and the Game Player, and a freely draggable **Google Neural Expressive** floating chat popup that reads the unobstructed game underneath via `PixelCopy` and closes only by tapping the top bar button again.
- **Uniform Settings Icon & Text Spacing.** Standardized all Settings section headers to an identical `8px` horizontal icon-to-text gap and `3px` vertical title-to-subtitle gap, and balanced the Account Syncing icon's optical padding to match the rest of the Material icons.

## Requirements
- Android 7.0 or newer (on-device Agentic Assistance requires Android 8.0+ with Android AICore).
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.15.3

Upgraded **Calendar** and **Weekly Recap** swiping to smooth, continuous, velocity-matched two-panel slides matching the main app pager—so outgoing months and recap tiles glide all the way off-screen at your finger's release speed while incoming panels slide in right beside them. It installs over 1.15.2 and keeps everything, every setting included. If you're on 1.15.2, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Continuous two-panel Calendar swiping.** Removed the 1-frame animation delay, short ghost fade-out, and abrupt incoming pop-in in `shiftCalendarMonth`. Both the outgoing month (`.cal-ghost`) and incoming month (`#calendarDaysGrid`) now move together across the full card width on the same velocity-matched `Pager.settleCurve` curve (`250–360ms`), with crisp non-fading drag under your finger and a softer `280ms` snap-back.
- **Continuous two-panel Weekly Recap swiping & buttons.** Added `shiftRecapWithSlide`, cloning the outgoing `.recap-swipe` boxes into a positioned `.recap-ghost` before `renderRecap()` so the outgoing week glides off-screen instead of vanishing on finger lift, while the incoming week slides in seamlessly beside it (also applied to the `‹` / `›` week buttons).

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.15.2

Brought **edge-to-edge display** to the in-app **WebView game player** (extending seamlessly behind camera cutouts and the transparent gesture pill while keeping top controls, prompts, and the keyboard clear), added a **frosted translucent top banner** across Light, Dark, and AMOLED themes, and upgraded every scroll, dropdown, search, Settings fold, and swipe animation to feel fluid and 120fps—including fixing stutter on large Settings menus and the dark-mode Settings background flash. It installs over 1.15.1 and keeps everything, every setting included. If you're on 1.15.1, you can install it from **Settings → About → Check now** (or by pulling down on the Daily Hub).

## Changes
- **Edge-to-edge in-app WebView game player.** Migrated `GameActivity` to modern `enableEdgeToEdge(...)` with `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` (API 30+) / `SHORT_EDGES` (API 28–29) and removed the opaque bottom dead-zone padding when the keyboard is closed, letting games bleed behind the transparent gesture navigation pill while keeping the top bar, floating prompts, banners, popup dialogs, and soft keyboard clear of system bars and cutouts.
- **Frosted translucent top banner.** Updated `.app-topbar-shell` and `.add-page-topbar` with a GPU-friendly translucent frosted blur (`blur(12px)`) across Light, Dark, and Pure Black (AMOLED) themes while keeping the rest of the Hub layout unchanged.
- **Fluid 120fps dropdown, search, and Settings fold animations.** Replaced per-frame `grid-template-rows` layout reflows in the Daily Hub result preview dropdown with single-pass GPU FLIP (`translate3d` + `opacity`), animated opening/closing the Daily Hub search box with GPU FLIP and `requestAnimationFrame`-deferred input focus, kept folded Settings section bodies warm (`height: 0; visibility: hidden; contain: strict`) to eliminate stutter on large menus like **Display** and **Account Syncing**, and fixed the dark-mode Settings background flash by painting `html` with `--md-surface` and promoting the radial glow layer (`body::before`) to its own persistent GPU layer.
- **Smoother app page, Calendar, Weekly Recap & Score History swiping.** Coalesced `touchmove` updates to `requestAnimationFrame` across all swipe surfaces, migrated tab page settling (`Pager.settle`) to zero-reflow Web Animations API (eliminating 5 forced `getComputedStyle` flushes on finger lift), cached container widths and history page counts so gestures never force layout or re-paginate mid-drag, switched to recent-window flick velocity, and added gentle rubber-band resistance at swipe boundaries.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.14.3

Added mistake-based and hint-based score tracking for **Connections** (`0–3` mistakes = Completed, `4` mistakes = Failed) and **Strands** (`💡` hints used, fewer is better), a theme-colored **"All done!"** header badge when every game is completed for the day, instant first-tap response during tab transitions, and full **Light**, **Dark**, and **Pure Black (AMOLED)** theme support across **Continue with Apple**, **Continue with work or school**, and the NYT Sign-In back button. It installs over 1.14.2 and keeps everything, every setting included. If you're on 1.14.2, you can install it from **Settings → About → Check now**.

## Changes
- **Connections mistake & Strands hint scoring.** **Connections** (and **Connections: Sports Edition**) is now categorized under **Fewest mistakes** and logs `0 mistakes`–`3 mistakes` for completed grids (fewer is better) while categorizing `4` mistakes as **Failed** across **Today's result**, **Score History**, averages, and personal bests. **Strands** is now categorized under **Fewest hints** and counts `💡` lightbulb emojis in share grids (`0 hints`, `1 hint`, `2 hints`…; fewer is better). Existing added games and past logged results update automatically.
- **"All done!" top header badge.** When every added non-archived game is marked **Completed** for the current day, the green `N ready` pill in the top bar switches to **"All done!"** styled in your active theme accent (including Dynamic Wallpaper, Champagne Gold, Star Ruby, Light, Dark, and AMOLED palettes).
- **Instant fast-click response across tab & page transitions.** Incoming tab pages (**Daily Hub**, **My Results**, and **Settings**) now accept pointer hit-testing immediately as soon as a swipe or bottom-dock switch commits and finalize cleanly on `pointerdown` / `touchstart`, so a fast tap right after scrolling from **My Results** to **Settings** (or into any other tab, themed dropdown, or closing full-screen sheet) opens on the first click.
- **NYT Sign-In Apple SSO, Work or School SSO & back button polish.** Scoped NYT Lire custom CSS strictly to `myaccount.nytimes.com`, added adaptive **Light**, **Dark**, and **Pure Black (AMOLED)** rendering across **Continue with Apple** (`appleid.apple.com` / `account.apple.com` / `idmsa.apple.com`) and **Continue with work or school** (`sso.nytimes.com` Auth0 & downstream identity providers), and preserved translucent RGBA border alpha in `ThemePrefs.parseColor` so the **Sign in to NYT Games** back arrow circle matches every other back button in the app without a colored ring.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.14.2

Fixed **New York Times Games** email verification codes not being delivered through the in-app sign-in flow (including Google-linked accounts switching to a password), and styled every NYT sign-in sub-menu, one-time verification screen, status toast, and wrong-code error banner to match your active Dailies theme and **Google Sans Flex** typography with clean multi-line wrapping. It installs over 1.14.1 and keeps everything, every setting included. If you're on 1.14.1, you can install it from **Settings → About → Check now**.

## Changes
- **NYT verification code delivery fix.** Replaced a DNS-resolving host check inside the NYT Sign-In `WebView` navigation handler with a zero-DNS UI-thread-safe check (`SafeHttp.isAllowedWebNavigationHost`) so security/verification frames are never blocked on Android's main thread, stripped Android `WebView` `Version/4.0` User-Agent markers alongside `; wv`, and added an automatic one-time-code bridge for NYT's `Welcome back` → `create a password` flow (which previously navigated to email verification without requesting a code or supplying `flow_name`).
- **NYT Sign-In sub-menus & verification error formatting.** Fixed typography hierarchy, inline `.black-button` action links (`create a password`, `request a new one`), and padding across **Welcome back** (Google-linked accounts), **Verify your email address**, **Log in with code**, **Set a new password**, and **Check your email** sub-views; restyled wrong-code inline alerts (`ErrorContainer` / `unified-error`) and floating status toasts (`ErrorModalBackdrop` / `SuccessModalBackdrop`) with Dailies' theme palette, **Google Sans Flex** font, and full-width multi-line wrapping instead of clipped `21px` containers or `nowrap` overflow.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.14.1

Polished the in-app **New York Times Games Sign-In** page across **Pure Black (AMOLED)**, **Star Ruby**, **Champagne Gold**, **Dark**, and **Light** themes so every form surface, rounded input box, validation message, and SSO button renders cleanly with zero white boxes or clipped borders. It installs over 1.14.0 and keeps everything, every setting included. If you're on 1.14.0, you can install it from **Settings → About → Check now**.

## Changes
- **NYT Games Sign-In AMOLED & Star Ruby visual fix.** Cleared NYT's inner white form containers (`FormBox` / `StyledForm`), applied `border-box` card sizing so the `24px` rounded sign-in card sits cleanly inset above the page footer instead of stretching across the bottom of the screen, styled NYT's `FieldBox` wrappers directly as `16px` rounded theme-tinted obsidian inputs (eliminating outer `3px` corner artifacts, hidden honeypot input bars, and boxy alert pills while keeping Step 2 `Edit` / `Show` controls sharp), restored high-contrast text and Apple icon fills inside **Continue with Apple**, **Continue with work or school single sign-on**, and **Log in without password** buttons, themed registration consent checkboxes and labels, disabled WebView algorithmic darkening interference, and hardened `DOCUMENT_START_SCRIPT` injection so styles apply before first paint across every step.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.14.0

**New York Times Games Account Syncing** in a new **Settings → Account Syncing** section — sign in directly to your NYT account on a full-screen themed sign-in page with Android predictive back, pick which NYT games to sync, add them straight to your **Daily Hub**, auto-sync new solves on app open and right before streak reminders, and backfill your historical NYT solves and share grids. It installs over 1.13.2 and keeps everything, every setting included. If you're on 1.13.2, you can install it from **Settings → About → Check now**.

## Changes
- **New York Times Games Account Syncing (`Settings → Account Syncing`).** Added an in-app NYT Games sign-in menu page styled with Dailies' bundled **Google Sans Flex** typography, active Material 3 color theme (including Light, Pure Black AMOLED, Champagne Gold, Star Ruby, and Dynamic Wallpaper), and Android predictive back gesture (using your first-party `NYT-S` session cookie kept strictly on-device, while silently hiding WebView-incompatible Google OAuth controls), a per-game sync selector across all 8 server-synced NYT games (**Wordle**, **Connections**, **Strands**, **Mini Crossword**, **The Midi**, **The Crossword**, **Spelling Bee**, and **NYT Sudoku**), and a one-tap **Add selected games to Daily Hub** action.
- **Automatic progress sync on app open & before streak reminders.** When signed in with **Sync New Progress Automatically** enabled, opening or returning to Dailies checks your selected NYT games, marks newly solved or completed puzzles for the day, reconstructs their share grids / solve times into **Score History** and **Today's result**, and updates your streaks — plus runs a lightweight check right before background **Streak Reminders** fire so solving a puzzle in the NYT app or on another device never triggers a false reminder. Includes a manual **Sync now** button.
- **Historical NYT Data Import.** Import your past NYT Games history (**Last 30 days**, **Last 90 days**, **Last 1 year**, or **All history**) with live progress and cancellation, mapping Eastern-anchored evening resets (**Mini Crossword**, **The Midi**, and **The Crossword** at `22:00 America/New_York`) onto their exact Dailies cycle dates across timezones while preserving any days already logged as **Completed** or **Failed** in Dailies.
- **Crisper splash-scale vector app icons.** Rebuilt the 8-lobe star badge and 4-point sparkle curves across all 23 launcher icons, the Android 13+ monochrome themed icon, notification icon, in-app header/picker SVGs, and PWA icons using an exact $C^1$ polar spline (`288dp` splash-resolution `VectorDrawable` bounds), and converted **Champagne Gold** and **Star Ruby** adaptive launcher icons from raster PNGs to pure scalable `VectorDrawable`s so edges stay razor-sharp when enlarged on Android's launch splash screen.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.13.2

Brighter, crisper `1.5px` theme-tinted **AMOLED** outlines across every card, header, modal, bottom navigation dock, and in-game player bar, plus accurate **Minute Cryptic** hint scoring (fewer hints = better score, including already-logged results) and primary-metric precedence across multi-metric daily games. It installs over 1.13.1 and keeps everything, every setting included. If you're on 1.13.1, you can install it from **Settings → About → Check now**.

## Changes
- **Brighter, crisper AMOLED outlines.** Upgraded Pure Black (**AMOLED**) borders from faint `1px` `28–30%` hairlines to crisp `1.5px` high-luminance theme-tinted rims (`56–68%` `--md-primary` blended with `0.24–0.30` white highlight, plus matching `1.5dp` theme-tinted edges on the native in-game player bar and result sheets) across outer cards, the Daily Hub hero card, top headers, modals, dropdown menus, inputs, checkboxes, notifications, and the floating navigation dock — while keeping inner card buttons, chips, and countdowns borderless and ring-free.
- **Minute Cryptic hint scoring & multi-metric game accuracy.** Fixed **Minute Cryptic** (`minutecryptic.com`) recording elapsed timer duration instead of hints used: Minute Cryptic now sets its format to **Fewest hints**, records `0 hints`, `1 hint`, `2 hints`, … (covering standard shares with or without timer, early-solver shares, member clues with `Hints` + `Letters revealed`, and circle-row par summaries) with lower hint counts ranking strictly better, and automatically re-evaluates previously logged Minute Cryptic shares. Audited multi-metric games across the catalog so primary scores (guesses, points, `Score:`, strokes, relative golf par, steps, words found, and off-by distances) always take precedence over secondary elapsed solve clocks (while preserving time-first puzzles like **Squaredle** and **Sudoku**), stripped quoted clue/theme lines so embedded fractions/times/phrases never hijack score or failure parsing, fixed `N/M points` numerator parsing (**Thrice**), and guarded decade tokens (`80s`, `1990s`), `$12m` currency values, and `Avg.` / `Par:` reference stats.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.13.1

Refined **AMOLED** surfaces with theme-tinted card hairlines on pitch-black `#000000` cards, soft theme-tinted inner containers, and flush borderless inner controls that eliminate clustered white rings while letting your chosen color theme shine across every tab and modal. It installs over 1.13.0 and keeps everything, every setting included. If you're on 1.13.0, you can install it from **Settings → About → Check now**.

## Changes
- **Theme-tinted rims on pitch-black AMOLED cards.** Outer cards, the Daily Hub hero summary, floating modals, dropdown sheets, and the floating bottom navigation dock now carry subtle `--md-primary`-tinted hairline rims on `#000000` (with **Bottom Bar See-Through** continuing to fade the dock edge smoothly toward clear glass), so every preset theme — including **Champagne Gold**, **Star Ruby**, and device wallpaper colors — remains clearly recognizable in AMOLED mode.
- **Borderless inner controls & flush countdowns (zero clustered white rings).** Removed the `1px` white rings around game-card countdowns, reorder arrows, gear buttons, quick-complete buttons, avatars, filter/history chips, top-bar status badges, score stat pills, and completed-result toggles — rendering countdowns and ghost actions flush on the card surface and giving secondary buttons and calendar/stat tiles soft theme-tinted obsidian fills (`--md-container-low` / `--md-container-high`), while preserving crisp outlines when **High Contrast** accessibility mode is enabled.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.13.0

A **Today's result** dropdown on completed Daily Hub cards, a full-screen **Achievements** page with Android Predictive Back, background GitHub update checks on app open plus opt-in hourly phone notifications, crisper **AMOLED** edge and control visibility, sequential front-only timers for stacked notifications, reliable **Globle** auto-detection, and combined `×` counts on the Completion Calendar. It installs over 1.12.1 and keeps everything, every setting included. If you're on 1.12.1, you can install it from **Settings → About → Check now**.

## Changes
- **Daily Hub completed-result dropdown & full-screen Achievements page.** Completed games with a logged result now show a **Today's result** dropdown right on their Daily Hub card (standard and compact) summarizing today's score alongside the formatted share result and a one-tap **Copy** button. Moved **Achievements** into its own full-screen page (with Android 14+ predictive back swipe-to-peek and stacked tier-detail dialogs), opened from a **View achievements** button directly below **Score History**.
- **Background GitHub update checks & hourly phone notifications.** Dailies now checks GitHub Releases in the background upon opening the app and notifies you when a newer version is out, while **Settings → About → Check for Updates** now runs an hourly background `WorkManager` check (`UpdateCheckWorker`) that sends a notification straight to your phone when a new release is published.
- **AMOLED edge & UI visibility overhaul.** Consolidated conflicting `[data-amoled="true"]` rules and paired true `#000000` OLED surfaces with stepped obsidian inner containers (`#07070B`–`#232330`) and crisp accent-tinted hairline borders so cards, unplayed calendar cells, modal sheets, dropdown menus, inputs, ghost buttons, chips, sliders, toasts, and floating navigation docks never crush into black.
- **Sequential stacked notifications, Globle auto-logging & Calendar counts.** Stacked in-app notifications now run individual countdown timers only while at the front of the stack (`depth === 0`) so queued notifications no longer clear all at once; fixed **Globle** auto-logging where the Statistics popup's sibling `Practice` CTA button tripped `isNonDailyModeScreen()` (plus SPA `pushState` route tracking from `/` to `/game` and `about:blank` ad-frame filtering); and combined **Missed** and **Failed** counts under a single `×` marker in the Completion Calendar's **Current** and **Plays** boxes.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.12.1

Cleaner **Brushed Champagne Gold** and **Star Ruby** app icons and Dark / Light / AMOLED surfaces, expanded score & personal-best accuracy across multi-keycap grids, golf, word-hunt, and quiz puzzles, smarter duplicate and catalog maintenance, and reliability fixes across the Hub, Web PWA, in-game hooks, and Android shell. It installs over 1.12.0 and keeps everything, every setting included. If you're on 1.12.0, you can install it from **Settings → About → Check now**.

## Changes
- **Cleaner Brushed Champagne Gold & Star Ruby themes and app icons.** Reworked the **Gold** and **Ruby** launcher icons across all adaptive, round, and legacy densities — replacing Gold's heavy inner bevel and dark ink cutouts with a satin brushed champagne fluted badge and crisp cream four-point stars on warm obsidian, and replacing Ruby's busy facet strokes with a silky deep crimson scalloped badge and crisp white stars on wine-black. Refined **Gold** and **Ruby** Dark, Light, and AMOLED surfaces in `app.css` while preserving semantic emerald **Completed** calendar cells on **Star Ruby** so completed days stay clearly distinct from red **Missed / Failed** days and **Today** rings.
- **Score parsing, personal-best & duplicate-detection refinements.** Fixed keycap `10` (`🔟`) normalization, spaced and gridless `∞` fractions, URL path normalization (`?`, `#`, `..`), and DST reset-boundary offsets; exempted **Coffee Golf** and `0/M` `Hints` / `Mistakes` lines from false failures; added accurate scoring and polarity for multi-keycap **Quordle** / **Octordle**, `Quizle 10/10`, `Bandle 1/6`, `#waffle`, `PokéDoku`, `Thrice` arrows, `Bracket City`, `Squaredle`, `TimeGuessr` (`Pinpoints:`), explicit `pts` vs. **Spelling Bee** / **Letter Boxed** `words`, and `Top 100%`; improved `nonDaily` tracked days, `timeMs` personal bests, `periodRecap` auto-missed filtering, `toughDays` `hi:M`, and `learnScoreFormat`; and tightened `findSameGame` and `findDuplicateByResult` against colliding catalog titles, brand/mode URL conflicts, contractions, SEO hashtag clouds, and `f:M` ↔ `gM`/`hi:M` mismatches.
- **Catalog hygiene & multi-game link protection.** Cleaned `KnownGames.CATALOG` to 947 verified live entries (removing bogon IPs, merging duplicate `Chess.com Daily`, fixing typos and clipped descriptions, and deprioritizing `.dead` entries in search), guarded multi-game domains from root-collapse in `CatalogLinkChecker` and `KnownGames.applyLinkUpdates`, and hardened `isPublicWebHostname`.
- **Hub, Web PWA & in-game hook reliability.** Added a `file:`-compatible CSP meta policy, guarded `nonDaily` notification toggles, wired `findKnownGame` across all add/import/restore duplicate checks, cleared Add/Edit page timers and suggestion menus cleanly on Back / `Escape`, adopted redirected `effectiveUrl` after gameplay, flushed pending saves on **Back up now**, and cleared manual-edit locks when tapping **Scrape Site**. Improved `cookie-hide.js`, `pull-refresh.js` (Shadow DOM `composedPath()`), `select-menu.js` (`DailiesSelect` Back handling), `share-hook.js` (native `String` capture, synthetic `copy` events, ancestor visibility checks, touch-click debounce, and bounded mutation reschedules), and Web PWA install-hint z-index, `theme-color` sync, and versioned SW navigation caching.
- **Android shell, network, backup & worker hardening.** Persisted and returned `effectiveUrl` in `InFlightGameSession` / `GameActivity`, widened popup gesture windows (`1500ms`), restricted `intent://` fallbacks to main-frame navigations, enforced ad-blocking and user-gesture checks on downloads, refreshed logged-result and preload state in `onResume`, cancelled timed-out `PageRenderer` jobs in `finally`, blocked non-favicon `http(s)` requests in the Hub `WebView`, moved `AppIcon.apply` off the UI thread, guarded `.bak` rotation with `looksComplete`, capped `ScreenshotReader` (`32 MB`) and `SharedLinkParser` (`32 KB`), and hardened `SafeHttp`, `PageCache`, `GamePrewarmer`, `DailyRefreshWorker`, `ResetAlarms`, `StreakReminders`, `UpdateCheck`, `UpdateInstaller`, and Android Auto Backup rules.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.12.0

A full-screen **Add / Edit Daily Game** page with Android Predictive Back and live **Game Title** search across 952 daily games, overhauled score & personal-best tracking across quiz grids, percentiles, golf par, and keycap formats, reliable **Globle** auto-logging, and UI polish across stacked notifications, the Completion Calendar, and **Today's results**. It installs over 1.11.2 and keeps everything, every setting included. If you're on 1.11.2, you can install it from **Settings → About → Check now**.

## Changes
- **Full-screen Add / Edit Game page & Android Predictive Back.** Replaced the centered Add/Edit dialog with a full-screen page sitting flush on the same surface plane as the header (`max-w-3xl` matching Daily Hub & Settings), and wired Android 14+ predictive back edge-swipe callbacks (`OnBackPressedCallback` → `window.onBackGesture*`) so swiping back smoothly scales and peeks the underlying page.
- **952-game catalog & live Game Title search.** Added 887 verified live daily games (952 total after deduplication, with rotating background link maintenance in `CatalogLinkChecker`), removed `"Or pick from popular daily games"`, and turned **Game Title** into a live search box using Dailies' unified `.tsel-menu` / `.tsel-item` dropdown style that auto-fills URL, category, target format, reset schedule, and notes.
- **Overhauled score & personal-best tracking.** Fixed higher-is-better `N/M` quiz and grid polarity (`Immaculate Grid 9/9:`, `Statle 6/10`, `Pricier`, `Betweenle`, `HistoriaQuest`, `Faultline`) so higher scores outrank lower ones, format averages as `X.X/M`, and never falsely unlock *Hole in one*, *Two-guess wonder*, or *Clutch*; added parsing and proper best-score polarity for **Globle** (`= N`), keycap digits (`7️⃣ guesses`), `Absurdle N/∞`, `on the first try`, label-first counts, `N out of M`, sum `= N`, `top X%` (lower is better), golf `under/over par`, `off by N`, `Rarity: N`, and word-hunt totals (`Words: N` / `N words found`); guarded `#N / M moves` (`Glide`) against `N/M` misreads; stripped `"Better than X% of players"` blurbs; and improved `isFailedShareResult` for give-up shares and `Vowelless` partial-credit scores.
- **Reliable Globle auto-logging & UI polish.** Enabled initial-load `MutationObserver` scans, Android IME `<form>` `submit` listeners, trailing fade-in scans, and scroll-safe `Share` button tracking in `share-hook.js` for **Globle**; aligned stacked notification cards horizontally (`0deg` rotation/skew) with progressive width narrowing; unified **Missed** and **Failed** calendar days under a single red highlight and `Missed / Failed` legend; removed the `"Include emoji grids"` toggle on **Today's results** so emojis are always preserved; and elevated `#toastContainer` with top clearance on `#modalTodayResults` so the `"Copied"` notification never collides with the modal box.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.11.2

Expanded 2-column Completion Calendar summary cards that keep **Current** and **Plays** on a single line, and a distinct Cobalt Blue highlight for **Failed** days so it never blends with Gold, streak amber, or **Missed** red. It installs over 1.11.1 and keeps everything, every setting included. If you're on 1.11.1, you can install it from **Settings → About → Check now**.

## Changes
- **Expanded 2-column Calendar summary tiles.** Removed the redundant **Best streak** tile from the Completion Calendar (best streak remains displayed right below in **Score stats** and in the Weekly/Monthly Recap) and switched the calendar's summary strip to a 2-column layout (`.stat-tiles.cal-tiles`) so **Current** and **Plays** expand cleanly without wrapping onto multiple lines.
- **Distinct Cobalt Blue highlight for Failed days.** Replaced the warm orange/amber highlight (`#f59e0b` / `#fde68a` / `#d97706`) used for **Failed** outcomes across calendar cells, status pills & legend dots, day detail chips, Score History badges, and the manual log picker with crisp Cobalt Blue (`#3b82f6` / `#60a5fa` / `#bfdbfe` on dark & AMOLED, `#2563eb` / `#1e40af` on light), keeping **Completed**, **Failed**, and **Missed** unmistakably distinct across every theme (including Gold and Ruby).

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.11.1

Reliable link, icon, and page checks for Cloudflare-protected games (such as **FE Guess**), occasional background link maintenance for the built-in **Popular Daily Games** list, and a clearer floating navigation dock. It installs over 1.11.0 and keeps everything, every setting included. If you're on 1.11.0, you can install it from **Settings → About → Check now**.

## Changes
- **Fixed link, icon & page checks on CDN-protected games.** Added an invisible Chromium `WebView` (`PageRenderer`) fallback to **Check links**, **Refresh icons** (including same-origin icon byte caching via `FaviconCache.put`), and **Check Game Pages for Changes → Check now**, plus explicit TLS SNI and browser navigation headers in `SafeHttp`, so sites like `fe-guess.com` that block plain `HttpURLConnection` requests with HTTP `403` verify and refresh cleanly.
- **Background link maintenance for Popular Daily Games.** Scheduled a lightweight biweekly `WorkManager` pass (`CatalogLinkChecker`) on unmetered Wi-Fi with battery not low to check all 69 pre-suggested games in `KnownGames.CATALOG`, automatically adopting permanent (`301`/`308`) or cross-domain moves, healing `404` subpaths to working site roots, and hiding genuinely dead (`404`/`410`) sites while ignoring login/paywall redirects and `403` CDN walls.
- **Clearer floating bottom navigation dock.** Reduced `.m4-floating-dock` backdrop blur by another 20% (`4.8px` → `3.84px`).

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.11.0

Faster game preloading, distinct **Failed** vs. **Missed** outcome tracking, smarter duplicate game prevention across URLs and logged results, and more reliable automatic result capture & player polish. It installs over 1.10.3 and keeps everything, every setting included. If you're on 1.10.3, you can install it from **Settings → About → Check now**.

## Changes
- **Faster game preloading & idle cache warming.** Fixed same-origin ES `<script type="module">` CORS handling in `PageCache` so preloaded Vite, Webpack, and Next.js bundles load directly from cache; expanded subresource discovery (`import`/`export ... from`, Next.js `_buildManifest.js`, `modulepreload`, and CSS `url(...)`) across a parallel worker pool with raised cache budgets (`96` files / `18 MB` per game); scheduled reset preloading even for muted games; and added a detached, script-disabled Chromium HTTP/TLS cache warmer (`GamePrewarmer`) while the hub is idle.
- **Distinct Failed vs. Missed outcome tracking.** Separated attempted losses (**Failed** — such as `X/6`, 4 Connections mistakes, `"Next time"`, or selecting **Failed** in `#returnPrompt` / `#modalLogScore`) from unattempted or unfinished days (**Missed**). Both break the active streak (`0d`) and count against win rate without incrementing wins, while surfacing distinct amber **Failed** and rose **Missed** states across Daily Hub cards, the 4-tile Completion Calendar, day detail sheets, Score History filter chips, and shared digests; starting a game without finishing keeps it **Ready** while live and rolls over to **Missed** at reset.
- **Smarter duplicate game prevention (URLs & logged results).** Canonicalized entry subpaths (`/game`, `/play`, `/daily`, `/today`, etc.), wired cross-domain `KnownGames` aliases, and enforced duplicate checks across Add/Edit, Popular Games, Share → Dailies, shared friend lists, Trash restore, and JSON backup imports while keeping multi-game portals (`nytimes.com/games/wordle` + `/connections`, LinkedIn, Puzzmo, LoLdle modes) separate — plus added result-signature duplicate detection (`shareResultSignature` / `findDuplicateByResult`) offering to **Merge** or **Keep separate** when a newly added game's logged result matches an existing game's format, style, and puzzle epoch.
- **Below-the-fold result capture & quiet player re-entry.** Added unclipped below-the-fold button probing, debounced touch-scroll scanning, split-node completion header recognition (`"KRILLION Dive # 102 complete"`, `"The Mystery Country is ..."`), `Today's guesses` stat-pair matching, and `disabled`/`opacity` container transition watching so games like **Globle** and **Krillion** auto-capture reliably; re-entering a game already marked **Completed** (with a logged result) or **Failed** for the active cycle now hides the player's top-bar **Log** pill, disables the auto-logger and clipboard watcher, and skips the **Finished?** prompt on exit.
- **Stacked toast deck, Cloudflare scraper fix & UI polish.** Stacked simultaneous in-app notifications into a skewed card deck (`+N` badge + swipe-to-dismiss) where every toast runs an independent `4.5s` timer; stopped passive Cloudflare JSD telemetry scripts (`fe-guess.com`) from triggering false `"blocked (200)"` health alerts; kept the active filter unchanged when tapping the header **Ready** pill back to the Daily Hub; softened bottom dock backdrop blur by 20%; updated **Settings → Display → Theme** subtext; and configured side-by-side `Dailies Debug` (`.debug`) development builds.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.10.3

Smarter automatic result logging, upgraded URL site scraping for custom daily games, and the **My Results** tab update. It installs over 1.10.2 and keeps everything, every setting included. If you're on 1.10.2, you can install it from **Settings → About → Check now**.

## Changes
- **More reliable automatic result logging.** Extended post-input finish watching for games with 30–45s finish animations (such as Farflung), recognized word-based countdowns (`"opens in 9 h 12 m"`) and visibility/attribute modal transitions, filtered below-the-fold FAQ/SEO prose and live gameplay progress counters (`0/9 Fields`, remaining guesses) so in-progress games never trigger early result prompts, blocked Practice / Unlimited / Replay / Archive / `∞` rounds from logging as today's Daily, and added support for `aria-label` / icon-only Share buttons, `localStorage` completion cues, pre-populated share boxes, and two-step Share → Copy menus.
- **Smarter URL site scraping.** Fixed bare-origin relative bundle/manifest/icon URL resolution and prioritized app bundles over vendor scripts; expanded reset time & time zone extraction (`German time`, `Berlin`, `Toronto`, `Brazil`, Asian/Oceania zones, prepositions like `"in your local time"`, fixed `UTC±offset` conversion, and Luxon/Day.js bundle hints); added rich **Target Format / Par** detection (`37 guesses`, written numbers like `four mistakes` / `five prompts`, `50,000 points`, `Fastest time`, `Most points`, `Fewest guesses`, `Fewest strokes`); refined concise how-to-play descriptions; and switched category detection to weighted scoring with native **Gaming & RPG** and **Custom Daily** support.
- **My Results tab.** Renamed the middle navigation tab from **Streaks & Log** to **My Results**.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.10.2

Daily Hub spacing, Gold & Ruby theme polish, navigation bar stability, numeral kerning, and monochrome achievement badges tuned on Google Pixel 11 Pro XL. It installs over 1.10.1 and keeps everything, every setting included. If you're on 1.10.1, you can install it from **Settings → About → Check now**.

## Changes
- **Balanced Daily Hub spacing & default All view.** Restored clean vertical and horizontal breathing room between the **Today's Progress** hero card, the **All / Ready / Done / Search / Sort** row, game cards, inline action buttons, and the split floating bottom dock, and ensured the Daily Hub always opens on **All**.
- **Brushed Champagne Gold match, concentric Ruby & Gold rims, and steady nav labels.** Synchronized the **Gold** theme palette directly to the Gold app icon's Brushed Champagne tones (`#CBA854` / `#EBD796` / `#FFF8DF` / `#8C6D28`), unified all filled **Ruby** and **Gold** buttons onto a concentric `1px` `border-box` rim with centered glow (eliminating top-edge crescents), and switched the sliding tab indicator to translucent burnished-gold / star-ruby glass so bottom navigation text never flips color while swiping.
- **Crisp proportional numerals, monochrome achievements & streamlined Recap.** Replaced gradient-clipped and fixed-width `tabular-nums` streak/stat counters with uniformly lit proportional `Google Sans Flex` numerals (fixing the `"1"` in `21d` while keeping live countdown clocks tabular), converted *On a roll* and *Speed run* achievements to monochrome outline SVG badges so all 24 achievements match, and removed the **Share text** / **Share card** buttons from **Weekly Recap**.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.10.1

UI, motion, layout, and theme refinements tuned for Google Pixel 11 Pro XL (and smooth down to 360 px). It installs over 1.10.0 and keeps everything, every setting included. If you're on 1.10.0, you can install it from **Settings → About → Check now**.

## Changes
- **Persistent, interactive header & cleaner Daily Hub.** Pinned the **Dailies** header (`#appHeader`) across all three tabs with interactive **Ready** (tap to filter or jump back to ready games) and **Top streak** (tap to jump to your highest-streak game's calendar) pills alongside **Results**; made the Filter / Search / Sort row non-sticky and seamless; removed card `X` delete buttons; hid `↑`/`↓` reorder arrows outside **Custom order** sort; and allowed **Compact** game cards to wrap full names cleanly without truncation.
- **Zero-stretch boundaries & smoother transitions.** Eliminated elastic over-stretch at scroll and horizontal swipe limits across Android views, main tabs, Calendar, Recap, and Score History; rebuilt Calendar month transitions with a flicker-free ghost cross-slide across constant 6-row grids; and batched Settings accordion expand/collapse into a single smooth layout pass.
- **Monochrome SVG icons, Streaks & Gold/Ruby surface polish.** Kept `🔥` exclusively for streaks and `⚡` exclusively for fastest completion times while replacing every other UI emoji across Achievements, What's New, Recap, cards, toasts, and shared digests with crisp monochrome outline SVGs and clean markers; kept **Achievements** open below **Score History**; paginated **Score History** by whole calendar day (`HubUiHelpers.paginateHistoryByDay`); added modal safe-area clearance; and added warm obsidian **Gold** and wine-obsidian **Ruby** surface undertones synchronized across the native game player and first-frame boot.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.10.0

A Material 3 Expressive design overhaul, matching preset launcher icons for every color theme, and comprehensive reliability and security hardening. It installs over 1.9.6 and keeps everything, every setting included. If you're on 1.9.6, you can install it from **Settings → About → Check now**.

## Changes
- **Material 3 Expressive redesign.** Bundled authentic rounded `Google Sans Flex` (`ROND=100`) fonts across the hub, web app, and native game player; added a **Today's Progress** hero summary card with integrated **Play all**, standalone `26px` tonal game cards with `32%` squircle icons, and a split floating 3-tab pill dock paired with a `+` **Add game** button.
- **Expressive native game player.** Toolbar and sheet pills gently morph on touch; the **Game** switcher, **More** menu, and **Page zoom** dialog now use rounded tonal sheets instead of rectangular system menus; and in-game `<select>` menus match the expressive styling across Dark, Light, AMOLED, High Contrast, Gold, and Ruby.
- **Button, switch & menu alignment overhaul.** Aligned game card actions onto a uniform horizontal centerline, upgraded Settings checkboxes to Material 3 pill toggle switches, fixed multi-column Settings alignment on wider screens, right-aligned compact dropdowns so they never overhang card edges, and unified all 21 hub modals.
- **Matching app icons for all 14 themes.** Added adaptive and legacy preset launcher icons for Iris, Forest, Rose, Teal, Amber, Crimson, Cobalt, Sage, Plum, and Slate alongside Ocean, Sunset, Gold, and Ruby — automatically rotating in sync when **Daily Random Theme** is enabled.
- **Session persistence, auto-logging, ad-blocking & stability fixes.** Active in-flight game sessions now persist across notification taps and activity restarts; `#` puzzle numbers in shared links (such as `Queens #540`) are preserved; and ad-blocking wildcard rules, headless scraping, SafeHttp DNS/redirect checks, streak reminders, and atomic state backups are faster and more resilient.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.9.6

More color themes, daily random theme rotation, a remade Gold icon, and UI polish. It installs over 1.9.5 and keeps everything, every setting included. If you're on 1.9.5, you can install it from **Settings → About → Check now**.

## Changes
- **7 new Color Themes.** Added Teal, Amber, Crimson, Cobalt, Sage, Plum and Slate alongside Iris, Ocean, Forest, Sunset and Rose.
- **Gold & Ruby in the Theme picker.** Unlocked Gold and Ruby themes now appear right inside **Settings → Display → Theme** instead of a separate Accent menu.
- **Daily Random Theme.** Turn on **Daily Random Theme** in Theme settings to rotate through your unlocked pre-made color themes each day (without repeating yesterday's), with the app icon automatically matching.
- **Brushed Champagne Gold icon.** Rebuilt the Gold app icon with crisp pure-vector edges, a silky diagonal specular sheen, and a centered elevation shadow across all launcher densities.
- **UI polish.** Fixed the calendar's today glow clipping on Sunday/Saturday edges and aligned the Reset Alerts card border and button glow with standard app theme colors.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.9.5

A visual refresh for the Ruby and Gold unlocks. It installs over 1.9.4 and keeps everything, every setting included. If you're on 1.9.4, you can install it from **Settings → About → Check now**.

## Changes
- **Radiant Star Ruby accents.** Replaced the coral-pink cabochon Ruby finish with a deep faceted crimson palette, crisp prism rims, vivid crimson glow, high-contrast Light mode tones, and a subtle sheen sweep on primary buttons (disabled when Reduce Motion is on).
- **Crystalline Prism Ruby icon.** Redesigned the Ruby app icon as a 4-plane geometric crystal with a central diamond table, crimson under-glow, and luminous white glints across all launcher densities and the hub picker.
- **Gold accent polish.** Fixed unlocked achievement cards missing their gold border and aligned Gold's completed status pill with the horizontal gold sheen used on buttons.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.9.4

A stability, security and reliability update. It installs over 1.9.3 and keeps everything, every setting included. If you're on 1.9.3, you can install it from **Settings → About → Check now**.

## Changes
- **Fixed sorting by "Next reset".** Sorting the hub by Next reset no longer crashes when you have two or more games.
- **More reliable saves, restores and edits.** Alternate links and embedded game URLs are kept across restarts; restoring or undoing a single game now updates today's status and score properly; editing a past day keeps its real streak; schedule changes no longer leave duplicate log rows; and changes flush to native storage immediately when leaving the app.
- **Smarter streak reminders and backups.** Broken streaks no longer send daily reminders, per-game streak reminders work even when reset alerts are muted, and Android Auto Backup / device transfers no longer copy device-specific backup folder grants or permission flags.
- **Faster, safer game player and scraper.** File exports, screenshot OCR and background preloading/rechecks run off the main thread; blocked popups no longer leak WebViews; headless scraping checks redirects against local/private addresses; icon refreshes only fetch lightweight HTML; and per-site ad-block and zoom settings persist reliably on `.vercel.app`, `.netlify.app` and other shared-host domains.
- **Ad-blocker and web app improvements.** Fixed `$important` rule precedence and `domain=foo.*` matching in the ad blocker, scoped the web app's service worker cache with offline fallback on server errors, and refreshed documentation and third-party notices.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.9.3

A visual polish update for the Ruby app icon and calendar today marker. It installs over 1.9.2 and keeps everything, every setting included. If you're on 1.9.2, you can install it from **Settings → About → Check now**.

## Changes
- **Step-cut Ruby app icon.** Redesigned the Ruby icon (**Settings → Display → App Icon**) as a smooth step-cut gem with bands following the star's shape and catching light from the top left, replacing the earlier wedge facets.
- **Brighter Today highlight on the calendar.** Today's cell on the completion calendar now features a clearer ring, soft inner glow, and subtle outer halo across all themes (including Gold and Ruby).

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.9.2

An in-place accordion Settings update. It installs over 1.9.1 and keeps everything, every setting included. If you're on 1.9.1, you can install it from **Settings → About → Check now**.

## Changes
- **Settings sections open in place.** Tapping any section (**Display**, **Gameplay & Time**, **Game Player**, **Reset Alerts**, **Data & Backup**, **Archived Games**, **About**) expands its options directly on the page instead of navigating to a sub-screen.
- **One section open at a time.** Opening another section smoothly closes the previous one while keeping the tapped heading anchored in view.
- **Clean reset when leaving Settings.** Switching tabs, pressing Back, or tapping **Settings** again collapses open sections so Settings returns to its compact overview next time.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.9.1

A cleaner section-based Settings layout with inline descriptions restored. It installs over 1.9.0 and keeps everything, every setting included. If you're on 1.9.0, you can install it from **Settings → About → Check now**.

## Changes
- **Organized Settings sections.** Grouped Settings into **Display**, **Gameplay & Time**, **Game Player**, **Reset Alerts**, **Data & Backup**, **Archived Games** (when present), and **About**, each with a short summary line.
- **Quick Back navigation.** Return to the main Settings list via the top back button, the system Back gesture, or tapping **Settings** in the navigation bar; deep links into settings (such as **Import Backup** from a data alert) open the target section directly.
- **Inline setting explanations restored.** Removed the `ⓘ` popovers from 1.9.0 so every setting's description is visible directly beneath its label while keeping **Theme**, **App Icon**, and **Accent** as compact single rows.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.9.0

A more compact Settings layout and cleaner game cards on the Daily Hub. It installs over 1.8.13 and keeps everything, every setting included. If you're on 1.8.13, you can install it from **Settings → About → Check now**.

## Changes
- **Single-row Theme, App Icon & Accent pickers.** Consolidated **Theme** (dark/light/system, wallpaper colors, color themes, and pitch-black AMOLED), **App Icon**, and unlocked **Accent** (**Gold** / **Ruby**) into compact summary rows that open dedicated picker dialogs.
- **Tighter Settings spacing.** Reduced vertical padding across Settings rows (~25% shorter overall, and ~50% shorter in **Display**).
- **Cleaner Daily Hub game cards.** Removed the inline **PB** badge from Daily Hub cards so personal bests live cleanly under the completion calendar.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.13

Polished Ruby styling, duplicate-game detection across alternate links, and a quieter all-done celebration. It installs over 1.8.12 and keeps everything, every setting included. If you're on 1.8.12, you can install it from **Settings → About → Check now**.

## Changes
- **Smooth cabochon Ruby finish & even rims.** Replaced stepped red bands on Ruby buttons, navigation highlights, Done badges, calendar days, and progress bars with a smooth crimson gradient and uniform top-and-bottom rim outlines.
- **Duplicate game detection across redirects and embeds.** Adding a URL that redirects to, embeds, or sits on a parent/child path or matching title of a game already in your hub now flags the existing game with a quick **Open** button instead of silently adding a duplicate.
- **Quieter all-done celebration.** Removed the full-screen completion overlay when finishing your last game of the day while keeping the subtle header icon sparkle (configurable via **Settings → Display → Celebrate When All Done**).

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.12

Smarter end-screen result detection and faster achievement & history calculations. It installs over 1.8.11 and keeps everything, every setting included. If you're on 1.8.11, you can install it from **Settings → About → Check now**.

## Changes
- **Timers and countdowns are never mistaken for scores.** End-screen score prompts now require explicit completion phrasing (`Solved`, `You won`, `Well done`), ignore next-puzzle countdowns and ticking live clocks, require a label on time scores (never `0:00`), and prioritize guess counts over raw numbers or times.
- **Late end-screen detection.** Fixed the DOM observer startup timing so end screens appearing more than 8 seconds after your final move are reliably detected without rescanning on every clock tick.
- **Faster startup and stats with long histories.** Memoized cycle-date and reset-time lookups, halved achievement evaluation work, avoided redundant recalculations when saving earned badges, and deferred startup achievement checks until after initial tab swipes.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.11

Eliminates first-swipe frame drops right after launching the app. It installs over 1.8.10 and keeps everything, every setting included. If you're on 1.8.10, you can install it from **Settings → About → Check now**.

## Changes
- **Pre-warmed tab layers during launch.** While the launch screen is still visible, the hub quietly pre-slides across adjacent tab layers once out of sight so the first real finger swipe never stalls on initial rasterization (cutting worst-frame first-swipe times on emulator benchmarks from 150–500 ms down to 24–40 ms).
- **Automated frame-timing touch tests.** Added end-to-end emulator swipe instrumentation measuring per-frame render times across fast and slow bidirectional tab swipes.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.10

Instant first-frame response on fast flick swipes between tabs. It installs over 1.8.9 and keeps everything, every setting included. If you're on 1.8.9, you can install it from **Settings → About → Check now**.

## Changes
- **Zero-jump fast flicks.** Moved tab-swipe preparation to initial touch-down rather than the first movement frame, eliminating the ~37 ms catch-up jump on quick flicks.
- **Pre-positioned off-screen pages & cached tab bounds.** Adjacent pages stay staged in position without restyling on swipe start, and the navigation highlight no longer forces a synchronous layout pass on landing.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.9

Velocity-matched tab swipe release physics and lighter per-frame drag work. It installs over 1.8.8 and keeps everything, every setting included. If you're on 1.8.8, you can install it from **Settings → About → Check now**.

## Changes
- **Smooth velocity-matched release.** Lifting your finger during a tab swipe now carries the page forward seamlessly at your finger's release velocity instead of pausing for a frame and lurching.
- **Half the per-frame work while dragging.** Driven by scrubbed Web Animations layers, single-pass viewport/tab measurements, and delayed card press states so horizontal swipes starting on a game card never trigger press animations (~16 ms down to ~7 ms per drag frame under 6× CPU throttling).
- **Exact sub-pixel landing & layered sub-pagers.** Pages and the bottom-bar highlight settle on exact pixel bounds, and Calendar, Score History, and Recap swipes promote moving content onto dedicated compositor layers.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.8

Persistent compositor layers for smoother swipes, reliable themed menus in games, clear glass bar support for Gold & Ruby, and centered button rims. It installs over 1.8.7 and keeps everything, every setting included. If you're on 1.8.7, you can install it from **Settings → About → Check now**.

## Changes
- **Persistent page layers & scroll-synced staging.** Each tab keeps its own compositor layer permanently and stages off-screen at the active scroll offset, cutting raster work during swipes by 25–45%.
- **Reliable themed `<select>` menus inside games.** Handled game-page dropdown taps on touch-up so Android's native WebView picker never intercepts the tap before Dailies' themed menu opens.
- **Truly clear bottom bar & balanced Gold/Ruby rims.** Faded Gold and Ruby border tints and glows cleanly down to 0% at full bottom-bar transparency, and equalized top/bottom rim lighting on Gold and Ruby buttons.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.7

Cleaner Score History rows, streamlined Settings styling, themed dropdown menus inside games, and flicker-free tab/theme transitions. It installs over 1.8.6 and keeps everything, every setting included. If you're on 1.8.6, you can install it from **Settings → About → Check now**.

## Changes
- **Compact one-line Score History rows.** Folded history entries now show the game, streak, play time, and outcome on a single clean line until tapped to expand, while **Recent changes** moved to **Settings → Data & Backup**.
- **Cleaner Settings, squircle icons & glass bottom bar.** Replaced boxed Settings rows with crisp dividers, unified Daily Hub icons onto a consistent rounded-square shape, turned the bottom bar into clear glass as transparency increases, and removed legacy Card Style and single-game backup options.
- **Themed dropdown menus in the game player.** HTML `<select>` menus on game sites now open Dailies' own themed menu sheet instead of the stock Android picker.
- **No background flash on tab or theme switches.** Fixed the ambient background glow to the viewport and synchronized button color transitions when switching themes.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.6

Smoother animations, targeted DOM updates, and idle-batched state saves across the app. It installs over 1.8.5 and keeps everything, every setting included. If you're on 1.8.5, you can install it from **Settings → About → Check now**.

## Changes
- **Gliding folds & targeted list redraws.** Folding **Done today**, Settings sections, and Achievements now animates smoothly without rebuilding unaffected cards, and paging or filtering **Score History** updates only the history list.
- **Idle-deferred persistence & smarter countdown ticks.** Deferred disk writes until animations settle (flushing immediately when opening a game or backgrounding the app), paused countdown DOM updates during tab drags, and ticked minute-only countdowns once per minute when seconds are hidden.
- **Slider scroll guard & lighter celebration.** Prevented vertical page scrolls starting on the **Bottom Bar See-Through** slider from altering its value, and removed the heavy per-frame full-screen blur from the completion celebration.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.5

Weekly background checks for game-page updates, an adjustable see-through bottom bar, and smoother first swipes. It installs over 1.8.4 and keeps everything, every setting included. If you're on 1.8.4, you can install it from **Settings → About → Check now**.

## Changes
- **Check Game Pages for Changes.** Optional weekly Wi-Fi background check (**Settings → Gameplay & Time**, plus manual **Check now**) that re-reads your games' pages and asks before applying any updated title, description, icon, reset schedule, score format, category, or moved domain.
- **Bottom Bar See-Through slider.** Added a **Solid → Clear** transparency slider in **Settings → Display** (defaulting to 75%).
- **Readable shared digests, roomier Recaps & centered glows.** Added a blank spacer line between games when copying/sharing all of today's results, increased line spacing in Weekly and Monthly Recaps, and centered Gold and Ruby button glows.
- **Stutter-free first swipe to Settings.** Pre-rendered all off-screen tabs while idle and halted background pre-rendering immediately on touch-down.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.4

Faster glass card rendering and pre-drawn adjacent pages for smoother tab swipes. It installs over 1.8.3 and keeps everything, every setting included. If you're on 1.8.3, you can install it from **Settings → About → Check now**.

## Changes
- **Lightweight Glass cards.** Replaced expensive live backdrop blurs on Glass cards with a crisp translucent tint and bright rim (~3× faster to composite during swipes).
- **Pre-drawn neighboring tabs & deferred background work.** Adjacent tabs are rendered ahead of time off-screen and non-urgent tasks pause while a swipe is in progress.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.3

Headless JavaScript page rendering when adding games, broader automatic result capture, automatic score-format learning, and 8 more built-in games. It installs over 1.8.2 and keeps everything, every setting included. If you're on 1.8.2, you can install it from **Settings → About → Check now**.

## Changes
- **Rendered single-page app scraping & 8 new catalog games.** Adding a URL now also renders the live page with scripts enabled (`PageRenderer`), reads web-app manifests, JSON-LD, and JS bundle time-zone hints, extracts concise how-to-play descriptions, and adds Blossom, Keyword, WhenTaken, Sedecordle, Duotrigordle, Spotle, Chronophoto, and Globle: Capitals to the built-in catalog.
- **Automatic score-format learning.** Leaves unknown score formats on **Daily Puzzle** instead of guessing, then automatically learns the game's format (`6 guesses`, `Fastest time`, `Most points`, `Fewest moves`) after a few logged results (with Undo).
- **Broader in-game result detection.** Opens intermediate `"See results"` / `"Stats"` buttons to find hidden Share buttons, captures scores shared via X / WhatsApp / Telegram / SMS / mailto links, reads open web components and 6 European languages, and offers end-screen scores (`Log it / Not now`) for games without a Share button.
- **UI & notification cleanup.** Removed duplicate notification icons, switched all Hub dropdowns to themed custom menus, streamlined the Daily Hub action bar to **Play all**, and enabled horizontal swiping on Recap stat tiles.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.2

Fixes bundled multi-game reset alerts, holds the launch screen until the hub is ready, and smooths tab transitions. It installs over 1.8.1 and keeps everything, every setting included. If you're on 1.8.1, you can install it from **Settings → About → Check now**.

## Changes
- **Bundled reset alerts stay visible.** Fixed a bug where simultaneous multi-game `"games are ready"` notifications were immediately canceled upon posting.
- **No blank flash on app launch.** Kept the native launch screen visible until the Daily Hub finishes its initial render so your games appear right away.
- **Smoother tab & calendar transitions.** Kept neighboring tabs ready before touch movement starts and fixed the completion calendar shifting vertically after a swipe.
- **Retired Daily Challenge.** Removed the Daily Challenge banner, setting, and Challenger secret achievement; Ruby now unlocks with the remaining five secret achievements while preserving existing unlocks.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.8.1

Day-grouped Score History rows, twice-as-fast startup with large histories, and smoother tab sliding. It installs over 1.8.0 and keeps everything, every setting included. If you're on 1.8.0, you can install it from **Settings → About → Check now**.

## Changes
- **Day-grouped Score History.** Grouped logged results under day headers (`Today`, `Yesterday`, `Fri, Nov 13`) with daily solve counts, compact single-row previews, expandable full share text with **Copy**, and 8 entries per page.
- **2× faster startup with long histories.** Deferred achievement checks, full time-zone list population, and puzzle-number reset validation until after the first screen is interactive.
- **Smoother tab switching.** Removed the initial jump when sliding between tabs and sped up returning from the game player to the hub.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.7.0

Secret achievements with the Ruby icon & accents, custom app icon colors, typography & contrast controls, Wi-Fi game preloading, and reliable reset alerts. It installs over 1.6.1 and keeps everything, every setting included. If you're on 1.6.1, you can install it from **Settings → About → Check now**.

## Changes
- **Secret achievements & Ruby unlock.** Added hidden **`???`** secret achievements that unlock the faceted 3D **Ruby** launcher icon and **Ruby** theme accents, plus upgraded **Gold** to a polished champagne finish with crisp beveled edges.
- **Custom app icons, fonts, text sizes & High Contrast.** Added a **Custom** app icon editor (usable in-app and pinnable to the Android home screen), **Mono / Rounded / Classic** countdown fonts, **Normal / Large / Larger** text scaling, **High Contrast** mode, and card surface styles.
- **Wi-Fi game preloading after reset.** Optionally preloads a game's assets on Wi-Fi after its daily reset so it opens faster, automatically cleaning up once logged (**Settings → Game Player → Preload Games After Reset**).
- **Reliable reset alerts & sticky Hub controls.** Ensured reset notifications always post even if Dailies was open at reset time (using your selected app icon accent), pinned the Hub header and filter bar, and added swipe-to-dismiss on banners.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.6.1

Modal scroll-lock fixes, clearer wallpaper color controls, a translucent navigation bar, and Web PWA polish. It installs over 1.6.0 and keeps everything, every setting included. If you're on 1.6.0, you can install it from **Settings → About → Check now**.

## Changes
- **Fixed modal close scroll lock.** Closing Achievement details, **Today's results**, or **Recent changes** via `✕` or Back no longer leaves the underlying page unable to scroll or tap.
- **Clearer Wallpaper vs Color Theme toggle.** Separated **Match Device Wallpaper Colors** from the preset Color Theme swatches, graying out manual swatches while wallpaper matching is active.
- **Translucent bottom bar & clean Web App title.** Made the bottom navigation bar subtly see-through and simplified the Web PWA tab title at `molamolaguy.github.io/Dailies` to **Dailies**.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.6.0

Play all mode, Recent changes undo history, Weekly & Monthly Recaps, Personal Bests, Hub sorting, combined daily result sharing, and Color Themes. It installs over 1.5.0 and keeps everything, every setting included. If you're on 1.5.0, you can install it from **Settings → About → Check now**.

## Changes
- **Play all & Hub sorting.** Added **Play all** to step through every unplayed game automatically after each captured result, plus Hub sorting by **Custom order**, **Next reset**, **A–Z**, or **Least played**.
- **Weekly & Monthly Recaps + combined daily Results digest.** Added a swipeable **Week / Month** recap card tracking solved count, win rate, best streak, top game, and puzzling time, plus a **Results** button in the Hub header to copy or share all of today's solved games in one message (with optional emoji-grid toggle).
- **Recent changes (undo history) & Personal Bests.** Added an undo log for recent logs, edits, removals, and archives, along with per-game best score, fastest time, longest streak, and tough-day tracking.
- **Color Themes, finger-tracking nav indicator & themed pickers.** Added **Iris**, **Ocean**, **Forest**, **Sunset**, **Rose**, and **Custom** color themes across Dark, Light, AMOLED, and the native player; made the bottom-bar highlight track your finger live during swipes; recognized plain-DOM `"Copy result"` buttons (such as Krillion); and replaced native game dropdowns in Calendar and Score History with themed menus.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.5.0

Two-tier achievements, unlockable Gold accents, bundled multi-game reset alerts, quick removed-game restore, and collapsible sections. It installs over 1.4.0 and keeps everything, every setting included. If you're on 1.4.0, you can install it from **Settings → About → Check now**.

## Changes
- **19 two-tier achievements & Gold accents unlock.** Expanded Achievements to 19 two-tier badges (38 tiers total, carrying over all previously earned badges) and added unlockable metallic **Gold** app-wide accents alongside the **Gold** launcher icon (persisted across backups).
- **Combined multi-game reset notifications.** When multiple games reset together, Dailies now posts a single clean summary notification listing the ready games instead of separate alerts.
- **Quickly re-add removed games.** **Add Game** now surfaces your 5 most recently removed games so you can restore them in one tap with their full streaks and history intact.
- **Collapsible sections & preserved scroll position.** Made Settings and Achievements sections collapsible and preserved relative scroll position when switching tabs.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.4.0

Automatic end-screen result probing, in-player game switching, per-site page zoom, reset-schedule suggestions, 59 built-in popular games, and selectable app icons. It installs over 1.3.0 and keeps everything, every setting included. If you're on 1.3.0, you can install it from **Settings → About → Check now**.

## Changes
- **Find Results Automatically.** When a game reaches its end screen, Dailies quietly probes its Share / Copy button in the background to capture your score without writing to your clipboard or opening share sheets (configurable in **Settings → Game Player**), and recognizes LinkedIn, NYT Mini, Quordle, and word/clue/stroke formats while ignoring non-game clipboard text.
- **In-player game switcher, Next button & per-site Zoom.** Tap the game's title in the player to jump to any of today's games, tap **Next** (`⏭`) for the next unplayed game, or adjust **⋮ → Zoom** (50–200%, remembered per site).
- **59 built-in popular daily games & smart reset-time suggestions.** Added a searchable catalog of 59 daily games with known links and reset schedules, plus automatic suggestions when logged puzzle numbers show a game's reset clock has shifted.
- **Searchable Score History, Copy Today & new App Icons.** Added full-text search and finger-tracking pagination in Score History, one-tap copy for all of today's solved games, and **Midnight**, **Sunset**, **Ocean**, **Mono**, and unlockable **Gold** app icons.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.3.0

In-app APK updates, Play next workflow, per-game streak reminders, richer score stats, and finger-tracking tab & calendar swipes. It installs over 1.2.0 and keeps your games, streaks, and history (install 1.3.0 once by downloading the APK; future updates can install directly from **Settings → About → Check now**).

## Changes
- **Direct in-app updates.** **Settings → About → Check now** now downloads and installs new signed APK releases right inside Dailies (Android prompts once to allow *Install unknown apps*), automatically cleaning up downloaded APKs on next launch.
- **Play next, richer score formats & per-game streak reminders.** Added an **Up next** prompt for unplayed games, expanded personal bests and averages to cover times (`1:42`), points (`2,450 pts`), metres, percentages, and counts (`45 guesses`), checked clipboard results when returning from or closing the player, and added per-game streak reminder lead times.
- **Finger-tracking swipes, day-detail popovers & Score History filters.** Tab and calendar month swipes now track your finger smoothly, tapping a calendar day previews its logged result with **Copy** and **Edit**, **Score History** filters by game and outcome, **Done today** starts folded, and the default app icon uses the white-and-star design.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.2.0

Per-puzzle play timing, Personal Bests, Achievements, Monthly Recaps, on-device screenshot OCR, dark game pages, game archiving, QR list sharing, and CSV export. It installs over 1.1.0 and keeps your games, streaks, and history.

## Changes
- **Play time, Personal Bests, Achievements & Monthly Recaps.** Tracks active play time per puzzle (fastest and average), highlights new personal bests in score, time, and streak, introduces 14 achievement badges, and adds a shareable Monthly Recap summary.
- **Read results from screenshots & darken bright game sites.** Share or pick a result screenshot for on-device text recognition (powered locally via Google Play services), and automatically darken bright game websites when using Dailies' dark theme.
- **Game archiving, multi-game editing, QR sharing & CSV export.** Archive games you're taking a break from without losing their history, batch-edit reset schedules or alerts, share your game list with friends via link or QR code, and export your full log history as a `.csv` spreadsheet.
- **Material 3 flower-and-sparkle app icon & smoother tab swipes.** Introduced the adaptive Material 3 flower-star launcher icon with optional theme matching and smooth finger-tracking tab transitions.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.1.0

Light & system themes, foldable finished games, per-game win rate & score stats, streak reminders, automatic weekly folder backups, and update checks. It installs over 1.0.x and keeps your games, streaks, and history.

## Changes
- **Dark, Light & Match-phone themes + grouped finished games.** Added Light mode and automatic system theme following, and grouped completed games into a foldable **Done today** section.
- **Win rate, average score & streak reminders.** Added per-game win rate and average score statistics, plus optional reminders before a puzzle resets when an active streak hasn't been logged yet.
- **Scheduled weekly backups & GitHub update checks.** Added automatic weekly `.json` backups to a folder you choose (keeping the latest 5 copies) and optional daily checks for new releases on GitHub.
- **Ad-blocked sign-in popups, proxy support & Android 7–9 downloads.** Applied full ad blocking to OAuth/popup WebViews, improved scraping and icon loading over device VPNs/proxies, enabled in-app downloads on Android 7–9, and sharpened icon alignment across devices.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.0.1

A bug-fix and reliability update for result logging, reset rollovers, backups, popups, and notifications. It installs over 1.0.0 and keeps your games, streaks, and history.

## Changes
- **Accurate failed-puzzle & near-reset logging.** Failed share results (such as `X/6`) now log as **Missed** instead of **Solved**, logs recorded around a reset attach to the puzzle cycle you opened, every log includes **Undo**, and past days can be edited from the calendar.
- **Safer edits, imports & atomic saves.** Editing a game's URL preserves your custom title and reset schedule, importing a backup asks for confirmation (keeping history and supporting Undo), and state saves retry automatically on I/O errors.
- **Popup windows, persistent ad hiding & reliable reset alerts.** Sign-in popups and new-window links open cleanly in an overlay WebView without replacing the game, hidden ads stay hidden after **Reload**, game downloads work inside the player, and reset notifications deduplicate across time-zone travel and catch up after device reboots.
- **Responsive layout & localization polish.** Fixed countdown and label clipping on narrow screens and large font sizes, and improved right-to-left game names, plurals, and localized calendar labels.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`

---

# Dailies 1.0.0

The first public release of Dailies — one home for every daily web puzzle you play, with no account and no tracking. (If upgrading from an earlier private 2.x build, export a `.json` backup in the old app first, uninstall it, install 1.0.0, and use **Settings → Data & Backup → Import Backup**.)

## Changes
- **Daily Hub & automatic link metadata.** Add any daily web puzzle by URL to automatically fill in its name, icon, category, and reset schedule, with live countdowns to the next puzzle.
- **Time-zone-accurate reset schedules & alerts.** Tracks each game's reset in its own published time zone (`local`, `UTC`, or named zone), displays it in your local time, and sends a notification when a new puzzle is ready.
- **Built-in ad-blocking game player & auto-logging.** Opens games in an ad-free in-app WebView with a per-site shield toggle and automatically captures your result when you tap the game's **Share** button.
- **Completion calendar, streaks & local backups.** Tracks current and best streaks on a monthly calendar alongside full score history, stored 100% locally on your phone with `.json` export and import.

## Requirements
- Android 7.0 or newer.
- Signing certificate SHA-256: `5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF`
