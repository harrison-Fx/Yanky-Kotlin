// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
import java.security.MessageDigest
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val splitAbi = project.hasProperty("splitAbi")

// Release signing: the keystore stays OUTSIDE the repo. Its path and alias come from local.properties (yanky.keystore, yanky.keyAlias) or the
// environment (YANKY_KEYSTORE, YANKY_KEY_ALIAS); the passwords ONLY from the environment (YANKY_STORE_PASSWORD, YANKY_KEY_PASSWORD).
// Nothing is signed with a release key unless all four are present, so a normal build and a clone of the repo are unaffected.
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val ksPath: String? = localProps.getProperty("yanky.keystore") ?: System.getenv("YANKY_KEYSTORE")
val ksAlias: String? = localProps.getProperty("yanky.keyAlias") ?: System.getenv("YANKY_KEY_ALIAS")
val ksStorePass: String? = System.getenv("YANKY_STORE_PASSWORD")
val ksKeyPass: String? = System.getenv("YANKY_KEY_PASSWORD") ?: ksStorePass
val haveReleaseKey = ksPath != null && ksAlias != null && ksStorePass != null && file(ksPath).isFile

android {
    namespace = "com.yanky.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.yanky.android"
        minSdk = 29            // MediaStore.Downloads without the legacy storage path
        targetSdk = 36
        versionCode = 1             // = major*10000 + minor*100 + patch (0.0.1 -> 1; 1.0.0 -> 10000). The universal/debug build; release APKs get 10 x this + an ABI offset, see androidComponents below
        versionName = "0.0.1"
        // Some phones are 32-bit only (armeabi-v7a), most are 64-bit (arm64-v8a); x86_64 is kept for emulators.
        // With -PsplitAbi the ABIs are split per APK instead (see `splits` below); the two settings cannot be combined.
        if (!splitAbi) ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64") }
    }

    // `./gradlew :app:dist -PsplitAbi`: exactly two release APKs, 32-bit (armeabi-v7a) and 64-bit (arm64-v8a), no universal one (about a third of the
    // size each). Off by default so the normal debug build stays one APK that installs everywhere, emulator (x86_64) included.
    // Add -Px86 to also get an x86_64 APK (emulators only; not part of a release).
    splits {
        abi {
            isEnable = splitAbi
            reset()
            include("armeabi-v7a", "arm64-v8a")
            if (project.hasProperty("x86")) include("x86_64")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // youtubedl-android unpacks its Python and yt-dlp from native libs, which must be extracted to disk.
    packaging { jniLibs { useLegacyPackaging = true } }

    signingConfigs {
        if (haveReleaseKey) create("release") {
            storeFile = file(ksPath!!); storePassword = ksStorePass; keyAlias = ksAlias; keyPassword = ksKeyPass
            enableV2Signing = true; enableV3Signing = true   // v3 only adds the key-rotation slot; the certificate stays the same
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = project.hasProperty("minify")
            isShrinkResources = project.hasProperty("minify")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // -PdebugSignRelease signs the release build with the debug key, only to install and try it on a device. A real release key is not set up yet.
            if (project.hasProperty("debugSignRelease")) signingConfig = signingConfigs.getByName("debug")
            else if (haveReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":engine"))
    // Replaces junkfood02 0.16.0 (bundled Python 3.8, too old for current yt-dlp). Via JitPack.
    implementation("com.github.hussain-najeb:youtubedl-android-next:1.5.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0") // runBlocking; the library API is suspend-only
}

// versionCode = 10 x the base code + an ABI offset, so the 32-bit and 64-bit APKs of one release can replace each other as updates
// and a newer release always wins. Scheme: base = major*10000 + minor*100 + patch, so 0.0.1 -> 1 -> 11 (armeabi-v7a) / 12 (arm64-v8a) / 19 (debug), 0.0.2 -> 2, 0.1.0 -> 100, and 1.0.0 -> 10000 -> 100001 / 100002 / 100003 (x86_64) / 100009 (not split: the debug build). A phone that moves from the
// 32-bit to the 64-bit APK of the same release updates; the reverse (a downgrade) is refused by Android, which is what we want. The next release
// bumps the base (1.0.1 = 10001 -> 100011 / 100012) and beats both.
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters.firstOrNull { it.filterType == com.android.build.api.variant.FilterConfiguration.FilterType.ABI }?.identifier
            // A build that is not split by ABI (the debug build) gets 9, the highest: it can always be installed over any release APK of the same version.
            val offset = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86_64" to 3)[abi] ?: 9
            output.versionCode.set(output.versionCode.get() * 10 + offset)
        }
    }
}

// `./gradlew :app:dist -PsplitAbi` builds the release and copies the APKs to app/build/dist/ as Yanky-<version>-64-bit-most-phones.apk / Yanky-<version>-32-bit-older-phones.apk, with SHA256SUMS.txt.
// The name says how it was signed: plain = release key (YANKY_* settings above), -debugsigned = -PdebugSignRelease (a trial, never to publish),
// -UNSIGNED = no key at all (cannot be installed until signed).
tasks.register("dist") {
    group = "distribution"
    dependsOn("assembleRelease")
    val outDir = layout.buildDirectory.dir("outputs/apk/release")
    val distDir = layout.buildDirectory.dir("dist")
    val version = android.defaultConfig.versionName
    val tag = when { project.hasProperty("debugSignRelease") -> "-debugsigned"; haveReleaseKey -> ""; else -> "-UNSIGNED" }
    doLast {
        require(project.hasProperty("splitAbi")) { "use -PsplitAbi" }
        val dest = distDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val sums = StringBuilder()
        outDir.get().asFile.listFiles { f -> f.extension == "apk" }!!.sortedBy { it.name }.forEach { f ->
            val abi = listOf("armeabi-v7a", "arm64-v8a", "x86_64").firstOrNull { f.name.contains(it) } ?: return@forEach   // no universal APK
            if (abi == "x86_64" && !project.hasProperty("distX86")) return@forEach   // emulator build: never part of the release set
            val bits = mapOf("armeabi-v7a" to "32-bit-older-phones", "arm64-v8a" to "64-bit-most-phones", "x86_64" to "x86_64-emulator")[abi]
            val target = File(dest, "Yanky-$version-$bits$tag.apk")
            f.copyTo(target)
            val hash = MessageDigest.getInstance("SHA-256").digest(target.readBytes()).joinToString("") { "%02x".format(it) }
            sums.append(hash).append("  ").append(target.name).append('\n')
        }
        File(dest, "SHA256SUMS.txt").writeText(sums.toString())
        println(sums)
    }
}
