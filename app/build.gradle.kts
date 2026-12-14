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
        versionCode = 2
        versionName = "0.1.0-phase1"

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
        buildConfigField(
            "String", "EMBEDDED_API_HASH",
            "\"" + embeddedApiHash.replace("\\", "").replace("\"", "") + "\"",
        )

        // Phase 0 targets the owner's phone (arm64). Other ABIs come later if needed.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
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
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
