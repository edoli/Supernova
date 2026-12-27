plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.supernova.ocrlab"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.supernova.ocrlab"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1"
        ndk.abiFilters.add("arm64-v8a")
    }
    packaging { jniLibs.useLegacyPackaging = true }
}

dependencies {
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
}
