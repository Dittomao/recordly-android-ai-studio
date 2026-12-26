# Handoff for coding agents

> **ai-studio branch:** this is a root-level Android Gradle app hosting a
> WebView renderer. The built renderer assets are committed under
> `app/src/main/assets/renderer/` (refresh on a laptop via
> `node scripts/build-renderer.mjs`). Do **not** rewrite or restyle this into
> Jetpack Compose; the UI is the upstream React/PixiJS renderer in a WebView.
> Plain `.\gradlew.bat :app:assembleDebug` from the repo root must work with
> no `local.properties` (SDK via `ANDROID_HOME`, Firebase config via env vars
> or `local.properties`, signing via `-PtapswoopDebugKeystore`,
> `debug.keystore` at the root, or the AGP default debug signing).

Read this first. Then `docs/ANDROID.md` (current state and evidence),
`docs/MOTION-PARITY.md` (the approved motion contract), and
`docs/COMMANDS.md` (commands). `PORTING-PLAN.md` is the long history;
sections 11–19 record what was built and why. Trust these files over
assumptions, and update them when behaviour changes.

For a queryable map of the whole project, start with
`graphify-out/AGENT-START-HERE.md` (or run `graphify query "<question>"`,
`graphify explain "<symbol>"`, and `graphify update .` after code changes).

## What this project is

