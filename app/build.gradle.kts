plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "app.televault"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.televault"
        minSdk = 26
        targetSdk = 36
        versionCode = 17
        versionName = "0.4.6-phase4"

        // Public builds embed NO Telegram API credentials: every user
        // enters their own api_id/api_hash in the setup wizard. The env
        // override exists only for an optional private friends-only build.
        // Never hard-code real values here: this repo is public, and a
        // hash inside a public APK can be extracted and abused.
        val embeddedApiId = (System.getenv("TELEVAULT_API_ID")
            ?: providers.gradleProperty("televaultApiId").orNull ?: "0").toIntOrNull() ?: 0
        val embeddedApiHash = System.getenv("TELEVAULT_API_HASH")
            ?: providers.gradleProperty("televaultApiHash").orNull ?: ""
        buildConfigField("int", "EMBEDDED_API_ID", embeddedApiId.toString())
        // Split-upload threshold (bytes). Default is the safe production
        // value; a developer can build a test APK with a small threshold
        // (-PtelevaultSplitThresholdBytes=10485760) to exercise the split
        // path with small files. CI/public builds never set the property,
        // so the override cannot slip into a public build.
        val splitThreshold = (providers.gradleProperty("televaultSplitThresholdBytes")
            .orNull?.toLongOrNull() ?: 1_900_000_000L)
            .takeIf { it >= 1_048_576L } ?: 1_900_000_000L
        buildConfigField("long", "SPLIT_THRESHOLD_BYTES", splitThreshold.toString() + "L")
        buildConfigField(
            "String", "EMBEDDED_API_HASH",
            "\"" + embeddedApiHash.replace("\\", "").replace("\"", "") + "\"",
        )

        // Phase 0 targets the owner's phone (arm64). Other ABIs come later if needed.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Stable debug signing: CI provides a fixed keystore via env vars
    // (from GitHub Secrets) so every build has the SAME signature and
    // updates install over the previous version. Without the env vars
    // (local builds, forks, secret not set yet) Gradle's default debug
    // key is used, so the build never breaks. The keystore/password
    // must never be committed to this public repo.
    signingConfigs {
        val ksPath = System.getenv("TELEVAULT_KEYSTORE_PATH")
        val ksPassword = System.getenv("TELEVAULT_KEYSTORE_PASSWORD")
        if (!ksPath.isNullOrBlank() && !ksPassword.isNullOrBlank() && file(ksPath).exists()) {
            create("stableDebug") {
                storeFile = file(ksPath)
                storePassword = ksPassword
                keyAlias = System.getenv("TELEVAULT_KEYSTORE_ALIAS") ?: "televault-debug"
                keyPassword = ksPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfigs.findByName("stableDebug")?.let { signingConfig = it }
        }
        release {
            // Release signing/minify is a Phase 6 decision; keep the build working meanwhile.
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            // libtdjni.so is generated from the pinned tdlib/td commit by CI
            // (scripts/prepare-tdlib.sh) into tdlib-out/. Not committed to git.
            jniLibs.directories.add("../tdlib-out/libs")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    // TDLib Java API compiled from generated TdApi.java + Client.java by
    // scripts/prepare-tdlib.sh (pinned tdlib/td commit, see README).
    implementation(files("../tdlib-out/tdlib.jar"))
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui:1.11.4")
    implementation("androidx.compose.foundation:foundation:1.11.4")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // Streaming video playback over TDLib partial download.
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    // Phase 4 Vault fingerprint unlock (biometric-bound Keystore key).
    implementation("androidx.biometric:biometric:1.1.0")
    // Version FLOOR, not a feature: biometric:1.1.0 drags in
    // fragment 1.2.5, whose FragmentActivity rejects any
    // requestCode above the low 16 bits. The ActivityResultRegistry
    // deliberately mints codes above 65535, so EVERY
    // rememberLauncherForActivityResult launch (document picker,
    // media/camera/notification permission, folder tree) threw
    // "Can only use lower 16 bits for requestCode" on the phone
    // (0.4.3 diagnostics) and the picker silently never opened.
    // Pin a current fragment explicitly; do not remove.
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    ksp("androidx.room:room-compiler:2.8.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
