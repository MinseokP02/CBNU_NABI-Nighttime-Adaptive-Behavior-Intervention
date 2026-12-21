plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release builds (also the APK on GitHub Releases, see .github/workflows/android-release.yml).
// NABI_BASE_URL empty = no server: the app runs fully on the phone (LocalBackend + on-device LLM).
val releaseBaseUrl: String = System.getenv("NABI_BASE_URL") ?: (findProperty("nabi.baseUrl") as String?) ?: ""
val releaseKeystore: String? = System.getenv("NABI_KEYSTORE_FILE")?.takeIf { it.isNotBlank() && file(it).exists() }

android {
    namespace = "com.cbnu.nabi"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cbnu.nabi"
        minSdk = 26
        targetSdk = 34
        versionCode = System.getenv("NABI_VERSION_CODE")?.toIntOrNull() ?: 2
        versionName = System.getenv("NABI_VERSION_NAME") ?: "0.2.0"
    }
    signingConfigs {
        if (releaseKeystore != null) create("release") {
            storeFile = file(releaseKeystore)
            storePassword = System.getenv("NABI_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("NABI_KEY_ALIAS")
            keyPassword = System.getenv("NABI_KEY_PASSWORD")
        }
    }
    buildTypes {
        debug {
            // Emulator: 10.0.2.2 is the host PC's 127.0.0.1.
            // Real phone over USB: run `adb reverse tcp:8000 tcp:8000` and use http://127.0.0.1:8000
            buildConfigField("String", "DEFAULT_BASE_URL", "\"http://10.0.2.2:8000\"")
        }
        release {
            isMinifyEnabled = false
            // Production must sit behind the TLS reverse proxy (see the root README). HTTPS only.
            buildConfigField("String", "DEFAULT_BASE_URL", "\"$releaseBaseUrl\"")
            // Without a release keystore the APK is signed with the debug key (installable, for demos).
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    buildFeatures { buildConfig = true }
    // AGP 8.5's lint cannot read the Kotlin 2.4 metadata of litertlm-android and floods the log
    // with "incompatible version" errors (the build still succeeds). Run `./gradlew lint` by hand.
    lint { checkReleaseBuilds = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    // Health Connect: sleep sessions (auto-filled diary) and exercise sessions (previous day's habits).
    implementation("androidx.health.connect:connect-client:1.1.0-alpha07")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // 산책 page: OpenStreetMap tiles (no API key needed).
    implementation("org.osmdroid:osmdroid-android:6.1.18")
    // On-device LLM used only when the backend cannot be reached (data/local/LocalLlm.kt).
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
}
