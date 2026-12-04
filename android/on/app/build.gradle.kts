plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace "com.on.mobile"
    compileSdk 34
    defaultConfig {
        applicationId "com.on.mobile"
        minSdk 29
        targetSdk 34
        versionCode 1
        versionName "1.0.0"
        // Enable legacyMultidex support for the ON protocol native libs
        multiDexEnabled true
    }
    buildFeatures {
        viewBinding false
    }
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_17
        targetCompatibility JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    // Add Ompt dependencies if needed
}

dependencies {
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
    implementation("androidx.compose:compose-bom:2024.01.00")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // ON native library (placeholder - would contain libonopus.so)
    nativeLibrary("libonopus.so") {
        abiFilters "arm64-v8a", "armeabi-v7a", "x86_64"
    }
}