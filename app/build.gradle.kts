plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// On GitHub Actions the run number is the versionCode, so every build installs over the
// previous one instead of needing an uninstall first.
val ciRun = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull
val appVersionCode = (providers.gradleProperty("versionCode").orNull ?: ciRun ?: "1").toInt()

android {
    namespace = "com.hamoudi.livephoto"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hamoudi.livephoto"
        minSdk = 29
        targetSdk = 36
        versionCode = appVersionCode
        versionName = "1.2.$appVersionCode"
    }

    // One fixed key for every build, otherwise Android refuses to update over the old APK.
    signingConfigs {
        create("stable") {
            storeFile = rootProject.file("keystore/livephoto.keystore")
            storePassword = "livephoto2026"
            keyAlias = "livephoto"
            keyPassword = "livephoto2026"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
}

dependencies {
    val camerax = "1.5.2"

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")

    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
}