TapSwoop is a hybrid port of the open-source [Recordly renderer](https://github.com/webadderallorg/Recordly) to Android. The upstream
React/PixiJS/WebCodecs editor runs unchanged in a WebView. Kotlin replaces the
Electron host: capture, tap telemetry, project storage, a loopback media
server, and export.

The Android application IDs are `app.tapswoop.android` and
`app.tapswoop.android.debug`. Keep the Kotlin namespace, bridge contracts,
project formats and upstream attribution intact. Old APKs using the
legacy application IDs remain separate installs.

Do not rewrite the editor in Compose. Do not fork `vite.config.ts`. Keep the
`window.electronAPI` names and signatures identical to upstream's preload so
upstream merges remain possible (`scripts/check-parity.mjs` enforces this).

## Fresh checkout

Upstream is a separate, ignored git repo. This repository only tracks the
renderer changes as `patches/tapswoop-android.patch`. A clone without the
steps below will not build.

```powershell
git clone https://github.com/Dittomao/tapswoop-android.git
cd tapswoop-android
git clone https://github.com/webadderallorg/Recordly.git tapswoop-upstream
git -C tapswoop-upstream checkout 20e9490fb3b1739cb777fa1dd56c43021114521b
git -C tapswoop-upstream apply ../patches/tapswoop-android.patch
Push-Location tapswoop-upstream; npm ci; Pop-Location
```

`npm ci` installs the Vite/Playwright toolchain the renderer build and the
verifiers need. It also runs upstream's postinstall (Electron binaries); that
download is expected on a first setup.

Check the patch landed:

```powershell
git -C tapswoop-upstream apply --check -R ../patches/tapswoop-android.patch
```

`.gitattributes` marks `patches/*.patch` as `-text` so a Windows checkout keeps
the LF bytes `git apply` needs. Keep it LF when regenerating; a CRLF patch fails
every hunk.

Toolchain: Android Studio's bundled JDK, Android SDK platform 36,
Node.js 20+ (the workspace used Node 24), and the
`Medium_Phone_API_37.0` AVD. Export needs Android System WebView 130+.
`local.properties` at the repo root is ignored; `scripts/build-android.ps1`
writes it from `ANDROID_HOME` (or `%LOCALAPPDATA%\Android\Sdk`) when missing,
and plain `.\gradlew.bat :app:assembleDebug` works without it via
`ANDROID_HOME`.

## Build

```powershell
node scripts/build-renderer.mjs
.\gradlew.bat :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The APK build rebuilds a stale renderer and forces a repackage when assets are
newer than the APK. The debug package is `app.tapswoop.android.debug`.

## Gates — run before every commit

```powershell
node --test bridge/bridge.test.mjs bridge/android.test.mjs
node scripts/check-parity.mjs --strict
cd tapswoop-upstream
.\node_modules\.bin\vitest run src/components/video-editor/touchZoomPolicy.test.ts src/components/video-editor/timeline/zoomSuggestionUtils.test.ts src/components/video-editor/videoPlayback/sceneMotion.test.ts src/components/video-editor/videoPlayback/zoomRegionTiming.test.ts src/components/video-editor/videoPlayback/cameraMotionBlur.test.ts src/components/video-editor/videoPlayback/previewFrameTexture.test.ts src/lib/exporter/zoomDuration.test.ts
.\node_modules\.bin\tsc --noEmit
cd ..
git -C tapswoop-upstream apply --check -R ../patches/tapswoop-android.patch
```

Name the two bridge test files explicitly: `node --test bridge/` fails on
Node 24 with `MODULE_NOT_FOUND`.

## Emulator and device verifiers

The app must be installed and running. Each verifier brings the task forward.
`dev/adb.mjs` talks to the existing ADB server because `adb.exe` cannot
initialize its per-user directory on this managed Windows host; use it rather
than raw `adb` where a script already does. Verifiers default to
`emulator-5554`; set `TAPSWOOP_DEVICE` for another serial.

| Command | Proves |
|---|---|
| `node dev/verify-autozoom.mjs` | Four Clock taps and a swipe produce four fitted zoom regions, one per tap, 250 ms lead, 1.5× framing, a wide beat; no swipe region. `--rapid` and `--apps` add burst and cross-app checks. Refuses non-emulators. |
| `node dev/verify-motion-export.mjs` | Exports the open take through Publish → Save to device and checks H.264, 60 fps, and frame-interval jitter < 0.1 ms. |
| `node dev/verify-audio-export.mjs` | Generates a short test take, splits it and checks exported AAC on both sides of the edit and 240 portrait frames at 60 fps. `--uncut` skips the split; `--motion` adds two tap visits; `--delayed` verifies a microphone starting 315 ms after video. `--mute` forces offline mixing. Emulator-only unless `--phone` is passed; it writes test fixtures to the device. |
| `node dev/verify-predictive-back.mjs` | From an open project, capture a mid-gesture Home preview, cancel, then commit from the other edge. Emulator-only unless `--phone` is passed. |
| `node dev/verify-capture.mjs` | Microphone take through notification pause/resume/stop; A/V delta ≤ 250 ms, audio ≥ 115 kbps, editor handoff. |
| `node dev/verify-telemetry.mjs` | Real Settings taps reach the sidecar as click/mouseup pairs; reports live enabled/connected state. |
| `node dev/verify-editor.mjs` | Library listing, same-format append, wallpaper byte upload. |
| `node dev/verify-mixed-append.mjs` | Synthetic clips prove mixed-format video/audio, fitted tap locations, and the compatible fast path. |
| `node dev/verify-token.mjs` | Project media URLs persist without the loopback token and are re-authorized on load. |

`dev/webview.mjs state|eval|button|click` inspects the running WebView through
Playwright. `dev/verification/` receives artifacts and is intentionally ignored;
never commit its media.

## Hard rules

1. **Edit `bridge/bridge.js` and `bridge/android.js`, never the generated copy.**
   Then rerun `node scripts/build-renderer.mjs --bridge-only` so
   `app/src/main/assets/renderer/bridge-host/` matches without replacing the
   custom UI. A full `node scripts/build-renderer.mjs` rebuild replaces the
   packaged renderer from `upstream/dist`. The parity gate byte-compares both
   bridge files.
2. **Renderer edits belong in `tapswoop-upstream/`.** Export them to
   `patches/tapswoop-android.patch` following `patches/README.md`, and keep the
   reverse check passing. Do not commit the upstream checkout.
3. **Unimplemented bridge methods fall back to the shim's neutral values.**
   Never answer with a guessed shape. Kotlin gaps are reported by parity, not
   failed; structural drift fails.
4. **Never commit generated or evidence files**: `dev/verification/`,
   `tapswoop-upstream/`, APKs, keystores. (On this ai-studio branch only,
   the built renderer under `app/src/main/assets/renderer/` is committed.)
5. **Do not change the approved motion without evidence.** Compare against the
   Windows reference and regenerate an export, then update
   `docs/MOTION-PARITY.md`.
6. **Licence.** The renderer is AGPL-3.0 (`LICENSE.md`). Any APK handed to
   another person carries the same obligations. The recorder includes vendored
   Sileo 0.1.6 under MIT; keep `sileo/LICENSE` and its attribution.
7. **The floating recorder is Sileo, not a drawing.** Keep the vendored Sileo
   source and its SVG goo filter/spring. The static pill may cover WebView
   startup only. Do not regress to the removed Canvas approximation.

## Approved motion contract (do not drift)

- 250 ms lead; 2000 ms default visit (975 ms in/out, 50 ms stationary).
  Match the full Windows travel, including slow settling, not just peak speed.
  Keep a 100 ms wide beat between spaced visits. Automatic visits cut short
  before their full 2000 ms default can glide into a neighbor across gaps up to
  100 ms with a distance-sensitive 1000–1300 ms pan when space allows. Ease
  through the tap
  (~98.6% framed on legacy paths; B3 connected pans below are still
  settling at contact) and carry the settling tail into quick turns.
  Leave at least 300 ms after the final release.
- Nearby rapid repeats can share a visit. Distinct targets get their own visit
  if both fit; a tap that cannot fit still keeps its pulse. On Android, the
  empty Zoom lane seeks; the **Add zoom** button creates manual blocks.
- Focused preset: 200 ms in / 285.7 ms out, sampled from the shared spring by
  timestamp in both preview and export.
- Steady 1.5× (`depth: 2`) touch framing across phone captures so center and
  edge targets keep clear context without jarring 1.25×/1.8× jumps.
- Compact blocks fit the ramps around a short hold (`fitTransitions: true`);
  existing zoom edits keep their boundaries. Fresh and reopened takes use
  classic fixed focus. Identical split fragments share a camera envelope.
- Connected pans use the **B3 Liquid Spring** (2026-12-19): critically
  damped (`ω₀ = 14.0 rad/s`, `ζ = 1.0`), `240 Hz` analytic spring sampled
  by timestamp, `60 ms` smootherstep target ramp, velocity-linked
  breathing dip `1.50× → ~1.42×` mid-pan. Gated on `zoomClassicMode &&
  fitTransitions && !manual` connected pairs; supersedes the warped
  quintic glide there. Details and proof: `docs/MOTION-PARITY.md`.
- Camera motion blur 0.20, only while moving; 150 ms outline before isolated
  contacts, blue `echo` tap pulse, 420 ms, `#2563EB`, `showCursor` false,
  idle hide off. Cues and pulses use edited timeline time and stop at cuts.
- Export: FHD (longest edge 1280 on the emulator, 1920 on a phone), Quality
  bitrate, 60 fps CFR.

The reference measurements and the verified outputs are in
`docs/MOTION-PARITY.md`.

## Architecture map

| Path | Role |
|---|---|
| `android/app/src/main/java/app/tapswoop/android/AppHost.kt` | Process-wide renderer install, media registry, loopback token and server |
| `.../MainActivity.kt` | Single WebView, insets, surfaces (`editor`, `hud-overlay`), file chooser, capture hooks |
| `.../NativeBridge.kt` | Native half of `window.electronAPI`; `dispatch`/`dispatchSync` are the seam |
| `.../SileoOverlay.kt` | Transparent WebView overlay for the vendored Sileo setup; selective pill/outside touch routing and capture handoff |
| `tapswoop-upstream/src/components/launch/RecorderSetup.tsx` | Sileo recorder surface, boot-pill handoff and `TapswoopRecorder` bridge |
| `tapswoop-upstream/src/components/launch/sileo/` | Vendored Sileo 0.1.6 (MIT, pinned `b70fd82`); keep its source and notice |
| `.../CaptureSession.kt` | Capture state machine, consent, stop/fallback, events |
| `.../ScreenCaptureService.kt` | MediaProjection → MediaCodec → per-segment MP4, mic, pause, join |
| `.../TouchTelemetry.kt` | Accessibility service (`:telemetry` process), click/focus recognition → session samples; short-lived node-ID bounds cache for source-less clicks |
| `.../TelemetryClient.kt` | Private provider bridge from capture/editor to `:telemetry`; live enabled/connected status |
| `.../TapSwoopServer.kt` | Loopback HTTP: renderer assets, Range media, export channel |
| `.../ProjectStore.kt` | Project CRUD, trash/relink, look migration |
| `.../TouchPresentation.kt` | Android editor policy: touch cursor, motion blur, pulse, frame look |
| `.../ExportStreams.kt` | Byte-channel export, integrity checks, MediaStore publish |
| `bridge/bridge.js`, `bridge/android.js` | Shim that builds `electronAPI` before React; transport |
| `scripts/build-renderer.mjs` | Upstream UI build → Android assets + bridge copy |
| `scripts/check-parity.mjs` | Inventory ↔ shim ↔ Kotlin drift gate |
| `patches/tapswoop-android.patch` | Every renderer change, against the pinned commit |

## Verified state (2026-11-23, updated 2026-12-19)

- Bridge: 9/9 tests pass; strict parity clean; 127/234 inventory methods
  implemented in Kotlin, 107 on documented fallback.
- Upstream: 144 focused unit tests pass; `tsc --noEmit` clean (2026-12-18).
- Emulator: four-tap capture produced four regions; in-app export 576×1280,
  915 frames, constant 60 fps, peaks 1.50/1.25/1.50/1.50×.
- OnePlus Nord 5: in-app export 870×1920 H.264 High, 2,166 frames at constant
  60 fps; two measurable segments confirmed 1.8× and return to wide.
- **B3 Liquid Spring (2026-12-19):** real export
  `dev/verification/android-motion-parity.mp4` (576×1280, 1,104 frames,
  60/1 CFR, `0.000667 ms` max interval error) passes
  `measure-zoom.py --clock`: `zoom-1→2` peak `1.501×`, dip `1.419×`,
  `zoom-3/4` peaks `1.502×/1.501×`, all `400/400 ms`. Gates: bridge
  `20/20`, parity `--strict` (`127/234`), Vitest `150/150`, `tsc` clean.
  See `docs/MOTION-PARITY.md`.
- **TouchTelemetry B1–B9 / Bug X fixes verified; Shizuku dropped.**
  Tap recognition stays observe-only accessibility (plus the bounded
  source-less click cache); do not reintroduce Shizuku.

### Recording performance (2026-12-18)

- `node dev/profile-recording.mjs 15` passively samples CPU, PSS, thermal
  state and Settings frame deltas. Compare equivalent scrolls on the same
  device. The API 37 emulator uses software encoding; see `docs/ANDROID.md`
  for the timer isolation and before/after results.
- Keep Sileo 0.1.6 (`recorder.html`) strictly for pre-recording setup; on
  capture start, `SileoOverlay.showRecordingHud` destroys that `WebView` and
  mounts the native `HalogenTimerView` (30 fps wave) in the system overlay
  window so no second Chromium renderer stays resident during a take.
- `MainActivity` calls `webView.onPause()` when backgrounded during capture
  and waives background renderer priority (`waivedWhenNotVisible = true`) so
  an 8 GB device does not hold an unwaived WebGL/video renderer above
  foreground apps (`CaptureSession.Hooks.wakeRenderer` resumes it if a
  non-overlay fallback HUD stop needs JS).
- `ScreenCaptureService` caps capture longest edge at `1920 px`
  (`MAX_CAPTURE_LONG_EDGE`), matching phone FHD export while normalizing
  `TouchTelemetry` against raw display bounds.
- `TouchTelemetry` keeps off-main-thread click-cache snapshots bounded
  (`1,500` nodes / `700 ms` / `240` entries / `64` children, `5` snapshots),
  resolves the topmost external app window behind Gboard/overlays, primes
  immediately on `PANE_CHANGES`, and debounces `contentOnly` updates
  (`300 / 1000 / 2000 ms`); idle heartbeat and subscription checks back off
  when no capture is active.
- Keep Chrome toolbar/popup lookups off the accessibility main thread and the
  snapshot worker; target the concrete window, require a confirmed menu list
  and real toolbar bounds, and never guess tap coordinates.

### Predictive Back and Android exports (2026-12-15)

- `MainActivity` forwards AndroidX Back event progress at most once per
  display frame. `bridge/android.js` resolves the target before animating;
  clicks and Escape run only on commit. The Home preview is inert and uses
  the existing Dashboard contents, with no project open/save on cancel.
  `setHomeAtRoot` lets Android take over the unobstructed Home gesture.
- Both Android MP4 pipelines must use local audio muxing. The desktop FFmpeg
  fallback rejected a real split export with `binary transport unavailable:
  muxExportedVideoAudioFromPath` after rendering the video. Retain the AAC
  passthrough path, offline mixing for edits, and full output cadence even
  when the same screen capture frame is held across several output frames.

### Android Back navigation check (2026-12-14)

- `bridge/android.js` owns the Back stack through
  `window.__tapswoopDismissCutRoomOverlay`: mandatory onboarding steps Back
  one tour page (page 1 swallows it), open menus/listboxes close, the top
  `[data-cut-overlay]` or visible modal closes (Settings sheet, library
  drawer/search/selection/rename, cleanup/account/feedback/pricing dialogs,
  editor crop/aspect/export/inline tools/inline rename), then the editor's
  Home button opens Home, and only Home with nothing open returns false so
  Android exits. Rename Escape handlers stop propagation so cancelling a
  Home project/folder rename neither saves nor closes the Home sheet.
- `node dev/verify-cut-room-ui.mjs` now also exercises drawer, search,
  Settings, selection, cleanup and project-rename Back paths on Home;
  `node dev/verify-onboarding-ui.mjs` exercises Back paging through the tour.
- On the Nord 5 the native Back gesture in the editor opened Home, Back in
  editor and Home Settings closed the sheet and stayed put, Export closed,
  and Back on Home with nothing open left the app.

### Cut Room check (2026-11-22)

- `node dev/verify-cut-room-ui.mjs` covers the packaged Android renderer in
  Chrome at 360, 390 and 430 px.
- `node dev/verify-onboarding-ui.mjs` covers the first-run tour, required
  microphone and Tap focus setup, completion and replay, Back, dark mode and
  reduced motion. The tour was also observed on the API 37 emulator and the
  Nord 5; the emulator showed Android's real microphone prompt and the native
  HUD handoff after both required permissions were ready.
- The new debug package installed alongside the old one. Native recording
  consent, microphone pause/resume, editor handoff, and four-tap auto-zoom
  passed on API 37. Cut Room's local export published 576×1280 H.264 at a
  constant 60 fps in `Movies/TapSwoop/`.

### Editor preview check (2026-11-23)

- Playwright screenshots omit the WebView's WebGL layer, so preview evidence
  comes from `adb screencap`. The paused editor showed its first frame at
  0:00, playback showed the 4.1 s frame, and the filmstrip held four
  thumbnails on API 37.
- Pixi's `VideoSource` uploads black in this WebView. `PreviewFrameTexture`
  copies through a 2D canvas on Android; the copy is capped at 960 px while
  playing and full-resolution when paused. Refresh that canvas on every
  composed preview update (never gate on `requestVideoFrameCallback`, which
  arrives far below source rate for this off-screen video). The preview
  ticker is capped at 60 fps to match export and avoid 90/120 Hz GPU load.
- A cold WebView can report `HAVE_ENOUGH_DATA` at 0:00 without a presented
  frame. The transport seeks 1 ms into the first frame once, retrying while
  the initial seek settles.
- The same build exported 576×1280 H.264 at a constant 60 fps: 932 frames,
  0.0007 ms maximum frame-interval error.
- Filmstrip extraction waits 20 s per decode on Android and retries once, so
  a slow emulator decoder cannot leave a flat clip.

### Sileo recorder check (2026-11-26)

- The real Sileo 0.1.6 component runs in a transparent WebView overlay. Home and
  the setup share `CutRoomRecordButton`; the setup Record control gets the same
  reveal animation.
- The native host container is placed at the **top from its first frame**; there
  is no bottom-to-top travel. A static boot pill performs the only entrance, a
  top-anchored Dynamic Island pop, then hands off to the real Sileo pill at
  identical geometry. It arrives compact (at 360 dp, the `WebView` is fixed at
  expanded dimensions inside `MainActivity`'s root `OverlayRoot` with
  `Display over other apps` gated in `SileoOverlay.show()`, so opening never
  triggers Android WindowManager move animations, WebView height-resize `rAF`
  stalls, or untouchable overlay 0.8 alpha clamping). Selective touch dispatch
  forwards only taps on the compact pill bounds so taps beside it reach the app;
  tapping the whole 40 px pill expands the body on a critically damped 600 ms
  Sileo spring (`bounce: 0`, no overshoot or horizontal/settle-back wobble).
  The body fill is 100% opaque from the first pixel and `[data-sileo-content]`
  animates height with `overflow: hidden` in lockstep with `<motion.rect
  data-sileo-body>` so controls reveal cleanly inside the dark card without
  bleeding over Home; 20 s without pointer/keyboard activity folds it back,
  and an unexpanded pill auto-dismisses after 10 s with a reverse pop exit.
  Home's press starts the overlay during its reveal (refreshing the 10 s timer
  if already compact), but never expands it.
