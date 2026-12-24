plugins {
    id("com.android.application")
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

android {
    namespace = "app.recordly.android"
    // compileSdk 36 is build-time only (AI Studio images ship platform 36);
    // targetSdk stays at canonical's 35 so Android 16 target-gated behavior
    // changes (orientation-lock ignored on large screens, mandatory 16 KB
    // page size, dataSync FGS quotas) do not diverge from canonical builds.
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tapswoop.android"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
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
    }

    // Signing fallback chain (no local.properties required in AI Studio):
    // -PrecordlyDebugKeystore property -> ${rootDir}/debug.keystore if it
    // exists -> AGP default debug signing (no-op when neither is set).
    val customDebugKeystore = providers.gradleProperty("recordlyDebugKeystore").orNull?.let { file(it) }
        ?: rootDir.resolve("debug.keystore").takeIf { it.exists() }
    if (customDebugKeystore != null) {
        signingConfigs.getByName("debug").apply {
            storeFile = customDebugKeystore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // The debug package is a separate Firebase Android app; prefer its
            // application id when one is configured (tapswoop.firebaseApplicationIdDebug).
            buildConfigField(
                "String",
                "FIREBASE_APPLICATION_ID",
                buildConfigString(
                    localProp("tapswoop.firebaseApplicationIdDebug")
                        .ifBlank { localProp("tapswoop.firebaseApplicationId") },
                ),
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
        )
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.media3:media3-transformer:1.9.4")
    // Firebase Auth + Analytics (versions managed by the BOM). Initialized
    // manually from BuildConfig in FirebaseHost; no google-services plugin.
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-analytics")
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
