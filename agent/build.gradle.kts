import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val signingProperties = Properties().apply {
    listOf("local/keystore.properties", "keystore.properties")
        .map(rootProject::file).firstOrNull { it.isFile }?.inputStream()?.use { load(it) }
}
val porter = rootProject.file("third-party/porter")

android {
    namespace = "com.supernova.agent"
    compileSdk = 37
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.supernova.agent"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "com.supernova.agent.PorterSessionTest"
        externalNativeBuild.cmake.arguments += listOf("-DANDROID_STL=c++_static", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
    }

    val testRelease = providers.gradleProperty("agentTestRelease").isPresent
    if (testRelease) testBuildType = "release"

    signingConfigs {
        if (signingProperties.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(signingProperties.getProperty("storeFile"))
                storePassword = signingProperties.getProperty("storePassword")
                keyAlias = signingProperties.getProperty("keyAlias")
                keyPassword = signingProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (testRelease) proguardFile("src/androidTest/release-access.pro")
        }
    }
    buildFeatures {
        aidl = true
        buildConfig = true
        prefab = true
        viewBinding = true
    }
    listOf("manager", "starter", "server").forEach {
        sourceSets["main"].kotlin.directories.add(porter.resolve("$it/src/main/java").path)
    }
    externalNativeBuild.cmake {
        path = porter.resolve("manager/src/main/jni/CMakeLists.txt")
        version = "3.22.1"
    }
    packaging {
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.coroutines.android)
    implementation("androidx.lifecycle:lifecycle-livedata-core:2.11.0")
    implementation("androidx.work:work-runtime-ktx:2.11.0")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("io.github.vvb2060.ndk:boringssl:20250114")
    implementation("dev.rikka.hidden:compat:4.4.0")
    compileOnly("dev.rikka.hidden:stub:4.4.0")
    testImplementation(libs.junit)
}