- On the API 37 emulator, tapping beside the compact pill opened Settings, an
  outside tap folded the setup and reached the app underneath, System Back and
  Cancel closed it, and frame-by-frame capture confirmed 0.03 px horizontal pill
  stability with crisp 100% fill opacity and clipped content reveal. The setup
  stayed over the editor (same foreground task) without dimming it; leaving
  TapSwoop dismisses it, and a fresh launch shows no leftover setup.
- Start → Android consent → notification Stop opened the 7.57 s take in the
  editor. Its raw 720×1600 MP4 has no overlay and no black cutout.
- Still open: persistent pause/stop during capture, TalkBack traversal of the
  overlay WebView, and some real-device checks.

### Verified state (2026-11-25)

- Sileo floating recording setup on API 37: New recording opens the Sileo
  overlay after **Display over other apps**; Start removes it before consent;
  the notification pauses/stops; stopping opens the editor with the take. A raw
  launcher take has no overlay and no black pill. A secure overlay during
  capture was proven to leave a black pill-shaped cutout in the raw MP4, so the
  overlay is setup-only until a device comparison proves clean secure-layer
  omission (or single-app capture is chosen).
- The HUD fallback still runs when the overlay appop is denied; `verify-capture`
  expects that state.

### Camera track check (2026-12-14)

