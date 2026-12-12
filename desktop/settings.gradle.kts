// Standalone Gradle build for the three desktop editions
// (Windows, Linux, Mac), which share this one source tree;
// desktop/build.gradle.kts follows the build machine's OS to
// decide which edition it produces.
//
// This build is deliberately NOT a subproject of the Android root build:
// the root build.gradle.kts applies an Android plugin to every
// subproject, which a plain JVM desktop module cannot use. Keeping the
// desktop build standalone also means the Android build can never be
// broken by desktop changes, and CI builds each side on its own runner.
//
// Build from the repo root, on the OS of the edition you want:
//   gradlew -p desktop run            (dev run)
//   gradlew -p desktop packageMsi     (installer, on Windows)
//   gradlew -p desktop packageExe     (installer, on Windows)
//   gradlew -p desktop packageDeb     (package, on Linux)
//   gradlew -p desktop packageDmg     (package, on Mac)
//
// No google() repository: nothing here depends on Android or
// Google-hosted artifacts — every dependency and plugin resolves
// from Maven Central or the Gradle Plugin Portal.

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "TuxunDL-Desktop"
