plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Optional native runtime (libc2a_native.so, app/src/main/cpp): off by default so the standard APK build cannot be affected. Enable with -Pc2a.native=true
// (needs the SDK packages cmake;3.22.1 and an NDK; pass -Pc2a.ndk=<version> to pin one). See docs/NATIVE_BACKEND.md.
val c2aNative = providers.gradleProperty("c2a.native").orNull == "true"

android {
    namespace = "dev.console2android.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.console2android"
        minSdk = 26
        targetSdk = 35
        versionCode = 21
        versionName = "0.21.0-quota"
        // Primary target ABI. The APK has no .so yet: generated ARM64 code is only run in a JVM simulator (docs/NATIVE_BACKEND.md); the filter becomes meaningful with the first .so.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true }

    if (c2aNative) {
        providers.gradleProperty("c2a.ndk").orNull?.let { ndkVersion = it }
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
}