- `node dev/verify-camera-track.mjs` passes on the API 37 emulator and the
  Nord 5: the setup preview is upright and proportional; the take writes a
  valid 1280×720 H.264 `<take>-webcam.mp4` with a −90° display matrix and a
  `-webcam.json` offset; the editor session carries `webcamPath` and mounts a
  decoded 720×1280 `<video>` with `data-webcam-ready="true"`, still present
  after the late recorder echo.
- `CAMERA_PAUSE=1` adds a pause/resume to the same verifier; the emulator
  joined two camera segments into one valid track and kept the −90° matrix
  (`MediaMuxer.setOrientationHint` on the join).
- Fixed en route: the preview no longer double-rotates (the camera HAL
  already orients the SurfaceTexture); the Camera2 session excludes the
  torn-down preview surface while a track is active (`Surface was
  abandoned`); the join waits for MediaRecorder's final `moov`; the bridge
  treats an explicit JSON-null `webcamPath` as absent and restores a real
  track after the recorder's camera-less echo.

## Reliability handoff (2026-12-18)

Read docs/ANDROID.md for storage mirroring, native fallback stop recovery,
rotation mapping, scratch cleanup and export protection. The tour supports
deferred setup. Library deletion is permanent. Keep the progress card Back
confirmation and the hidden Android cursor switch. Live rotation and fallback
stop handoff still need dedicated device checks.

## Onboarding compare + in-app review (committed `27ce1e2`, 2026-12-22)

Merged 6/5-page onboarding (welcome ImageCompare, acquisition slide with
real Google Play prism + Phosphor users icon, focus/cutroom/account/setup),
welcome compare redesigned (fluid size, 720x800 before/after recordings,
After = recording with built-in macOS Tahoe wallpaper margins baked into
the video, bottom pill handle, caption row) and first-export Play In-App
Review (`InAppReview.kt`, token from export finalize, foreground-gated,
once-per-install claim). Gates: bridge 34/34, strict parity 137/208,
focused renderer 200/200, `tsc` clean, onboarding verifier (360/390/430,
200% text, reduced motion, dark) pass, patch LF reverse-check clean.
Detail in `graphify-out/AGENT-START-HERE.md`.

## Reliability and security pass (2026-12-21)

Committed in `472fc58` after a full code audit. Gates green:
`node --test bridge/bridge.test.mjs bridge/android.test.mjs` (32), strict
parity (127/208 methods implemented, 81 fallback, 0 events missing),
`:app:testDebugUnitTest` (235 tests), `:app:assembleDebug`,
`:app:assembleRelease`, `:app:lintDebug` (0 errors; 78 warnings), renderer
focused suite (161 tests in 7 gate files + 44 regression tests) and
`tsc --noEmit` clean in `tapswoop-upstream/`, patch reverse-check clean.

- **Path/media security:** `ProjectStore.protectedSourcePaths` no longer calls
  `MediaRegistry.expose` on arbitrary paths (`libraryRelative` /
  `isWithinRootOrKnownLink` are non-mutating); `resolveMediaArg` /
  `resolveAssetArg` confine renderer-supplied paths to the media root, known
  links or the asset tree; `openExternalUrl` blocks 127/8, 0.0.0.0, numeric
  IPv4 shorthand, IPv4-mapped IPv6 and `localhost.` variants.
- **Data protection:** failed segment joins keep source scratch segments for
  recovery; `setRecordingsRemoved`/`deleteRecording`/trash sweeping serialize
  under `trashLock`, refuse during capture and skip saved-project/live
  references; project save rolls back body/thumbnail on metadata failure;
  `saveNamed` is synchronized; trash deletes AtomicFile `.bak` shadows and
  compares canonical current paths; tokenized media URLs are collected as
  project sources; export finalize replaces stale caption sidecars;
  `finishWallpaperImport` drops closed-size guards.
- **Capture/session:** pause/resume serialized on `CaptureSession.commandLock`;
  `onCaptureStopped` publishes `IDLE` last under one lock; duplicate
  `ACTION_START` no longer resets a live session; stop-time fit/join/transcode
  runs outside `captureLock`; storage-full tracking spans the whole take;
  recovery drains the failed microphone and counts camera outcomes once;
  camera join slots use recorded `startedMonoUs`; `RecordingImport` carries
  last PTS across clips and handles >8 MiB samples / EOS correctly;
  `MicrophoneCapture.start` is lint-suppressed with a cleanup guarantee.
- **CameraBubble:** camera-thread tasks are wrapped (no HandlerThread crash),
  window-add failure clears dead threads, `stopTrackSegment` fails handles on
  a dead handler, main thread no longer awaits camera teardown, MediaRecorder
  is released on prepare failure, and teardown/start use a generation token;
  static views are WeakReferences; internal inset warning suppressed on API<30
  fallback.
- **Telemetry:** home-icon walk checks deadline/cap before every `getChild`;
  display-size cache invalidates on `SET_SCREEN_SIZE`; late retry clicks
  honour focus arbitration/dedupe; duplicate binds keep the stall heartbeat;
  `TelemetryClient` adds failure-aware `samplesOrNull`,
  `currentPausedTotalMsOrNull` and `alignOriginToChecked` (wired into
  `ScreenCaptureService` with retries/fallbacks); bounded window map; focus
  dedupe and button suffix fixes; recycle leak fixes.
- **Host/bridge:** `NativeBridge` is constructed off the UI thread and closed
  on `onDestroy`; startup/attach callbacks check destroyed state; static
  emitter cleared; permission prompts post to main and share one future;
  `FLAG_SECURE` restored on recreation mid-take; `onRenderProcessGone` guarded;
  `ExportForegroundService` rolls back active state and handles Android 15
  `onTimeout`; `RendererAssets` installs via staging swap and stamps only on
  success; `Countdown` start/cancel race fixed; `HalogenTimerView` pause/restore
  freezes the wave; `DocumentPicker` clears pending on detach and uses
  per-request cancel tokens; `SileoOverlay.hideLocked` withdraws a queued
  480 ms start. `TapSwoopServer` uses a bounded queue + request-deadline
  watchdog; `SettingsStore` merges recording preferences under a process lock;
  telemetry/diagnostic/thumbnail writes are atomic or synchronized; feedback
  attachments/projects/thumbnails are size-capped.
