// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// Fakes, stand-in adapters and the stress/crash suite for the engine. Run:  gradlew :testkit:run --args="unit"
// Groups: unit, contract, stress, crash, all (= those four). "real" needs Linux + python3 + yt_dlp + ffmpeg.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
tasks.withType<KotlinCompile>().configureEach { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
dependencies { implementation(project(":engine")) }
application { mainClass.set("yanky.engine.TestsKt") }
