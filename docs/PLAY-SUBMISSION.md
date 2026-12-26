# TapSwoop — Google Play submission pack (updated 2026-12-26)

Status: **pre-submission fix pass in progress; not yet submitted.** No Play
Console changes can be made until the registration fee is paid. This file
collects the answers, URLs, links, declarations, and remaining actions so the
upload can be done quickly.

Brand-removal pass (2026-12-26): Recordly branding was removed from the app UI,
packaged renderer assets, Kotlin namespace (`app.tapswoop.android`), bridge,
project/preference names, scripts and docs. Upstream Recordly attribution
remains only in the AGPL notices (`LICENSE.md`,
`THIRD_PARTY_NOTICES.txt`/hosted legal pages) as required by the licence.
Existing installs migrate old preferences, projects and recordings through
`LegacyStoreMigration.kt` and the bridge storage migration; legacy
`recordly*` identifiers remain only in those migration paths. The GitHub
repositories are now `Dittomao/tapswoop-android` and
`Dittomao/tapswoop-android-ai-studio` (old URLs redirect), and the in-app /
`hosting/` source links were updated to the new repository. `hosting/` edits were redeployed to Firebase Hosting on 2026-12-26 (all 7
routes verified HTTP 200).

2026-12-26 pre-Play fix pass shipped and deployed: legal/support pages in
`hosting/` refreshed and **deployed to Firebase Hosting** (developer identity
Shreyas Neerubhavi (TapSwoop), support email
`neerubhavidittomao@gmail.com`, new `/licenses` live at HTTP 200, AGPL
modified-source link in Terms, Crashlytics/Analytics/install-attribution
disclosures in Privacy); third-party notices added
(`tapswoop-upstream/THIRD_PARTY_NOTICES.md`,
`app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt`); unreferenced renderer
assets removed (see "Asset cleanup" below); release APK/AAB rebuilt and the
release APK installed on the Nord 5. The manifest removes `AD_ID` and the
AdServices permissions (privacy page now states no advertising ID is read).
All 2026-12-25 hashes are superseded by the hashes below.

Follow-up polish (2026-12-26): the Tap focus prominent-disclosure dialog was
rebuilt as a custom Cut Room-themed card (light/dark palettes, readable body
with bullets, capped scroll area, pinned buttons, 200% font-scale safe;
verified on the Nord 5 in dark, light and 200% scale). Account deletion now
keeps already-submitted feedback documents in `/feedback` for product
improvement; guest feedback without sign-in was verified live (anonymous auth
+ Firestore save). Terms now state TapSwoop's Android code is proprietary while
the bundled TapSwoop-derived renderer remains AGPL-3.0 with its corresponding
source link; hosting was redeployed and all 7 routes re-verified HTTP 200.

## Public legal & support pages

Hosted on Firebase Hosting (`tapswoop-android.web.app`), deployed 2026-12-26
with all routes verified HTTP 200 (including `/licenses`). Re-run the live
check after any later hosting edit.

- Home: https://tapswoop-android.web.app
- Privacy Policy: https://tapswoop-android.web.app/privacy
- Terms of Use: https://tapswoop-android.web.app/terms
- Data deletion / account deletion: https://tapswoop-android.web.app/delete-account
- Billing & refunds: https://tapswoop-android.web.app/billing
- Contact: https://tapswoop-android.web.app/contact
- Licenses (third-party notices): https://tapswoop-android.web.app/licenses
  (deployed 2026-12-26, HTTP 200)
- Support/developer email: `neerubhavidittomao@gmail.com` (Shreyas Neerubhavi
  (TapSwoop)). This is the same address the app itself uses for support/
  feedback (NativeBridge mailto/ExternalUrlPolicy and the feedback dialogs),
  so the hosted pages match what the app actually opens.

Source files live in `hosting/` (`cleanUrls: true` in `firebase.json` serves
`licenses.html` at `/licenses`); deploy with
`firebase deploy --only hosting --project tapswoop-android`. The in-app
`LegalLinks` component (onboarding account page, sign-in dialog) points at
`https://tapswoop-android.web.app`; verified on the signed release on the
Nord 5 on 2026-12-25 (opens Privacy Policy in Chrome).

## Firebase project cleanup (2026-12-25)