- **Bridge JS/scripts:** request IDs carry a per-document epoch; mutating
  native failures return `{success:false}` instead of optimistic defaults;
  native calls time out; subscription/token caches retry on failure;
  `findDuplicateRecordingSources` fallback shape fixed; predictive Back
  commit uses live animation progress; parity splits 208 methods from 26
  events, checks sync dispatch and JS-interface names, rejects overlap;
  `build-android.ps1` requires `bridge-host/android.js` and quotes
  `user.home`; `build-renderer.mjs` accepts entity/Unicode `app_name`.
- **Renderer patch + assets:** paused seek no longer commits the dedup frame
  key while `video.seeking`; webcam pointer cleanup listens on window
  blur/visibility/pointercancel and ignores non-primary mouse buttons;
  `useBackPreview` uses a synchronous ref; `ProjectCard` rename uses a
  per-edit session token; `RecorderSetup` uses phase/expanded refs and guards
  delayed host calls; export runner sets `exportError` on early returns.
  `patches/tapswoop-android.patch` regenerated (LF, reverse-check clean) and
  `app/src/main/assets/renderer/` rebuilt with `node scripts/build-renderer.mjs`.
- **Review-driven follow-ups:** `CameraBubble.stopInternal`/`closeCamera`
  capture the handle a teardown owns and clear the track slot immediately, so
  an old teardown/start barrier cannot fail a new take's handle or drop a
  second stop's latch; timeout cleanup closes only stale camera state.
  `ScreenCaptureService` fails a pending start accepted during `stopping`
  instead of stranding `CaptureSession.pendingStart`; `RecordingImport`
  reports the actual shifted second-clip `sourceStartMs`. `ProjectStore`
  restores previous body/thumbnail content even when it came from `.bak` and
  exposes `withLibraryLock`, which `NativeBridge` holds across reference
  checks + deletion/removal/staging/sweep so a concurrent save cannot race.
  `ExportStreams.finalize` always clears stale caption sidecars beside the
  destination. `TapSwoopServer` uses a progress-aware idle watchdog (resets on
  each streamed chunk) instead of a fixed wall-clock cutoff.
  `ExportForegroundService` does not roll back an already-active service on a
  failed refresh start. `RendererAssets` restores a crash-left backup and
  cleans stale staging/backup trees. `MainActivity` mirrors `FLAG_SECURE` both
  ways on create/resume.
- **Device verification on API 37 emulator (final APK):** `verify-token` and
  `verify-editor` pass; `verify-autozoom` passes with Tap focus enabled
  (4 fitted visits, 250 ms lead, depth 2). `verify-cut-room-ui` (main,
  `--save-recovery`, `--library-deletion`), `verify-onboarding-ui`, and
  `verify-recorder-ui` pass in Chromium. `verify-mixed-append` and
  `verify-capture`/`verify-telemetry` hit pre-existing emulator flakiness:
  baseline HEAD fails `verify-mixed-append` too (Media3 transcode timing), and
  `verify-capture` showed emulator audio starvation (microphone sample counts
  far below real time) with unchanged `MicrophoneCapture` code; telemetry
  verification was blocked by a 3s SystemUI accessibility stall / Settings UI
  dump. Re-run those on a quiet emulator/device.
- Still open (product/release decisions, not done here): Play declarations,
  forced Vite dev flags, unused media permissions,
  caption/GIF-optimize/cloud features on fallback, dependency upgrades,
  instrumentation tests and remaining emulator/device verifier runs.

## Touch editor handoff (2026-12-18)

- Cut Room renders TouchTimelineControls in the tool row. Preserve ruler
  scrubbing, timeline magnification through trims and the native motion
  contract. Use existing clip merge and region deletion commands.
- PlaybackView owns manual focus hit testing. Child controls handle their own
  pointers. TouchPresentation supplies MP4 defaults only for preferences.
  Keep the selectable MP4 settings, progress and save recovery UI and Settings → Recording → Take the tour.
- The export session owns foreground protection through `setExportInProgress`.
  The card's active flag is for Back navigation. Keep Save Again available
  after dismissal and test with `node dev/verify-cut-room-ui.mjs --save-recovery`.
- Run both packaged UI verifiers in docs/COMMANDS.md after renderer changes.
  Refresh Graphify with `graphify update .` and check changed symbols via MCP.

## Release blocker 1: targetSdk 36 (2026-12-25)

- `app/build.gradle.kts` now sets `compileSdk = 36` and `targetSdk = 36`
  (Google Play API 36 requirement). Merged debug/release manifests report
  `targetSdkVersion="36"`; debug/release builds, lint-vital, Crashlytics
  mapping upload and 314 JVM tests pass.
- Fixed an Android 16/phone camera-track race found while validating:
  `CaptureSession.stopAsyncInternal` sets phase `FINALIZING` before the service
  stops, so `SileoOverlay.hideLocked` saw `isRecording()` false and posted
  `CameraBubble.stop()`, tearing down the camera thread before
  `stopTrackSegment` posted. A new `CaptureSession.isRecordingOrFinalizing()`
  gates the bubble stop; the capture service now stops the last camera segment
  itself. Verified with `verify-camera-track.mjs` on Nord 5 (normal and
  `CAMERA_PAUSE=1`: 1280x720 webcam H.264 duration 18.19 s, rotation 90,
  preview/editor overlay ready, sidecar offset 3012 ms).
- Device checks on Nord 5 (Android 16) with targetSdk 36 debug build:
  `verify-cut-room-chrome.mjs` passes (status/nav bars in light+dark, Android
  Back closes language list, Settings, library drawer; expected Home ground
  updated to `#f0f0f0`/`#1c1c1c`); `verify-predictive-back.mjs --phone` passes
  left-edge peek/cancel/right-edge commit; `verify-audio-export.mjs --phone
  --motion` passes (H.264 1920x1920 60 fps, 240 frames, AAC, 113 visual
  changes; harness updated for the sheet's current destination row/reload
  and reads output size from the export sheet); camera track recording with
  MediaProjection consent (Android 16 "Cast" button handled in harness).
- Release APK rebuilt after the camera fix. Still to do before Play: release
  signing/AAB + Firebase SHA-1s, release device smoke test, forced Vite dev
  flags, privacy policy/Data Safety, Play declarations/listing.

## Release blocker 2: release signing and signed AAB (2026-12-25)

- Generated the Play upload key at `.build-signing/tapswoop-upload.keystore`
  (RSA 4096, alias `tapswoop-upload`, validity 10,000 days; SHA-1
  `92:70:D0:EA:BB:7F:F4:C6:E4:70:50:0D:F9:A9:EF:F4:0A:F2:6F:97`, SHA-256
  `B8:41:28:89:8E:8C:6D:AC:74:B7:3B:20:66:BE:E0:B8:64:24:67:A8:67:08:24:4B:4E:B8:E6:9E:63:61:C9:13`).
  Passwords are in ignored `local.properties` (`tapswoop.uploadStoreFile`,
  `tapswoop.uploadStorePassword`, `tapswoop.uploadKeyAlias`,
  `tapswoop.uploadKeyPassword`); `.build-signing/` and `*.keystore` are
  git-ignored. **Back up this keystore + password**; losing the upload key
  needs a Play Console upload-key reset.
