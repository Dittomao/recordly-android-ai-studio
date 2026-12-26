plugins {
    id("com.android.application")
    id("com.google.gms.google-services")
    id("com.google.firebase.crashlytics")
}

import java.util.Properties

// Public Firebase/Google client config (tapswoop.firebaseApiKey,
// tapswoop.firebaseApplicationId, tapswoop.firebaseProjectId,
// tapswoop.googleWebClientId). These are client identifiers, not secrets;
// the Google OAuth secret stays server-side in the Firebase console.
// Precedence: TAPSWOOP_* env vars (AI Studio secrets) > local.properties >
// committed gradle.properties defaults (same values canonical keeps in its
// ignored android/local.properties, so AI Studio builds are Firebase-
// configured exactly like canonical local builds; the committed root
// debug.keystore keeps the debug SHA-1 matching the Firebase debug app).
// Blank values keep Firebase unconfigured: sign-in and analytics stay inert
// and onboarding falls back to ungated Continue.
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun localProp(name: String): String {
    // Environment variables take precedence (AI Studio / CI have no
    // local.properties); then local.properties; then the committed
    // gradle.properties defaults; then "".
    val envValue = when (name) {
        "tapswoop.firebaseApiKey" -> System.getenv("TAPSWOOP_FIREBASE_API_KEY")
        "tapswoop.firebaseApplicationId" -> System.getenv("TAPSWOOP_FIREBASE_APPLICATION_ID")
        "tapswoop.firebaseApplicationIdDebug" -> System.getenv("TAPSWOOP_FIREBASE_APPLICATION_ID_DEBUG")
        "tapswoop.firebaseProjectId" -> System.getenv("TAPSWOOP_FIREBASE_PROJECT_ID")
        "tapswoop.googleWebClientId" -> System.getenv("TAPSWOOP_GOOGLE_WEB_CLIENT_ID")
        else -> null
    }
    if (!envValue.isNullOrBlank()) return envValue.trim()
    val fromFile = localProps.getProperty(name, "").trim()
    if (fromFile.isNotEmpty()) return fromFile
    return providers.gradleProperty(name).orNull?.trim() ?: ""
}
fun buildConfigString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
// Firebase's AppMeasurement/Analytics (and Crashlytics) read google_app_id,
// google_api_key, project_id and gcm_defaultSenderId from string resources.
// The google-services plugin generates them from app/google-services.json
// (release: app.tapswoop.android; debug: app/src/debug/google-services.json,
// which maps package app.tapswoop.android.debug to the production TapSwoop
// Firebase Android app so both build types report into the TapSwoop stream).
// The google-services plugin owns those resources; the localProp values below
// still feed BuildConfig for manual FirebaseHost initialization.
fun debugFirebaseApplicationId(): String =
    localProp("tapswoop.firebaseApplicationIdDebug").ifBlank { localProp("tapswoop.firebaseApplicationId") }

