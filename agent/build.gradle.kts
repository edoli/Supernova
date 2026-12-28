import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val codexVersion = "0.177.4"
val screenLab = providers.gradleProperty("screenLab").isPresent
val isolatedChatLab = providers.gradleProperty("isolatedChatLab").isPresent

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
        buildConfigField("String", "CODEX_VERSION", "\"$codexVersion\"")
        // Device tests must not evict an existing conversation from the 20-chat history.
        buildConfigField("String", "CHAT_STORAGE_PREFIX", if (isolatedChatLab) "\"lab-\"" else "\"\"")
        testInstrumentationRunner = "com.supernova.agent.PorterSessionTest"
        externalNativeBuild.cmake.arguments += listOf("-DANDROID_STL=c++_static", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
    }

    val testRelease = providers.gradleProperty("agentTestRelease").isPresent || screenLab
    if (testRelease) testBuildType = "release"
    if (screenLab) {
        // Hosted by the actual Agent process so instrumentation cannot suppress its service.
        sourceSets["release"].manifest.srcFile("src/screenLab/host/AndroidManifest.xml")
        sourceSets["release"].kotlin.directories.add("src/screenLab/host/kotlin")
        sourceSets["androidTest"].java.srcDir("src/screenLab/java")
        sourceSets["androidTest"].kotlin.directories.add("src/screenLab/kotlin")
        sourceSets["androidTest"].manifest.srcFile("src/screenLab/AndroidManifest.xml")
        defaultConfig.testInstrumentationRunner = if (providers.gradleProperty("talkLookup").isPresent)
            "com.supernova.agent.TalkLookup" else "com.supernova.agent.ScreenLab"
    }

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
            isMinifyEnabled = !screenLab
            isShrinkResources = !screenLab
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
    sourceSets["main"].kotlin.directories.add(rootDir.resolve("shared/src/main/kotlin").path)
    sourceSets["main"].assets.directories.add(rootDir.resolve("shared/src/main/assets").path)
    listOf("manager", "starter", "server").forEach {
        sourceSets["main"].kotlin.directories.add(porter.resolve("$it/src/main/java").path)
    }
    externalNativeBuild.cmake {
        path = porter.resolve("manager/src/main/jni/CMakeLists.txt")
        version = "3.22.1"
    }
    androidResources.noCompress += "tflite"
    packaging {
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/libcodex.so"
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].jniLibs.directories.add(layout.buildDirectory.dir("generated/codex/jniLibs").get().asFile.path)
}

// Static shortcut intents need a literal target package, including the debug suffix.
abstract class DebugShortcuts : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val template: RegularFileProperty
    @get:Input abstract val appId: Property<String>
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun generate() {
        val xml = template.get().asFile.readText()
        val file = output.file("xml/shortcuts.xml").get().asFile
        file.parentFile.mkdirs()
        file.writeText(xml.replace("targetPackage=\"com.supernova.agent\"", "targetPackage=\"${appId.get()}\""))
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    val shortcuts = tasks.register<DebugShortcuts>("generateDebugShortcuts") {
        template.set(layout.projectDirectory.file("src/main/res/xml/shortcuts.xml"))
        appId.set(variant.applicationId)
    }
    variant.sources.res?.addGeneratedSourceDirectory(shortcuts, DebugShortcuts::output)
}

// Package OpenAI's self-contained musl executable without npm or a terminal on the phone.
val codexArchive = "codex-$codexVersion-linux-arm64.tgz"
val archiveHash = "bdc7e9f5645badfaac5af26f147e7c885bab95e98662c4d4d49fccffb0f90b1c"
val binaryHash = "8258eb0e4ebc1e36afd199f9f043b3b7c81fd3bbd164f497838d5a3c0566c8a5"
val archive = rootDir.resolve(".gradle/supernova/$codexArchive")
val offline = gradle.startParameter.isOffline
val targetRoot = layout.buildDirectory.dir("generated/codex/jniLibs")

fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val fetchCodex = tasks.register("fetchCodex") {
    inputs.property("sha256", archiveHash)
    outputs.file(archive)
    doLast {
        if (archive.isFile && archive.sha256() == archiveHash) return@doLast
        check(!offline) { "Verified $codexArchive needed for offline build" }
        archive.parentFile.mkdirs()
        val tmp = File.createTempFile("codex-", ".tmp", archive.parentFile)
        try {
            val download = URI("https://registry.npmjs.org/@openai/codex/-/$codexArchive").toURL().openConnection()
            download.connectTimeout = 30000
            download.readTimeout = 120000
            download.getInputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            check(tmp.sha256() == archiveHash) { "Unexpected Codex package checksum" }
            Files.move(tmp.toPath(), archive.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }
}

val packageCodex = tasks.register<Sync>("packageCodex") {
    dependsOn(fetchCodex)
    inputs.property("binarySha256", binaryHash)
    from(tarTree(resources.gzip(archive))) {
        include("package/vendor/aarch64-unknown-linux-musl/bin/codex")
        includeEmptyDirs = false
        eachFile { path = "arm64-v8a/libcodex.so" }
    }
    into(targetRoot)
    doLast {
        check(targetRoot.get().file("arm64-v8a/libcodex.so").asFile.sha256() == binaryHash) {
            "Unexpected Codex executable checksum"
        }
    }
}

tasks.named("preBuild") { dependsOn(packageCodex) }

dependencies {
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    if (screenLab && !providers.gradleProperty("localOnly").isPresent) {
        android.sourceSets["androidTest"].kotlin.directories.add("src/screenLab/rtc")
    }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation(libs.recyclerview)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.coroutines.android)
    implementation(libs.litert) {
        exclude(group = "com.google.android.play", module = "ai-delivery")
    }
    implementation("androidx.browser:browser:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.lifecycle:lifecycle-livedata-core:2.11.0")
    implementation("androidx.work:work-runtime-ktx:2.11.0")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("io.github.vvb2060.ndk:boringssl:20250114")
    implementation("dev.rikka.hidden:compat:4.4.0")
    compileOnly("dev.rikka.hidden:stub:4.4.0")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20250517")
}
