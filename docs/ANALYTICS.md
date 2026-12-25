# TapSwoop analytics

TapSwoop writes product analytics through Firebase Analytics (Google Analytics 4).
All reporting code lives in `app/src/main/java/app/recordly/android/AppAnalytics.kt`
plus a few renderer events that go through the existing `logAnalyticsEvent` bridge.

## One stream: TapSwoop

The debug and release build types both use the production Firebase Android app
`app.tapswoop.android` (`1:177955166173:android:dbdca51340945a17a5c834`).
Previously debug used the separate `TapSwoop Debug` app
(`...49c1552de117835da5c834`), so debug installs only ever appeared in the
"TapSwoop Debug" GA4 stream while "TapSwoop" stayed empty.

`gradle.properties` now points `tapswoop.firebaseApplicationIdDebug` at the
production app ID; `TAPSWOOP_FIREBASE_APPLICATION_ID_DEBUG` /
`local.properties` still override the BuildConfig value if a separate debug app
is ever wanted (the resource config comes from `google-services.json`).
`google_app_id`, `google_api_key`, `project_id` and `gcm_defaultSenderId`
resources come from the google-services Gradle plugin using
`app/google-services.json` (release, package `app.tapswoop.android`) and
`app/src/debug/google-services.json` (debug, package
`app.tapswoop.android.debug` mapped to the same production mobile SDK app ID).
The default FirebaseApp and Crashlytics are initialized by `FirebaseInitProvider`
from these resources before the Activity starts.

- Everything from debug and release installs now lands in the **TapSwoop**
  stream. `build_type` (user property, `debug`/`release`) separates them.
- **Cleanup (2026-12-25):** the old separate Firebase Android app
  `TapSwoop Debug` (`...49c1552de117835da5c834`) was permanently removed from
  `tapswoop-android`; the GA4 property now has only the **TapSwoop** data
  stream (`app.tapswoop.android`, stream `16620217931`); the old
  `TapSwoop Debug` stream (`16620324533`) was deleted. The two intentional
  Crashlytics test issues (`TapSwoop Crashlytics fatal test crash` and
  `...non-fatal test`) were closed so the Open issues list is clean (closed
  issues remain under the Closed/muted filter until Crashlytics retention
  ages them out). Debug builds now also share the release `versionName`
  (`0.1.0`) so only `0.1.0` appears in version lists; `build_type=debug` is
  still the separating property. The phone debug install was backed up and
  removed so only the release TapSwoop app remains on the device.
- Auth, Firestore and Google sign-in are project/package/SHA based and continue
  to work with the debug package (verified on a Nord 5: anonymous feedback
  submission returned `success`, `analyticsLogged` and `firestoreSaved`).

## What is collected

Privacy: counts, dimensions, coarse buckets and sanitized strings only. No
file paths, URIs, e-mails, note text beyond the existing 96-char sanitized
`note_short` on feedback, and no recording content. Feedback notes also carry
the redacted diagnostics bundle (`bugReport`, see Crashlytics & diagnostics
below) in Firestore only, never in Analytics parameters. Every entry point is
wrapped so analytics can never break the app.

### GA4 automatically collected (no code)

`first_open`, `session_start`, `user_engagement`, `screen_view`, `app_update`,
`os_update`, `app_remove`, etc. These already answer DAU/WAU/MAU, retention
and session metrics.

### App lifecycle