android {
    namespace = "app.tapswoop.android"
    // compileSdk and targetSdk are both 36 (Android 16): Google Play requires
    // new phone apps to target API 36. Android 16 behavior changes (edge-to-edge
    // enforcement, predictive back by default, large-screen orientation/resize
    // handling, dataSync FGS quotas, 16 KB page sizes) are covered by the
    // release/device checks in docs/ANDROID.md.
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tapswoop.android"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // arm64-v8a only: the bundled whisper.cpp native binding is arm64
        // (and Play requires 64-bit), so other ABIs would ship a broken
        // captions engine. Dropping them also stops duplicate .so packaging.
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField("String", "FIREBASE_API_KEY", buildConfigString(localProp("tapswoop.firebaseApiKey")))
        buildConfigField(
            "String",
            "FIREBASE_APPLICATION_ID",
            buildConfigString(localProp("tapswoop.firebaseApplicationId")),
        )
        buildConfigField(
            "String",
            "FIREBASE_PROJECT_ID",
            buildConfigString(localProp("tapswoop.firebaseProjectId")),
        )
        buildConfigField(
            "String",
            "GOOGLE_WEB_CLIENT_ID",
            buildConfigString(localProp("tapswoop.googleWebClientId")),
        )
    }

    buildFeatures {
        // BuildConfig carries the public Firebase client identifiers above.
        buildConfig = true
        // Kept explicit for the Crashlytics build-id resource generation.
        resValues = true
    }

    // Signing fallback chain (no local.properties required in AI Studio):
    // -PtapswoopDebugKeystore property -> ${rootDir}/debug.keystore if it
    // exists -> AGP default debug signing (no-op when neither is set).
    val customDebugKeystore = providers.gradleProperty("tapswoopDebugKeystore").orNull?.let { file(it) }
        ?: rootDir.resolve("debug.keystore").takeIf { it.exists() }
    if (customDebugKeystore != null) {
        signingConfigs.getByName("debug").apply {
            storeFile = customDebugKeystore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    // Play upload key: local.properties (ignored) or TAPSWOOP_UPLOAD_* env vars.
    // The keystore and passwords are never committed; fresh checkouts still
    // build assembleDebug, and release stays unsigned until configured.
    fun uploadSigningProp(name: String, env: String): String =
        localProps.getProperty(name, "").trim().ifEmpty { System.getenv(env)?.trim() ?: "" }
    val uploadStorePath = uploadSigningProp("tapswoop.uploadStoreFile", "TAPSWOOP_UPLOAD_STORE_FILE")
    val uploadStorePassword = uploadSigningProp("tapswoop.uploadStorePassword", "TAPSWOOP_UPLOAD_STORE_PASSWORD")
    val uploadKeyAlias = uploadSigningProp("tapswoop.uploadKeyAlias", "TAPSWOOP_UPLOAD_KEY_ALIAS")
    val uploadKeyPassword = uploadSigningProp("tapswoop.uploadKeyPassword", "TAPSWOOP_UPLOAD_KEY_PASSWORD")
    if (uploadStorePath.isNotEmpty()) {
        val uploadStore = rootProject.file(uploadStorePath)
        require(uploadStore.isFile) { "tapswoop.uploadStoreFile not found: $uploadStorePath" }
        require(uploadStorePassword.isNotEmpty() && uploadKeyAlias.isNotEmpty() && uploadKeyPassword.isNotEmpty()) {
            "tapswoop.uploadStorePassword, tapswoop.uploadKeyAlias and tapswoop.uploadKeyPassword are required"
        }
        signingConfigs.create("release") {
            storeFile = uploadStore
            storePassword = uploadStorePassword
            keyAlias = uploadKeyAlias
            keyPassword = uploadKeyPassword
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        debug {
            // Keep the debug package separate so it can sit beside the release
            // install, but share the release versionName so Crashlytics/GA4
            // version lists only show 0.1.0 (never "-debug").
            applicationIdSuffix = ".debug"
            // Debug shares the production Firebase Android app by default so
            // analytics lands in the TapSwoop GA4 stream. The matching client
            // lives in app/src/debug/google-services.json; an explicit
            // tapswoop.firebaseApplicationIdDebug override only updates this
            // BuildConfig field (the resource config comes from that JSON).
            buildConfigField(
                "String",
                "FIREBASE_APPLICATION_ID",
                buildConfigString(debugFirebaseApplicationId()),
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    // The renderer ships ~30 MB of JS/WASM; leave it uncompressed so the
    // server can stream it and the installer stays fast.
    androidResources {
        noCompress += listOf("wasm", "mp4", "webm")
    }

    packaging {
        resources {
            // Per-module Kotlin metadata never collides; excluding it is safe.
            excludes += "META-INF/*.kotlin_module"
            // Library LICENSE/NOTICE files must ship (attribution), but many
            // dependencies carry same-named copies that would fail packaging
            // as duplicates. pickFirsts keeps one copy of each instead of
            // stripping every license file from the APK/AAB.
            pickFirsts += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }

    lint {
        // :app:lintDebug is clean (0 errors); warnings stay non-fatal.
        abortOnError = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.media3:media3-transformer:1.9.4")
    // Firebase Auth + Analytics + Crashlytics + Firestore (versions managed by
    // the BOM). Runtime config comes from BuildConfig in FirebaseHost and the
    // google-services generated resources; Crashlytics also gets release
    // deobfuscation mappings uploaded by the Crashlytics Gradle plugin.
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-crashlytics")
    implementation("com.google.firebase:firebase-firestore")
    // Android Credential Manager: the system Google account picker.
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    // Play In-App Review (official Play Core library) for the first local MP4
    // export prompt; the flow is requested natively only on Android.
    implementation("com.google.android.play:review:2.0.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // Prebuilt whisper.cpp Android binding (arm64-v8a, MIT license, no NDK required).
    implementation("dev.ffmpegkit-maintained:whisper-android:1.0.0")
    testImplementation("junit:junit:4.13.2")
}