- `app/build.gradle.kts` reads the upload key from `local.properties` or
  `TAPSWOOP_UPLOAD_*` env vars and applies a `release` signingConfig when
  present (fresh checkouts still build debug; release stays unsigned until
  configured). `:app:bundleRelease` signs `app/build/outputs/bundle/release/app-release.aab`
  (77.9 MB); `:app:assembleRelease` signs `app/build/outputs/apk/release/app-release.apk`
  (82.75 MB). Both verified with the upload certificate.
- Added upload SHA-1 and SHA-256 to Firebase production Android app
  `1:177955166173:android:dbdca51340945a17a5c834` via `firebase apps:android:sha:create`
  and refreshed `app/google-services.json` / `app/src/debug/google-services.json`
  (new Google OAuth Android client `...r8ok6g4v...`; old debug SHA-1 stays for
  debug builds). **Still needed:** add the Play App Signing key SHA-1 from Play
  Console to Firebase after the first AAB upload / App Signing setup.
- Fixed R8 stripping `CrashlyticsRegistrar` and
  `FirebaseInstallationsKtxRegistrar` no-arg constructors in release:
  `app/proguard-rules.pro` now keeps `public <init>()` for every
  `com.google.firebase.components.ComponentRegistrar` implementation.
  Release logcat now prints `FirebaseCrashlytics: Initializing Firebase
  Crashlytics 19.0.3 for app.tapswoop.android` with no ComponentDiscovery
  warnings. Release fatal (`--ez tapswoop.crashTest true`) and non-fatal
  (`--ez tapswoop.nonFatalTest true`) QA hooks upload with HTTP 200 on the
  Nord 5; the hooks are now enabled in all build types (explicit adb extras
  only).
- Signed release installed on Nord 5 (`app.tapswoop.android`): onboarding
  walked through all 6 pages, Continue without signing in, Finish setup later
  reaches Home; dark UI and edge-to-edge bars render. Onboarding setup copy
  still says "Recording needs an account..." while guest/no-account is offered
  — review before Play.

## Legal pages, Play pack and upload key backup (2026-12-25)

- Upload key backed up outside the repo to
  `~/Documents/TapSwoop-upload-key-backup/` and
  `~/OneDrive/Documents/TapSwoop-upload-key-backup/` (keystore + `README.txt`
  with alias/passwords/fingerprints; SHA-256 of backup keystore matches
  `.build-signing/tapswoop-upload.keystore`: `E16094E4…FEED7`).
- Firebase Hosting site `tapswoop-android` now serves the legal/support pages
  from `hosting/` via root `firebase.json` (also configures Firestore rules):
  `/privacy`, `/terms`, `/delete-account`, `/billing`, `/contact`, `/`
  (live at `https://tapswoop-android.web.app`). Deployed with
  `firebase deploy --only hosting,firestore:rules --project tapswoop-android`.
- `LegalLinks.tsx` default origin changed to `https://tapswoop-android.web.app`
  (tests updated, patch regenerated LF, reverse-check clean); built
  `OnboardingController-CM-akl7r.js` string updated directly. Verified on the
  signed release on Nord 5: onboarding account page → Privacy Policy opens
  Chrome at the hosted policy (dark mode renders).
- Play Console registration fee not yet paid, so no Play Console changes.
  Prepared `docs/PLAY-SUBMISSION.md` with hosted URLs, Data Safety answers,
  accessibility/FGS declarations, listing copy link, AAB hash
  (`64DCA515…D8BFA`), and the post-upload Play App Signing SHA-1 step.
- Onboarding setup copy fixed in `TapSwoopOnboarding.tsx` + built
  `EditorWindow-lqCsgZNy.js` (and patch regenerated): now “Recording needs the
  microphone and screen sharing. Tap focus adds automatic zooms. No account is
  required.”, verified on the signed release.
- Signed-release runtime QA on Nord 5 (2026-12-25): Google sign-in with
  `neerubhavishreyas@gmail.com` succeeded (upload SHA OAuth client works);
  release feedback note stored as `buildType=release` with `bugReport`
  (3,110 chars) + `diagnosticsSummary` (81 chars), doc deleted after check;
  screen+mic recording started after Android mic/notification/Cast consents,
  stopped from the notification, handed off to the editor; release export
  produced 872×1920 H.264 High 60/1 CFR, 3,080 frames / 51.33 s, AAC, saved
  to `Movies/TapSwoop`; first-export popup appeared; Privacy Policy link
  opened hosted policy. Release test artifacts cleaned and release reinstalled
  fresh.
- Still pending before Submit: pay fee/create app/upload AAB; add Play App
  Signing SHA to Firebase; record accessibility demo video; feature
  graphic/screenshots; optionally camera-on-release check; review Vite DEV
  flags; new personal account closed-testing check.

## In-app account deletion (2026-12-25)

- Google Play's account-deletion policy now has an in-app path:
  **Settings → Account → Delete account** (confirmation → Delete permanently).
  Android only; the hosted `/delete-account` URL and support email stay for
  signed-out/email requests.
- Native `authDeleteAccount` (Android-only bridge, `AccountDeletion.kt` +
  `NativeBridge.deleteAccountAsync`) deletes the signed-in user's own
  `/feedback` Firestore documents first (owner-scoped rules: `allow read,
  delete` when `resource.data.userId == request.auth.uid`), then deletes the
  Firebase Authentication user. If Firebase reports
  `ERROR_REQUIRES_RECENT_LOGIN`, the system Google picker re-authenticates the
  same account (email mismatch → `wrongaccount`) and retries. Anonymous guest
  feedback accounts are deletable too. Errors map to stable codes (`cancelled`,
  `wrongaccount`, `network`, `feedback-failed`, `reauth-failed`,
  `nocredential`, `noactivity`, `notsignedin`, `busy`).
- UI: `AccountDeletionSection.tsx` in the Settings Account category (source
  added to `DashboardSettings.tsx` + patch regenerated; built
  `EditorWindow-lqCsgZNy.js`/`editor-CxoGn29j.css` patched manually because
  custom PaperPlaneNote UI lives in built assets). Local projects/recordings
  are untouched. `account_deleted` Analytics event logs `account_kind` +
  `feedback_removed`.
- Verified on Nord 5 (2026-12-25): debug guest deletion removed anonymous Auth
  user `PkTt…` + 2 Firestore feedback docs; debug Google deletion after >5 min
  showed the Google reauth picker (same account selected), then deleted Auth
  user `MAKj…` + 4 feedback docs with project/recording files intact; signed
  release deletion under Settings → Account removed test Auth user `6Lwi…`.
  Google sign-in works again after deletion (new uid). Firestore rules
  deployed; test feedback docs/Auth accounts cleaned (0 users, 0 feedback
  docs at end); debug app signed out cleanly. Gates: JVM units 316/316, bridge
  36/36, strict parity (`137/208`), renderer focused 181/181, `tsc` clean,
  signed release AAB rebuilt (`72DAE1C4…A171`); `authDeleteAccount` uses the
  10-minute long-timeout list so the Google re-auth picker cannot time out.

## Firebase/analytics cleanup (2026-12-25)

- Removed the old separate `TapSwoop Debug` Firebase Android app
  (`1:177955166173:android:49c1552de117835da5c834`) permanently
  (`projects.androidApps.remove` with `immediate:true`). `firebase apps:list`
  now shows only **TapSwoop** (`...dbdca...`).
