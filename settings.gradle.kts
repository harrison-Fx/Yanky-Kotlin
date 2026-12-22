// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // youtubedl-android-next 1.5.0 comes from JitPack. Only this library's groups may come from there, and
        // gradle/verification-metadata.xml pins the SHA-256 of every downloaded file, so a changed artifact fails the build.
        maven {
            url = uri("https://jitpack.io")
            content { includeGroupByRegex("com\\.github\\.hussain-najeb(\\..*)?") }
        }
    }
}
rootProject.name = "YankyAndroid"
include(":engine", ":testkit", ":app")