| Event | Trigger | Parameters |
|---|---|---|
| `app_open` | `MainActivity` enters the foreground (`AppAnalytics.onActivityStarted`; 20 s stop debounce so pickers/consent dialogs don't double count) | `launch_type` (`cold`/`warm`), `opens_week`, `opens_month`, `total_opens`, `days_since_install`, `project_count`, `total_exports`, `total_recordings`, `avg_recording_sec` |
| `editor_ready` | Renderer editor surface mounts (renamed from `app_opened` to avoid double counting) | `surface=editor` |

`project_count` is read from the on-disk library at each open; open counters
reset on ISO week / calendar month boundaries.

### Projects and editing

| Event | Trigger | Parameters |
|---|---|---|
| `project_created` | New save, Save As copy, import | `project_count`, `clip_count`, `zoom_count`, `annotation_count`, `caption_count`, `audio_region_count`, `duration_sec` |
| `project_saved` | Save of an existing project (including autosave) | same as `project_created` |
| `project_opened` | `loadProjectFile` / `openProjectFileAtPath` of an explicit project | `project_count`, `clip_count`, `zoom_count`, `annotation_count`, `caption_count`, `duration_sec` |
| `project_deleted` | `trashProjectFiles` removes at least one project | `removed_count`, `project_count` |
| `recording_appended` | `importRecording` joins a clip into the timeline | `duration_sec` |
| `auto_captions_started` | Caption generation starts after the model resolves | `model_id`, `language`, `has_webcam` |
| `auto_captions_completed` / `auto_captions_failed` | Caption generation ends | existing (`model_id`, `audio_source`, `processing_ms`, `cue_count` / `category`, ...) |
| `feature_used` | Editor tool clicks (renderer) | existing |

### Recording funnel

| Event | Trigger | Parameters |
|---|---|---|
| `recording_started` | `ScreenCaptureService` encoder starts | `has_mic`, `mic_active`, `has_camera`, `camera_mode` (`track`/`overlay`/`none`), `width`, `height`, `encode_width`, `encode_height`, `fps` |
| `recording_completed` | Finished take | existing (`duration_sec`, `duration_min`, `avg_recording_min`, `size_mb`, `has_mic`, `has_camera`, `recording_count`) + `avg_recording_sec` |
| `recording_failed` | Capture start/finalize error | existing (`stage`, `category`, `reason`, `android_api`, `device_model`) |
| `recording_canceled` | Consent dialog denied/timed out, or countdown cancelled | `stage` (`consent`/`countdown`) |

### Export funnel

| Event | Trigger | Parameters |
|---|---|---|
| `export_started` | Export runner begins after settings resolve (renderer) | `width`, `height`, `frame_rate`, `encoding_mode`, `pipeline_model` |
| `export_render_finished` | Render/encode pipeline returns (renderer) | `success`, `pipeline_model`, `recovery`, `width`, `height`, `frame_rate`, `encoding_mode`, `duration_sec`, `elapsed_ms` |
| `export_completed` | Successful publish in `ExportStreams.finalize` | `export_count`, `size_mb`, `has_captions`, `caption_sidecar_ok`, `export_width`, `export_height`, `export_fps`, `export_mode`, `pipeline_model`, `export_duration_sec`, `encode_elapsed_ms` |
| `export_failed` | Validation/storage/gallery failure | existing (`stage`, `category`, `reason`, `android_api`, `device_model`) |

`exportMeta` is now sent from the renderer in the `finalizeExportedVideo`
payload; the Save Again retry path omits it, so a retried finalize logs the
success without the extra dimensions/params (`export_count` still increments).

### Account, onboarding, feedback, reliability

Existing events, unchanged: `onboarding_step`, `onboarding_completed`,
`onboarding_acquisition`, `signin_completed`, `user_feedback_submitted`,
`in_app_review_requested`, `compatibility_error`, `renderer_process_gone`,
`app_crash`, `auth_signed_out` (new, on sign-out).

Account deletion (added 2026-12-25 with the in-app Delete account flow):
`account_deleted` with `account_kind` (`google` / `anonymous`) and
`feedback_removed` (count of Firestore feedback docs deleted). The event count
is collected immediately; register its two parameters as event-scoped custom
dimensions in GA4 Admin if breakdowns are needed (the previously registered
23 dimensions / 29 metrics are unchanged).

### User properties

Existing: `device_brand`, `device_model`, `android_release`, `android_api`,
`cpu_abi`, `app_version`, `build_type`, `total_exports` (bucket),
`total_recordings` (bucket), `acquisition_source`, `has_tap_focus`,
`first_export_rating`.

New: `opens_week_bucket`, `opens_month_bucket`, `project_count_bucket`,
`avg_recording_bucket`, `install_age_bucket`, `last_export_mode`.
All buckets use `0`, `1`, `2-4`, `5-9`, `10-24`, `25-49`, `50+` except:

- `install_age_bucket`: `0`, `1-7`, `8-30`, `31-90`, `91+`
- `avg_recording_bucket`: `under_10s`, `10-29s`, `30-59s`, `1-3m`, `3-5m`,
  `5-10m`, `10m+`

## GA4 custom definitions

Custom event parameters only become dimensions/metrics in reports and
Explorations after they are registered in **GA4 Admin → Data display → Custom
definitions**. All definitions below were registered for this property
(`p571533257`) on 2026-12-25: **23 custom dimensions** (11 event-scoped, 12
user-scoped) and **29 custom metrics** (event-scoped). Definitions take
24–48 h to apply; reports do not backfill data collected before registration
(raw params are still in BigQuery exports).

Custom metrics (event-scoped; unit in parentheses):

- `opens_week` (Standard), `opens_month` (Standard), `total_opens` (Standard),
  `days_since_install` (Standard), `project_count` (Standard),
  `total_exports` (Standard), `total_recordings` (Standard)
- `avg_recording_sec` (Seconds), `duration_sec` (Seconds),
  `export_duration_sec` (Seconds)
- `clip_count`, `zoom_count`, `annotation_count`, `caption_count`,
  `audio_region_count`, `removed_count` (Standard)
- `width`, `height`, `frame_rate`, `encode_width`, `encode_height`, `fps`,
  `export_width`, `export_height`, `export_fps`, `export_count` (Standard)
- `size_mb` (Standard), `elapsed_ms` (Milliseconds), `encode_elapsed_ms`
  (Milliseconds)

Event-scoped custom dimensions:

- `launch_type`, `export_mode`, `encoding_mode`, `pipeline_model`, `recovery`,
  `success`, `camera_mode`, `stage`, `has_mic`, `has_camera`, `mic_active`

User-scoped custom dimensions:

- New: `opens_week_bucket`, `opens_month_bucket`, `project_count_bucket`,
  `avg_recording_bucket`, `install_age_bucket`, `last_export_mode`
- Pre-existing properties also registered: `build_type`, `acquisition_source`,
  `first_export_rating`, `has_tap_focus`, `app_version`, `cpu_abi`

Free GA4 limits: 50 event-scoped dimensions, 50 custom metrics, 25 user-scoped
dimensions. The lists above fit.

## How to read the metrics you asked for

- **Exports over time / per user:** GA4 Explore (or Reports → Engagement →
  Events) with metric `Event count` filtered to `export_completed`; divide by
  `Total users` for exports per user. Compare with `export_started` for the
  completion rate, break down by `export_mode` / `export_fps` /
  `export_width` to see which settings people pick. `size_mb` and
  `export_duration_sec` describe output.
- **Average projects per user:** sum of `project_count` (custom metric) on
  `app_open` or `project_created` divided by event count gives the average
  library size at those moments; `project_count_bucket` shows the distribution
  (most users with 0, 1, 2-4...). For an exact lifetime projects-per-user
  figure use a BigQuery export or the Data API (sum/count per user).
- **Opens per week / month:** count `app_open` events. Per-user averages:
  - built-in: GA4 Overview → "Sessions per user" / active users (7-day and
    28-day windows) are ready-made proxies;
  - custom: `opens_week` / `opens_month` custom metrics on `app_open` (sum ÷
    `app_open` event count, or ÷ total users for the period), or `opens_week_bucket` /
    `opens_month_bucket` distributions. For a rolling 7-day / 30-day average,
    restrict the date range accordingly.
- **Average recording length:** `duration_sec` (or `avg_recording_sec` on
  `recording_completed`): sum of the custom metric ÷ event count. Also usable
  as a distribution via `avg_recording_bucket` or filter `duration_sec`.
- **Funnel / engagement:** Explore funnels
  `onboarding_step → onboarding_completed → recording_started →
  recording_completed → project_saved → export_started →
  export_render_finished → export_completed`, and
  `project_created/project_opened → export_started` for library reuse.
  `feature_used`, `auto_captions_started/completed`, `project_deleted`,
  `recording_appended` and `user_feedback_submitted` cover tool use,
  edit depth and feedback loops.

## Crashlytics & in-app diagnostics (2026-12-25)

Firebase Crashlytics (`firebase-crashlytics` 19.0.3 via BOM 33.1.2, Gradle
plugin 3.0.8, google-services plugin 4.6.0) captures fatal crashes, ANRs and
non-fatal exceptions in both build types (same production Firebase app; Console
shows crashes under **TapSwoop** for `app.tapswoop.android` and its debug
package). `isolatedProcess` telemetry stays outside Crashlytics.

- **Release deobfuscation:** `:app:uploadCrashlyticsMappingFileRelease` runs
  during `:app:assembleRelease` and uploads `mapping.txt` plus the
  `mapping_file_id` resource. Release builds must keep network access during
  the build or the mapping upload fails the build (normal for Crashlytics).
- **Custom keys:** `build_type`, `app_version`, `android_api`, `android_release`,
  `device_brand`, `device_model`, `cpu_abi`, `project_count_bucket`,
  `total_exports`, `total_recordings`; after failures `last_failure_category` /
  `last_failure_stage` (renderer gone also sets `renderer_did_crash`); after an
  export `last_export_mode`, `export_fps`, `export_width`, `export_height`.
- **Breadcrumbs (`last_action`):** `app_install/init`, `app_open launch=...`,
  `project_created|saved|opened|deleted count=...`, `capture_started mic=...
  camera=... mode=... WxH fps=...`, `capture_completed dur_sec=...`,
  `export_completed count=... mode=... fps=... WxH`,
  `recording_appended dur_sec=...`, `captions_started model=... lang=...`,
  `signed_out`, plus renderer events via `NativeBridge.logAnalyticsEvent`:
  `export_started pipeline=... mode=... fps=...`,
  `export_render_finished ok=... recovery=...`, `editor_ready surface=...`.
  `breadcrumb()` sanitizes to 120 chars and logs to Crashlytics; the same
  actions already emit the GA4 events listed above.
- **Non-fatals:** `recordNonFatal` is called once from `recordCaptureFailed`,
  `recordExportFailed`, `recordCaptionsFailed`, `recordCompatibilityError`
  and `recordRendererGone` (raw Throwable when the caller has one). The
  disk-backed previous-crash `app_crash` GA4 event and top-frame summary still
  run on the next launch, and the handler still chains to the previous
  (Crashlytics) handler.
- **Verification hooks (debug and release):** launch either package with
  `am start -n <package>/app.recordly.android.MainActivity --ez tapswoop.nonFatalTest true`
  to record the non-fatal test exception, or `--ez tapswoop.crashTest true` to
  throw `RuntimeException("TapSwoop Crashlytics fatal test crash")` during
  `onCreate`. Relaunch normally afterwards so Crashlytics finalizes/uploads the
  session, then look for `FirebaseCrashlytics: Initializing Firebase Crashlytics
  19.0.3 for app.tapswoop.android` (or `...debug`), `TRuntime.CctTransportBackend: Status
  Code: 200` and the Crashlytics dashboard. Release builds require the
  ComponentRegistrar constructor keep rule in `app/proguard-rules.pro`;
  without it R8 removes the registrar constructors and Crashlytics silently
  fails to initialize (logged as `ComponentDiscovery: Could not instantiate
  ...CrashlyticsRegistrar`).
- **Feedback diagnostics bundle:** the PaperPlaneNote note send path (account
  menu **Feedback** and the first-export popup) awaits the renderer's existing
  redacted collector (`collectFeedbackBundle()`: session log ring + persisted
  export diagnostics + native dump) and sends `includeDiagnostics`,
  `diagnosticsSummary` (<= 1,000 chars) and `bugReport` (the redacted
  `tapswoop-bug-report` JSON, <= 280,000 chars afterwards). `FeedbackService`
  stores `bugReport` on the Firestore `/feedback/{id}` document (optional,
  `{`-prefixed, no further sanitize; `firestore.rules` allows up to 300,000 and
  `firebase-blueprint.json` describes it). Rating-only sends omit the bundle
  fields.

Verified on a Nord 5 (`b4ba93a8`, 2026-12-25): debug build with production app
ID and `google-services.json`; non-fatal and fatal test hooks both reached
`crashlyticsreports-pa.googleapis.com` with HTTP 200; the non-fatal/fatal
sessions queued under `files/.crashlytics.v3/app.tapswoop.android.debug`; a
real account-menu PaperPlaneNote note produced Firestore doc with
`diagnosticsSummary` (82 chars) and `bugReport` (17,701 chars starting
`{"report":"tapswoop-bug-report"`).

## Verifying collection on a device

Debug logging (do not ship with the debug property set permanently; set
`.none.` when done):

```powershell
$env:RECORDLY_DEVICE = '<serial>'
node dev/adb.mjs shell setprop debug.firebase.analytics.app app.tapswoop.android.debug
node dev/adb.mjs shell setprop log.tag.FA VERBOSE
node dev/adb.mjs shell setprop log.tag.FA-SVC VERBOSE
node dev/adb.mjs shell logcat -c
node dev/adb.mjs shell am start -W -n app.tapswoop.android.debug/app.recordly.android.MainActivity
node dev/adb.mjs shell logcat -d -v brief -s FA FA-SVC
```

Look for
`App measurement enabled for app package, google app id: app.tapswoop.android.debug, 1:177955166173:android:dbdca51340945a17a5c834`,
`Logging event: ... name=app_open` and `Network upload successful with code,
uploadAttempted: 204`. DebugView (Firebase console → Analytics → DebugView)
shows events within seconds while the property is set. GA4 standard reports
lag 24–48 h.

Disable debug logging afterwards:

```powershell
node dev/adb.mjs shell setprop debug.firebase.analytics.app .none.
```

Release builds: `tapswoop.firebaseApplicationId` is already the production
app, and the release APK embeds the same `google_app_id` resource.