- The Firebase project `tapswoop-android` now lists **one Android app only**:
  **TapSwoop** (`app.tapswoop.android`, `1:177955166173:android:dbdca51340945a17a5c834`).
  The old separate `TapSwoop Debug` app registration was permanently removed.
- GA4 property `p571533257` has **one data stream only**: **TapSwoop**
  (`16620217931`). The old `TapSwoop Debug` stream was deleted.
- Crashlytics shows only **TapSwoop**; the two intentional test issues (fatal
  and non-fatal test crashes) were closed so the Open list is empty (closed
  entries stay under Closed/muted until retention clears them).
- Debug builds now report version `0.1.0` (no `-debug` suffix) and remain
  tagged with Analytics user property `build_type=debug`; release is
  `build_type=release`.
- Authentication has 0 test users, Firestore collections are empty, Storage
  is unused, and Hosting serves only the legal/support pages. The phone debug
  copy was backed up to `~/Documents/TapSwoop-debug-backup-20261225/` and
  uninstalled; only the signed release app remains installed.

## Release artifact to upload

- **2026-12-26 final artifacts (brand removal + wallpapers + camera/UX fixes + smaller HUD counter):**
  - Upload target: `app/build/outputs/bundle/release/app-release.aab`
    (`23,186,552` bytes, SHA-256
    `FBBDF6030742A704EEC9D85BFEE5844140061B17B3A3AB57F7D2D620235267EB`)
  - Local test APK: `app/build/outputs/apk/release/app-release.apk`
    (`26,826,388` bytes, SHA-256
    `187C85D70CCCBDED328E6F9495E1E70C12A1034AB7968240C46FA91561A5ED15`)
  - Built with `.\gradlew.bat :app:assembleDebug :app:assembleRelease :app:bundleRelease`
    (`BUILD SUCCESSFUL`); release APK verified signed with the upload
    certificate (CN=TapSwoop; apksigner SHA-256
    `b84128898e8c6dac74b73b2066bee0b8642467a86708244b4eb8e69e6361c913`).
    Removing the 43 old wallpapers cut the APK from ~70 MB to ~26.8 MB and
    the AAB from ~65 MB to ~23.2 MB. Packaged renderer UI verifiers passed
    (Cut Room, onboarding, recorder); 56/56 wallpaper-by-aspect-ratio export
    checks filled the frame cleanly.
  - Device: debug APK verified on the API 37 emulator earlier in the brand
    pass. The signed release APK installed successfully over the previous
    release on the Nord 5 (`b4ba93a8`); the phone screen was locked at the
    check, so unlock and re-open the app for a visual smoke test. Merged
    release manifest re-checked: `targetSdkVersion=36`, AD_ID/AdServices
    removed, `dataExtractionRules` present, `READ_GSERVICES` and
    `BIND_GET_INSTALL_REFERRER_SERVICE` retained; AAB/APK package the updated
    renderer assets.
- Signed with the TapSwoop upload key:
  - SHA-1 `92:70:D0:EA:BB:7F:F4:C6:E4:70:50:0D:F9:A9:EF:F4:0A:F2:6F:97`
  - SHA-256 `B8:41:28:89:8E:8C:6D:AC:74:B7:3B:20:66:BE:E0:B8:64:24:67:A8:67:08:24:4B:4E:B8:E6:9E:63:61:C9:13`
  - Backup: `~/Documents/TapSwoop-upload-key-backup/` and
    `~/OneDrive/Documents/TapSwoop-upload-key-backup/` (keystore +
    `README.txt` with passwords). Repo copy: `.build-signing/tapswoop-upload.keystore`;
    credentials in ignored `local.properties`.
- Package: `app.tapswoop.android`, version `0.1.0` (`versionCode 1`),
  minSdk 29, target/compileSdk 36 (Android 16), native `arm64-v8a`
  (16 KB page-size aligned).
- Build: `.\gradlew.bat :app:bundleRelease` (requires upload key properties in
  `local.properties` or `TAPSWOOP_UPLOAD_*` env vars).

### After the first upload: add Play App Signing SHA-1 to Firebase

Play re-signs installs with its **Play App Signing key**. Copy that key's
certificate fingerprints from Play Console → Test and release → Setup → App
integrity → App signing key certificate, then add them to the production
Firebase Android app and refresh the config:

```powershell
firebase apps:android:sha:create 1:177955166173:android:dbdca51340945a17a5c834 <PLAY_SHA1> --project tapswoop-android
firebase apps:android:sha:create 1:177955166173:android:dbdca51340945a17a5c834 <PLAY_SHA256> --project tapswoop-android
firebase apps:sdkconfig ANDROID 1:177955166173:android:dbdca51340945a17a5c834 --out "$env:TEMP\google-services-new.json"
```

Replace the production client in `app/google-services.json` and
`app/src/debug/google-services.json` (keep the debug package name in the debug
file) and rebuild. Without this, Google Sign-In can fail in Play-installed
builds even though the local signed release works.

## Google Play Console forms

### Store listing

Use `docs/PLAY-LISTING.md` (title, short description, opening copy, 512×512
icon at `docs/branding/play-store-icon-512.png`). **Still to create:**
1024×500 feature graphic and 2–8 phone screenshots (use real screens from the
release build; avoid claiming status-bar/notification-shade capture). Do not
claim system-audio recording or trademark clearance.

### App access

- All core features work without an account: onboarding has **Continue without
  signing in** and **Finish setup later**.
- Optional Google sign-in unlocks the account gate but is not required.
- Reviewer instructions: launch → tap **Get started** → **Skip** the
  acquisition question → **Continue** → **Continue** → **Continue without
  signing in** → **Finish setup later**. Tap **New recording**, allow the
  Android screen-sharing prompt, and stop from the notification/HUD to reach
  the editor; **Export** saves an MP4 to `Movies/TapSwoop`.
- No username/password/test account is needed.

### Ads

No ads. Declare **No, my app does not contain ads**. The 2026-12-26 build
removes `AD_ID`/`ACCESS_ADSERVICES_*` from the merged manifest, so no
advertising ID is read; Google Play Install Referrer attribution may still be
present (see Data safety).

### Content rating

Complete the questionnaire honestly: utility/video editor; no violence, sex,
profanity, drugs, gambling, or online user-to-user sharing. Likely Everyone /
PEGI 3. App opens external legal/support links in the browser and can export
files locally.

### Target audience

Select **13+** (not designed for children). The home page / policy say not
directed to children under 13. Not a Families app.

### Data safety (proposed answers)

Confirm Play's exact wording in the form; the descriptions below match the app
and Privacy Policy.

**Be open and complete:** declare every category below rather than claiming
"no data collected." Play's form only offers its own purpose labels, so select
**Analytics** and **App functionality** (plus **Account management** for the
optional Google sign-in). Our Privacy Policy explains the reason for each
category in plain language: the data keeps TapSwoop working, helps us find and
fix failures, and shows us which parts of the recording/editing experience to
improve — the same broad purposes most apps use. No ads, no selling, and
recordings never leave the phone.

- **Data encryption:** all data transmitted to Firebase uses HTTPS; mark **Yes,
  encrypted in transit**. Provide deletion request URL:
  `https://tapswoop-android.web.app/delete-account`.
- **Permissions actually requested (app manifest + merged SDK manifest,
  checked 2026-12-26):** `INTERNET`, `RECORD_AUDIO` (optional mic),
  `CAMERA` (optional front-camera bubble/track), `POST_NOTIFICATIONS`,
  `FOREGROUND_SERVICE` + `MEDIA_PROJECTION`/`MICROPHONE`/`CAMERA`/`DATA_SYNC`
  types, `SYSTEM_ALERT_WINDOW` (floating recorder/HUD/camera bubble),
  `WAKE_LOCK`, `REORDER_TASKS`, `VIBRATE`, `ACCESS_NETWORK_STATE`, plus the
  SDK-merged `READ_GSERVICES` and `BIND_GET_INSTALL_REFERRER_SERVICE`
  (final release manifest checked 2026-12-26; `AD_ID`/AdServices removed).
  No `READ_MEDIA_*`/`MANAGE_EXTERNAL_STORAGE` runtime permission
  is needed for local project media; accessibility is the separate
  declaration below.