- Deleted the old **TapSwoop Debug** GA4 data stream (`16620324533`); GA4
  property `p571533257` now has only the **TapSwoop** stream (`16620217931`,
  package `app.tapswoop.android`).
- Closed both intentional Crashlytics test issues
  (`TapSwoop Crashlytics fatal test crash`, `...non-fatal test`); the Open
  issues list is empty. They remain under the Closed/muted filter until
  Crashlytics retention ages them out (no console delete action).
- Debug builds no longer use `versionNameSuffix = "-debug"`; debug and release
  both report version `0.1.0` (package `app.tapswoop.android.debug` stays
  separate only for side-by-side install). `build_type` remains the
  debug/release Analytics user property.
- Debug app private files (project, recording, exports, thumbs; ~303 MB) were
  backed up to `~/Documents/TapSwoop-debug-backup-20261225/debug-files.tar`
  and the debug package was uninstalled from the Nord 5 so only the release
  **TapSwoop** app remains on the phone. Firestore collections are empty,
  Authentication has 0 users, Storage bucket is unused, Hosting serves only the
  legal/support pages.

## Crash reporting, analytics and feedback diagnostics (2026-12-25)

- **One Firebase app:** debug and release both target production `TapSwoop`
  (`1:177955166173:android:dbdca51340945a17a5c834`), separated by the
  `build_type` user property. `app/google-services.json` (release) and
  `app/src/debug/google-services.json` (package `app.tapswoop.android.debug`,
  same mobile SDK app id) now feed the google-services/Crashlytics Gradle
  plugins (4.6.0 / 3.0.8); manual `resValue` google_* resources are gone.
  `FirebaseInitProvider` initializes the default app and Crashlytics before the
  Activity. `BuildConfig.FIREBASE_*` and env/local overrides remain for
  `FirebaseHost`/BuildConfig only.
- **Crashlytics** (`firebase-crashlytics` 19.0.3 via BOM 33.1.2): fatal/ANR/
  non-fatal reports with custom keys and breadcrumbs from `AppAnalytics.kt`
  (`breadcrumb`, `recordNonFatal`) and `NativeBridge.logAnalyticsEvent`;
  `recordCaptureFailed`, `recordExportFailed`, `recordCaptionsFailed`,
  `recordCompatibilityError`, `recordRendererGone` record non-fatals. Release
  `assembleRelease` runs `uploadCrashlyticsMappingFileRelease` and uploads
  `mapping.txt`. The existing disk-backed next-launch `app_crash` GA4 event
  and top-frame summary remain and the handler still chains to the previous
  handler. Debug-only launch extras: `--ez tapswoop.crashTest true` (fatal in
  `onCreate`) and `--ez tapswoop.nonFatalTest true`.
- **Analytics:** GA4 events, user properties, 23 custom dimensions and 29
  custom metrics are documented in `docs/ANALYTICS.md`; all definitions were
  registered in GA4 property `p571533257` on 2026-12-25 (24–48 h to apply).
- **Feedback diagnostics:** the account-menu / first-export PaperPlaneNote
  typed-note send awaits the redacted `collectFeedbackBundle()` and sends
  `includeDiagnostics`, `diagnosticsSummary` (<=1,000) and `bugReport`
  (<=280,000 chars, `tapswoop-bug-report` JSON). `FeedbackService` stores
  `bugReport` on `/feedback/{id}`; `firestore.rules` allows up to 300,000 and
  was deployed 2026-12-25. Rating-only sends omit diagnostics.
- **Verified on Nord 5 `b4ba93a8` (2026-12-25):** debug APK
  `F54420BD…63E6A0`, 314 JVM tests pass, debug+release resources carry the
  production `google_app_id` (no old `49c1552…` id), release mapping upload
  succeeded, non-fatal and fatal test hooks reached
  `crashlyticsreports-pa.googleapis.com` with HTTP 200, and a real typed note
  created Firestore doc `omG7yKulVMZei0WVlKbJ` with `diagnosticsSummary`
  (82 chars) and `bugReport` (17,701 chars starting
  `{"report":"tapswoop-bug-report"`). Test feedback docs were removed except
  that one plus the earlier "Analytics verification test".
- **Console verified (2026-12-25):** Crashlytics → TapSwoop shows both test
  issues under open issues: `MainActivity.onCreate java.lang.RuntimeException
  - TapSwoop Crashlytics fatal test crash` and `MainActivity.onCreate
  java.lang.IllegalStateException - TapSwoop Crashlytics non-fatal test`
  (OnePlus / Android 16; non-fatal Keys show `last_failure_category=test`, log
  `nonfatal test/intent: TapSwoop Crashlytics non-fatal test`).
  Project settings → Alerts → Crashlytics → Android TapSwoop was updated:
  Basic Alerts new fatal, new non-fatal and new ANR now send **Email**
  (trending was already Email; regressed Email + In-console); Velocity Alerts
  fatal/ANR were already Email + In-console (25 users / 1%).

## Open work and known limits

