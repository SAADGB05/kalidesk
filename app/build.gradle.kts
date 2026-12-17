plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.kalidesk.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kalidesk.app"
        minSdk = 26
        // targetSdk 28 is deliberate: Android 10+ only allows exec() of files
        // in the app's own data directory for apps targeting API <= 28.
        targetSdk = 28
        versionCode = 5
        versionName = "0.1.4"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        // Stable debug key committed on purpose: the APK is distributed
        // outside Google Play as a debug-signed build, so every release must
        // be signed with the same key to install as an update.
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            // Extract native libs to disk so proot/loader can be exec'ed.
            useLegacyPackaging = true
            // Never strip the prebuilt binaries we ship.
            keepDebugSymbols += listOf(
                "**/libproot.so",
                "**/libproot_*.so",
                "**/libkalidesk_core.so"
            )
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