- **Data collected:**
  - *Personal info → Email address, Name, User IDs*: optional Google Sign-In
    only; purpose **App functionality / Account management**; mark **Optional**
    (users can skip sign-in); not shared; not used for ads.
  - *Location → Approximate location*: derived from IP by Google Analytics;
    purpose **Analytics**; not shared; not used for ads.
  - *App activity → App interactions*: onboarding, recording/export/funnel
    events (including `app_open`, `app_crash`, and the `first_export_rating`
    user property), feature use; purpose **Analytics**; not shared; encrypted.
  - *App activity → Other user-generated content*: feedback note, rating, and
    attached bug-report diagnostics; purpose **App functionality** and
    **Analytics** (sanitized per-surface rating/note excerpt); **Optional**
    (only when the user submits feedback); not shared.
  - *App info and performance → Crash logs*: Crashlytics fatal/ANR/non-fatal
    reports and stack traces; purpose **Analytics / App functionality**; not
    shared.
  - *App info and performance → Diagnostics*: breadcrumbs, custom keys,
    installation ID, app/device/capture state, and the feedback diagnostics
    bundle; purpose **App functionality / Analytics**; optional for feedback
    bundle; not shared.
  - *Device or other IDs → Device or other IDs*: Firebase app-instance ID,
    installation ID, anonymous UID, and Google Play Install Referrer
    attribution (SDK-merged `BIND_GET_INSTALL_REFERRER_SERVICE`; the final
    2026-12-26 release manifest removes `AD_ID` and the AdServices
    permissions, so no advertising ID is read). Purpose **Analytics** and
    **App functionality**; not shared with advertisers; not used for ads.
- **Data not collected:** financial info, health/fitness, messages, photos or
  videos (recordings stay on-device and are not uploaded), audio files
  (microphone audio is written to the local recording only), contacts,
  calendar, web browsing history, installed apps list (the app queries
  launchers/home apps locally for tap attribution; no list is uploaded).
- **Data shared with third parties:** Google Firebase/Google Play services act
  as our processors (Auth, Analytics/GA4, Crashlytics, Firestore, Play In-App
  Review); we do not sell data or share with advertisers. If Play's form treats
  the Firebase processors as "shared", mark the same categories as shared with
  Google for the purposes above (no advertising/marketing).
- **Data deletion:** **in-app path implemented** — Settings → Account → Delete
  account deletes the signed-in Firebase Authentication user (Google or guest
  anonymous); feedback documents already sent stay in `/feedback` in Cloud
  Firestore for product improvement (no longer linked to a live sign-in
  account). Local projects/recordings stay on the device and are deleted
  separately. The hosted deletion URL and support email remain for
  signed-out/email requests and for removing specific feedback records. Google
  may require a fresh sign-in; the app re-authenticates through the system
  Google picker and deletes on the same account. Guest feedback without an
  account works through on-demand Firebase anonymous auth; Firestore rules
  still require a signed-in UID matching `userId`.

### Foreground service declaration (App content → Foreground service permissions)

- **Media projection (`mediaProjection`)**: user-initiated screen recording.
  The system consent dialog appears for every take; capture starts only after
  consent, shows an ongoing notification/HUD, and stops when the user stops it
  or the system revokes sharing. Nothing is captured while idle.
- **Microphone (`microphone`)**: optional voice narration recorded alongside
  screen capture while the recording foreground service runs; user can turn
  the mic switch off and Android asks for RECORD_AUDIO.
- **Camera (`camera`)**: optional front-camera bubble/track during a recording.
  Camera permission is requested only when the user turns the camera option on;
  recording stops with the take.
- **Data sync (`dataSync`)**: short-lived foreground keep-alive while a local
  MP4 export renders/encodes in the WebView, so backgrounding the app does not
  kill the export; stops when export finishes or is cancelled.

### Accessibility API declaration

- **Does the app use AccessibilityService?** Yes, `TapSwoop tap tracking`
  (`TelemetryAccessibilityService`) is an observe-only service. It reads
  accessibility click/window events and on-screen view bounds to find where the
  user tapped while recording **other apps**, so automatic zooms can follow
  taps. It does not perform actions, consume input, read screen pixels, or
  send tap coordinates anywhere.
- **Core functionality:** optional Tap focus / automatic zoom. User enables it
  in Android Settings → Accessibility; **Finish setup later** lets them defer.