- **The in-take HUD is visible in full-display recordings.** During the
  take, `SileoOverlay` destroys the setup `WebView` and mounts the native
  `HalogenTimerView` inside a compact system overlay window (40dp pill, 30 fps
  Halogen dot-wave timer, draggable with persisted `hudCenterX/Y`) plus a
  separate small panel window for Pause/Stop/Hide, so opening controls never
  resizes or moves the pill. The HUD does not use `FLAG_SECURE`: both the
  API 37 emulator and the Nord 5 paint secure overlay windows as a window-sized
  black patch inside MediaProjection recordings, so the flag is dropped and the
  take shows the real pill/panel exactly as it floats. Single-app capture in
  the Android consent dropdown yields a counter-free take on any device, and
  the foreground notification remains the fallback for the take.
  Front-camera capture records a separate `<take>-webcam.mp4` track plus a
  `-webcam.json` placement/sync sidecar by default (see `docs/ANDROID.md`).
  Keeping the camera visible while recording uses the overlay instead and
  skips the separate track. The setup WebView follows its inset-padded host,
  with scrollable options and a fixed action row. The preview arrives display-oriented from the HAL,
  so the client only applies square-pixel cover-crop and the selfie mirror.
  The raw landscape track carries the MP4 orientation hint (90 on the Nord
  5's 270 sensor in portrait), which the pause/resume join re-applies. The
  Camera2 session excludes the preview surface while a track is active and
  the join waits for MediaRecorder's final `moov`. Verified on the API 37
  emulator and Nord 5: 1280×720 H.264 rotation −90, editor bubble 720×1280
  ready, pause/resume joined track upright.
- **Recording-load evidence is emulator-measured; a Nord 5 take is pending.**
  The final build `a34c1947` is installed on both devices. The four preserved
  Nord 5 project, recording and sidecar files still match their SHA-256
  baseline after installation, with no active projection. Real-phone CPU,
  jank and Play Store tap verification still need a recording approved on
  the phone; do not automate its consent dialog.
- **TapSwoop misses the status bar and notification shade on the tested Nord
  5 build.** Explicit full-display consent reproduced it in the raw MP4.
  The Play-installed XRecorder captured both on the same phone, verified in
  its original MP4. The shipped OxygenOS screen-share controller verifies
  both app identity and signing certificate against vendor exceptions.
  XRecorder's installed signer matches its default entry; TapSwoop and the
  standalone test took the protected branch. Requesting the full display
  does not change this decision. No public API remedy has been verified;
  the OnePlus compatibility report was submitted and a response is pending. See the
  [capture investigation](docs/MOTION-PARITY.md#next-systemui-capture-check);
  preserve system privacy protections and approved motion.
- Touch focus is the clicked view's clipped on-screen centre (rejecting
  oversized background containers and off-screen slide artifacts). Non-clickable
  surfaces produce no zoom. `TYPE_VIEW_SELECTED` catches horizontal
  navigation tabs and segmented bars across apps (filtering out initial launch
  selections, ViewPagers, and lists), Chrome's overflow popup aligns with the
  three-dot toolbar button without waiting for popup settle, and Home/dock
  launches across installed launchers fall back to observed icon bounds when
  the launcher consumes its click. Observe-only accessibility is deliberate;
  `setMotionEventSources` would consume input from the recorded app.
- Tap focus readiness must check the live click subscription. On Android 16
  a duplicate binding can reset the client without `onUnbind`, including
  well after startup. The startup retry must respect the system switch and
  require a callback after recovery, and the retained initialization is
  rechecked every second for the life of the binding so a mid-take reset is
  repaired instead of silently losing the take. To reproduce a silent
  connection, avoid `uiautomator dump` even during consent: it can rebind
  the service and mask the failure.
- Imported clips have no TapSwoop telemetry, so zooms must be added manually.
- Compatible clip appends copy samples. Mixed formats use Media3 at the base
  clip's display size; unsupported hardware codecs or sizes return an error.
- The build forces development flags (`vite.android.config.mjs`); replace them
  with a local permission gate before release.
- Model downloads, cloud, and auto-updates are intentionally absent.
- Emulator ANRs during verification coincided with host memory pressure.

## Evidence

Artifacts are written to `dev/verification/` and are not tracked:
`autozoom-report.json`, `p0-final.mp4`, `p1-reliability.json`,
`oneplus-nord-5-motion-fhd60.mp4`, and `android-motion-parity.mp4`, plus the
source and export checks in `docs/MOTION-PARITY.md`. Regenerate rather than
commit them.

## Project knowledge outside the repo

OpenChamber notes, todos, and plans are stored by the app, not in this
repository. The one open item recorded there is the Nord 5 SystemUI capture
limitation described above; everything else lives in the docs listed at the
top.

## Pre-Play-Store fix pass (2026-12-26)

- Full pre-Play audit fixes landed: prominent Accessibility disclosure
  (`TapFocusDisclosure.kt`, all routes), debug-only release QA crash hooks,
  SileoOverlay/TapSwoopServer URL+Host+Origin hardening, account deletion
  reauth then account delete (feedback retained in `/feedback`; `Source.SERVER`
  + `WriteBatch` helper kept for requested feedback removal),
  `TapFocusDisclosure` custom Cut Room-themed dialog, FeedbackService
  timeout/redaction/JSON validation, AppAnalytics/sanitize off-main changes,
  Android diagnostics redaction, WebGL context-loss cleanup, renderer optional
  Tap focus/permissions/AccountSettings/ErrorBoundary/48 dp targets/bridge
  hardening/copy, data-extraction rules, AD_ID/AdServices removal, arm64-only
  ABI, lint `abortOnError`, licenses/terms/privacy deployed at
  `https://tapswoop-android.web.app` (`/licenses` live).
- Verified: bridge `53/53`, strict parity `137/208` (`0` drift), focused Vitest
  `443/443`, `tsc --noEmit` clean, JVM `331/331`, lint `0` errors/`56`
  warnings, debug + signed release APK + signed AAB built, release APK installed
  on Nord 5 (`b4ba93a8`) with clean launch logcat, UI verifiers
  (`verify-cut-room-ui` + `--save-recovery` + `--library-deletion`,
  `verify-onboarding-ui`, `verify-recorder-ui`) pass, patch LF + reverse-check
  OK. Release AAB/APK hashes are recorded in `docs/PLAY-SUBMISSION.md`.
- Play Store external steps still open: registration fee/app creation, upload
  AAB, add Play App Signing SHA to Firebase, declarations/demo video, feature
  graphic/screenshots, wallpaper copyright decision. See `docs/ANDROID.md`
  "Pre-Play-Store fix pass (2026-12-26)" for details and remaining limits.

## Brand removal pass (2026-12-26)

- App UI/assets, Kotlin namespace (`app.tapswoop.android`), bridge, project and
  preference names, tests, scripts and docs now use TapSwoop/tapswoop only.
  Upstream Recordly attribution remains only in `LICENSE.md`,
  `THIRD_PARTY_NOTICES.txt`/`hosting/` legal pages and docs license notes, as
  AGPL-3.0 requires.
- Legacy `recordly*` strings remain only in `LegacyStoreMigration.kt`, the
  bridge storage migration, and legacy project/session suffix checks so
  existing installs keep their data (`.recordly*` -> `.tapswoop*`, settings and
  localStorage keys). Do not remove those compatibility branches.
- Upstream checkout is now `tapswoop-upstream/`; renderer patch is
  `patches/tapswoop-android.patch` (LF, reverse-check and clean-checkout check
  pass); patch README and docs were updated. GitHub repositories were renamed
  to `Dittomao/tapswoop-android` and `Dittomao/tapswoop-android-ai-studio`
  (old URLs redirect).
- Packaged renderer at `app/src/main/assets/renderer/` was debranded in place
  (it contains custom UI beyond the tracked upstream patch); `recordly-hero.png`
  was removed from wallpapers. Fresh `node scripts/build-renderer.mjs` runs
  still rebuild from `tapswoop-upstream/` and do not include those custom
  built-asset features; update the upstream source before rebuilding.
- Gates: bridge 53/53, strict parity OK (`137/208`), upstream `tsc --noEmit`
  clean, focused Vitest 199/199, JVM 331/331, packaged Chrome UI verifiers
  (`verify-cut-room-ui`, `verify-onboarding-ui`, `verify-recorder-ui`) pass.
  Debug APK launched on API 37 emulator with TapSwoop Home/branding. Release
  APK/AAB rebuilt and signed with upload key (hashes in
  `docs/PLAY-SUBMISSION.md`); phone not attached this pass. Local `hosting/`
  edits (repository URLs) still need `firebase deploy --only hosting --project
  tapswoop-android`.

- Wallpapers (2026-12-26): all old bundled wallpapers (macOS/Windows/legacy)
  were removed from `app/src/main/assets/renderer/wallpapers` and
  `tapswoop-upstream/public/wallpapers`; eight curated backgrounds
  (`aurora-mesh.png`, `lavender-waves.png`, `ember-grain.jpg`,
  `iris-grain.jpg`, `violet-haze.jpg`, `midnight-gradient.jpg`,
  `emerald-nebula.jpg`, `blue-glass.jpg`) ship instead. Default and
  `TouchPresentation` wallpaper is `/wallpapers/midnight-gradient.jpg`.
  Preview uses `bg-cover bg-center` and export uses the shared cover helpers;
  56 export checks (8 wallpapers x 7 aspect ratios) confirmed no bars. See
  `docs/WALLPAPERS.md`.
