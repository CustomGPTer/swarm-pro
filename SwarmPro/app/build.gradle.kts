// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ks = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "uk.jj.swarm"
    compileSdk = 36
    defaultConfig {
        applicationId = "uk.jj.swarmpro"
        minSdk = 29
        targetSdk = 34
        versionCode = 19
        versionName = "1.9.0"
        // -Pemu builds a copy for a PC's Android emulator (x86_64) to check screens on. Releases are arm64 only.
        ndk { abiFilters += if (project.hasProperty("emu")) listOf("x86_64") else listOf("arm64-v8a") }
    }
    signingConfigs {
        create("release") {
            if (ks.getProperty("storeFile") != null) {
                storeFile = rootProject.file(ks.getProperty("storeFile"))
                storePassword = ks.getProperty("storePassword")
                keyAlias = ks.getProperty("keyAlias")
                keyPassword = ks.getProperty("keyPassword")
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = false
                enableV4Signing = false
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    // 1.3: the all-formats engine's online lookup scripts (artwork, web playlists) are left out: Swarm Pro plays
    // files on the phone only and never looks anything up.
    androidResources { ignoreAssetsPatterns += listOf("<dir>lua") }
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources { excludes += setOf("META-INF/*.kotlin_module", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*") }
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "2g"
                it.setForkEvery(1)
                it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
                it.testLogging { showStandardStreams = true }
                if (project.hasProperty("engine")) {
                    it.systemProperty("swarm.engineTest", "true")
                    it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
                    project.findProperty("shots")?.let { dir -> it.systemProperty("swarm.shots", dir.toString()) }
                    // The desktop torrent library installs its own crash-signal handlers, which a desktop JVM also relies on.
                    // libjsig chains them so the two can share. (Android does this itself; this is only for the PC test run.)
                    val jsig = File(System.getProperty("java.home"), "lib/libjsig.so")
                    if (jsig.exists()) it.environment("LD_PRELOAD", jsig.absolutePath)
                }
            }
        }
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("sh.calvin.reorderable:reorderable:2.4.3")
    implementation("com.google.android.gms:play-services-cast-framework:22.1.0")
    implementation("androidx.mediarouter:mediarouter:1.7.0")
    // 1.7: points the built-in browser and the hidden page loader at the SOCKS5 proxy (ProxyController).
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.fragment:fragment-ktx:1.8.8")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-process:2.9.1")
    implementation("androidx.navigation:navigation-compose:2.9.0")
    implementation("androidx.work:work-runtime-ktx:2.10.2")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.8.0+1")
    // 1.3: the built-in engine for every other video type (LGPL 2.1+). Runs inside Swarm Pro; no other app is used.
    implementation("org.videolan.android:libvlc-all:3.7.8")
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    // The arm64 JNI library is built with the private POSIX storage backend. See native/BUILD.md.
    if (project.hasProperty("emu")) implementation("org.libtorrent4j:libtorrent4j-android-x86_64:2.1.0-39")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.21.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // 1.4: the Password Checker app's strength engine uses zxcvbn (MIT) for the PIN and password strength meter.
    implementation("com.nulab-inc:zxcvbn:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.libtorrent4j:libtorrent4j-linux:2.1.0-39")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