- **Disclosure/consent:** onboarding page “Set up your first take” explains
  Tap focus: “Required for automatic zooms. Reads tap locations, never screen
  content.” The privacy policy has a dedicated Tap focus section and the
  Android service description says tap positions never leave the device.
  Also disclose in the Play listing description (include the sentence from
  that policy).
- **Why this fits Play's Accessibility API policy:** Tap focus is a
  user-facing core recording feature (automatic zooms toward what you tapped),
  not a hidden automation/background use. It is optional and deferrable,
  enabled only from Android Settings → Accessibility with the disclosure above,
  observe-only (no performing actions, no consuming touches, no screen
  pixels), and tap coordinates stay on-device. The service label and
  description in Android Settings repeat the single purpose.
- **Suggested declaration paste-in (adapt to the form's exact fields):**
  "TapSwoop's optional 'Tap focus' feature makes automatic zooms follow where
  the user tapped while recording other apps. The `TelemetryAccessibilityService`
  is observe-only: it reads click/selected events and the clicked view's
  on-screen bounds, never screen pixels or text, never performs clicks/gestures,
  and does not send tap coordinates off the device. Users see a disclosure in
  onboarding ('Reads tap locations, never screen content'), enable it in
  Android Settings → Accessibility, can skip setup, and can turn it off at any
  time."
- **Required demo video (unlisted, 60–90 s; record on the signed release build):**
  1. Show the onboarding Tap focus disclosure page; point out "Reads tap
     locations, never screen content"; tap **Turn on tap focus**.
  2. Show Android Settings → Accessibility → TapSwoop tap tracking; toggle it
     on and briefly show the service description ("Tap positions never leave
     this device").
  3. Start a short screen recording, tap two different controls so the exported
     preview visibly auto-zooms toward each tap, then stop.
  4. Show Settings → Account or Android Accessibility screen with Tap focus
     turned off. Upload to YouTube (unlisted), keep the link in the
     declaration, and use clear captions in English.
- **Privacy policy URL:** https://tapswoop-android.web.app/privacy
- **Listing disclosure sentence (add to the full description):** "Tap focus is
  optional and uses Android's accessibility service only to detect where you
  tap so TapSwoop can auto-zoom toward that point; tap positions never leave
  your device."

### Account/data deletion

- **In-app path:** Settings → Account → Delete account (confirmation →
  Delete permanently; re-authenticates via the Google picker when Firebase
  requires a recent login). Deletes the Firebase Authentication user (Google or
  guest anonymous) and that user's own Firestore feedback/diagnostics documents
  via owner-scoped rules. Local projects/recordings are untouched. The hosted
  page and `/delete-account` URL remain the web requirement/fallback.
- URL: https://tapswoop-android.web.app/delete-account
- Support email: neerubhavidittomao@gmail.com (Shreyas Neerubhavi (TapSwoop);
  same address the app opens for support/feedback — see "Public legal &
  support pages")

## Asset cleanup (2026-12-26, local)

Reference-audited the packaged renderer assets against built JS/CSS, both
`index.html` files, `tapswoop-upstream/src`, `electron/`, Kotlin, and build
configs. Deleted from BOTH `app/src/main/assets/renderer/` and
`tapswoop-upstream/public/` (8 files, 3,699,029 bytes ≈ 3.53 MiB saved in the
renderer asset tree, 80,240,901 → 76,541,872 bytes):

- `auth/login-side.png` (1,874,358) and `auth/login-banner.png` (1,048,959) —
  zero references anywhere.
- `app-icons/tapswoop-1024.png`, `tapswoopmac-1024.png`,
  `tapswoop-solid-blue-1024.png` (772,868 total) — zero references; Electron
  resolves icon sizes dynamically as 32/128/512 only, renderer uses
  `tapswoop-32.png`, `tapswoopmac-128/512.png`, `tapswoop-mark.svg`; desktop
  packaging icons come from `icons/icons/…`, not `public/app-icons/`.
- `auth/README.md`, `social/SOURCES.txt` — no runtime references; their
  logo-provenance content is consolidated into the licenses notices
  (hosted `/licenses`, `THIRD_PARTY_NOTICES.md`, offline app copy).
- `vite.svg` — zero references (both `index.html` files use
  `/app-icons/tapswoop-32.png` as favicon).

**Kept (verified referenced):** `auth/tapswoop-demo.mp4/.jpg` (onboarding demo
+ pricing cover), `auth/microsoft-logo.svg` (Microsoft provider row) and
`auth/google-logo.png`, `auth/tapswoop-banner-*.png`, `payments/*` (pricing
payment marks), `social/*` logos (testimonials), `announcements/placeholder-*`
(disabled announcement/sidebar configs reference them), curated wallpapers,
onboarding compare media, `rec-button.png` (Electron tray). **Not touched:**
large referenced assets (wallpapers, demo video 7.4 MB, `first-boot.m4a`
2.9 MB) — re-encoding is not lossless, so they are reported in the handoff
**Wallpaper replacement (2026-12-26):** all 43 old bundled wallpapers,
including the macOS/Windows-branded and non-curated Apple/Microsoft names,
were removed from both the packaged renderer and upstream
`public/wallpapers`. The picker now ships only eight curated abstract
wallpapers (`aurora-mesh.png`, `lavender-waves.png`, `ember-grain.jpg`,
`iris-grain.jpg`, `violet-haze.jpg`, `midnight-gradient.jpg`,
`emerald-nebula.jpg`, `blue-glass.jpg`); `/wallpapers/midnight-gradient.jpg`
is the default and Touch-frame wallpaper. See `docs/WALLPAPERS.md` for
provenance/licence notes. Cover rendering was export-verified for all 8
wallpapers at 7 aspect ratios (56/56 exports, no bars).

## Remaining before pressing Submit

0. **Deploy hosting and verify live:** `firebase deploy --only hosting
   --project tapswoop-android`, then open every URL above (including the new
   `/licenses`) and confirm the support email
   (`neerubhavidittomao@gmail.com`) and developer identity render.
1. Pay the one-time Play Console registration fee; create the app.
2. Upload the AAB to internal testing; add Play App Signing SHA-1/SHA-256 to
   Firebase and refresh `google-services.json`; re-test Google sign-in from a
   Play-installed build. Before that upload: rebuild the final AAB after all
   lanes land, record its SHA-256 in "Release artifact" above (placeholder
   until then), re-check the **final merged manifest** against Data safety
   (AD_ID/AdServices/Install-Referrer), and re-run the signed-release smoke
   test on the new artifact.
3. Record the Accessibility declaration demo video; create feature graphic and
   phone screenshots.
4. In-app Delete account: **implemented and verified 2026-12-25** on Nord 5 —
   debug guest deletion removed the anonymous Auth user + its 2 Firestore
   feedback docs; debug Google deletion forced a fresh-login Google picker
   (recent-login requirement), then deleted the Auth user + its 4 Firestore
   feedback docs; signed release deletion under Settings → Account removed the
   test Auth user + empty feedback. Local debug project/recording stayed
   intact. Firestore rules deployed with owner-only read/delete; test feedback
   docs and test Auth accounts were cleaned up by these runs. Google sign-in
   works again after deletion (new Firebase user created).
5. Final signed-release smoke test: **done on Nord 5 (2026-12-25)** — Google
   sign-in (`neerubhavishreyas@gmail.com`), feedback note with `bugReport`
   (release Firestore doc: bugReport 3,110 chars, diagnosticsSummary 81 chars;
   doc deleted), screen+mic recording with notification Stop, editor handoff,
   export 872×1920 H.264 High 60/1 CFR, 3,080 frames / 51.33 s + AAC audio
   (saved `Movies/TapSwoop`), first-export popup shown, Privacy Policy link,
   and Crashlytics release fatal/non-fatal uploads HTTP 200. Camera recording
   on release build itself was not re-run (camera track + pause/resume pass on
   debug/targetSdk 36; same native code) — optionally repeat on a device
   before Play submission.
6. Review the forced Vite DEV flag decision (currently kept intentionally; see
   AGENTS.md blockers). The onboarding setup copy now says “Recording needs the
   microphone and screen sharing. Tap focus adds automatic zooms. No account is
   required.” and was verified on the signed release.
7. If this is a new personal developer account, check Play Console for the
   closed-testing requirement (currently 12 testers for 14 days) before
   production access.
