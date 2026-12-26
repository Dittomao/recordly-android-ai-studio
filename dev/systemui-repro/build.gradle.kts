plugins {
    id("com.android.application") version "9.1.1"
}

android {
    namespace = "app.tapswoop.systemuirepro"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tapswoop.systemuirepro"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    providers.gradleProperty("probeDebugKeystore").orNull?.let { path ->
        signingConfigs.getByName("debug").storeFile = file(path)
    }
}
