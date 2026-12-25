import java.io.ByteArrayInputStream
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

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
        versionCode = 42
        versionName = "1.0.12"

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

        // Phase 0 targets the owner's phone (arm64). The emulator
        // harness (docs/EMULATOR_TESTS.md) builds x86_64 instead:
        // -PtelevaultAbi=x86_64. That APK has no libtdjni.so and is
        // only for seeded offline UI tests, never for delivery.
        ndk {
            abiFilters += (providers.gradleProperty("televaultAbi").orNull
                ?: "arm64-v8a").split(",").map { it.trim() }
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
            // MobileFaceNet model, fetched + checksum-verified by the
            // downloadFaceModel task below into generated assets.
            assets.directories.add(
                layout.buildDirectory.dir("generated/faceModelAssets")
                    .get().asFile.absolutePath,
            )
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            // The face model is read as bytes; keep it uncompressed
            // so packaging never mangles it.
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    androidResources {
        noCompress += "tflite"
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
    // Phase 5 People: ML Kit face detection, BUNDLED model (inference
    // on-device, photos never uploaded for detection; ML Kit itself
    // sends usage metrics to Google, disclosed in the app) and the
    // TensorFlow Lite runtime for the MobileFaceNet embedding model
    // fetched by downloadFaceModel below.
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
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

    // Emulator screen-walk harness (docs/EMULATOR_TESTS.md): seeded
    // offline data, no Telegram login, screenshot + hierarchy per
    // screen on a GitHub Actions KVM emulator.
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.11.4")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.11.4")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}


// ---- Phase 5 face embedding model -------------------------------------
// Qualcomm AI Hub MobileFaceNet (Apache-2.0), 112x112 -> 128-d. The
// binary model cannot ride the text-only snapshot push, so the build
// downloads it from a pinned URL and verifies pinned SHA-256 hashes
// (zip AND extracted .tflite); any mismatch fails the build instead of
// silently shipping a different model. InsightFace/MS1M-based models
// were rejected: their weights are non-commercial research only.
val faceModelUrl =
    "https://qaihub-public-assets.s3.us-west-2.amazonaws.com/" +
        "qai-hub-models/models/mobile_facenet/releases/v0.63.0/" +
        "mobile_facenet-tflite-float.zip"
val faceModelZipSha256 =
    "b64536dba688a21c8dcfd1f419ef3fa5bc6f449e01d34bd4336e5109c5e88a46"
val faceModelTfliteSha256 =
    "4a5cfa4491ca0b02d4ea1552b808568b1569921d999b36c82b79def393d116ea"

fun faceModelSha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }

val faceModelTarget = layout.buildDirectory
    .file("generated/faceModelAssets/mobile_facenet.tflite").get().asFile

val downloadFaceModel = tasks.register("downloadFaceModel") {
    description = "Downloads + verifies the MobileFaceNet TFLite model."
    outputs.file(faceModelTarget)
    // A present, hash-verified model is up to date: no re-download
    // (and no network needed) on repeat builds.
    outputs.upToDateWhen {
        faceModelTarget.exists() &&
            faceModelSha256(faceModelTarget.readBytes()) ==
            faceModelTfliteSha256
    }
    // onlyIf is evaluated before Gradle cleans stale outputs, so a
    // verified model on disk is never deleted and re-downloaded.
    onlyIf {
        !(faceModelTarget.exists() &&
            faceModelSha256(faceModelTarget.readBytes()) ==
            faceModelTfliteSha256)
    }
    doLast {
        fun sha256(bytes: ByteArray): String = faceModelSha256(bytes)
        val target = faceModelTarget
        if (target.exists() &&
            sha256(target.readBytes()) == faceModelTfliteSha256
        ) {
            logger.lifecycle("Face model already present and verified.")
            return@doLast
        }
        logger.lifecycle("Downloading MobileFaceNet model from $faceModelUrl")
        val zipStreamIn = URI(faceModelUrl).toURL().openStream()
        val zipBytes = try {
            zipStreamIn.readBytes()
        } finally {
            zipStreamIn.close()
        }
        val zipHash = sha256(zipBytes)
        if (zipHash != faceModelZipSha256) {
            throw GradleException(
                "Face model zip SHA-256 mismatch: got $zipHash, " +
                    "expected $faceModelZipSha256. Refusing to build " +
                    "with an unverified model.",
            )
        }
        var tfliteBytes: ByteArray? = null
        val zipStream = ZipInputStream(
            ByteArrayInputStream(zipBytes),
        )
        try {
            var entry: ZipEntry? = zipStream.nextEntry
            while (entry != null) {
                if (entry.name.endsWith("mobile_facenet.tflite")) {
                    tfliteBytes = zipStream.readBytes()
                }
                entry = zipStream.nextEntry
            }
        } finally {
            zipStream.close()
        }
        val model = tfliteBytes ?: throw GradleException(
            "mobile_facenet.tflite not found inside the model zip.",
        )
        val modelHash = sha256(model)
        if (modelHash != faceModelTfliteSha256) {
            throw GradleException(
                "Face model .tflite SHA-256 mismatch: got $modelHash, " +
                    "expected $faceModelTfliteSha256.",
            )
        }
        target.parentFile.mkdirs()
        target.writeBytes(model)
        logger.lifecycle(
            "Face model verified (${model.size} bytes) -> $target",
        )
    }
}

tasks.named("preBuild") { dependsOn(downloadFaceModel) }
