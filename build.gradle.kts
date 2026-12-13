@file:Suppress("UNUSED_VARIABLE")

import com.android.build.gradle.AppExtension
import com.android.build.gradle.BaseExtension
import java.util.*

buildscript {
    repositories {
        mavenCentral()
        google()
        // Pinned to an immutable commit (was the mutable main branch):
        // golang/kaidl artifacts verified present at this revision.
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/8202d0a976661c611b13584d176b38f8821f1fa6/releases")
    }
    dependencies {
        classpath(libs.build.android)
        classpath(libs.build.kotlin.common)
        classpath(libs.build.kotlin.compose)
        classpath(libs.build.kotlin.serialization)
        classpath(libs.build.ksp)
        classpath(libs.build.golang)
        // Geo asset compression at build time (1.7.45); the app
        // module also depends on it at runtime for decompression.
        classpath(libs.xz)
    }
}

subprojects {
    repositories {
        mavenCentral()
        google()
        // Pinned to an immutable commit (was the mutable main branch):
        // golang/kaidl artifacts verified present at this revision.
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/8202d0a976661c611b13584d176b38f8821f1fa6/releases")
    }

    val isApp = name == "app"

    apply(plugin = if (isApp) "com.android.application" else "com.android.library")

    fun queryConfigProperty(key: String): Any? {
        val localProperties = Properties()
        val localPropertiesFile = rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            localProperties.load(localPropertiesFile.inputStream())
        } else {
            return null
        }
        return localProperties.getProperty(key)
    }

    extensions.configure<BaseExtension> {
        // -PreleaseAbis=true (passed by build-release.yaml only) builds
        // just the two ABIs that ship. Read once here: the app splits
        // further down shrink to the shipped ABIs and the universal APK
        // is dropped. With no universal APK, AGP refuses any ndk /
        // cmake abiFilters on the APP project next to abi splits, so
        // under the gate the app's abiFilters below are left unset and
        // the splits alone decide its outputs. Library projects keep
        // their abiFilters either way: the golang plugin derives its
        // per-variant Go build tasks from them, and :core's CMake
        // wiring depends on those tasks existing for every flavor.
        val releaseAbisOnly =
            project.findProperty("releaseAbis")?.toString() == "true"
        val shippedAbis = listOf("arm64-v8a", "armeabi-v7a")
        val allAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")

        buildFeatures.buildConfig = true
        defaultConfig {
            // -PtuxundlLegacy builds the old-device variant: same app name
            // and code, but applicationId com.tuxundl.android.legacy so it
            // can coexist with the standard build on 32-bit devices.
            val legacyProperty = project.findProperty("tuxundlLegacy")
            val isLegacyBuild =
                legacyProperty != null && legacyProperty.toString() != "false"

            if (isApp) {
                val customApplicationId = queryConfigProperty("custom.application.id") as? String?
                applicationId = if (isLegacyBuild) {
                    "com.tuxundl.android.legacy"
                } else {
                    customApplicationId.takeIf { it?.isNotBlank() == true } ?: "com.tuxundl.android"
                }
            }

            project.name.let { name ->
                namespace = if (name == "app") "com.tuxundl.android"
                else "com.tuxundl.android.$name"
            }

            minSdk = 21
            targetSdk = 35

            versionName = "1.7.44"
            versionCode = 107044

            resValue("string", "release_name", "v$versionName")
            resValue("integer", "release_code", "$versionCode")

            ndk {
                if (!releaseAbisOnly || !isApp) {
                    abiFilters += allAbis
                }
            }

            externalNativeBuild {
                cmake {
                    if (!releaseAbisOnly || !isApp) {
                        abiFilters(*allAbis.toTypedArray())
                    }
                }
            }

            if (!isApp) {
                consumerProguardFiles("consumer-rules.pro")
            } else {
                setProperty(
                    "archivesBaseName",
                    if (isLegacyBuild) "tuxundl-legacy-$versionName" else "tuxundl-$versionName"
                )
            }
        }

        ndkVersion = "29.0.14206865"

        // Decoupled from targetSdk (35, in defaultConfig above) so the
        // compile level can move without opting into new runtime
        // behaviour. AGP 8.8 supports at most API 35, so 36 waits for
        // an AGP/Gradle upgrade; targetSdk stays 35 either way.
        compileSdkVersion(35)

        if (isApp) {
            packagingOptions {
                resources {
                    excludes.add("DebugProbesKt.bin")
                }
            }
        }

        productFlavors {
            flavorDimensions("feature")

            val removeSuffix = (queryConfigProperty("remove.suffix") as? String)?.toBoolean() == true

            create("alpha") {
                isDefault = true
                dimension = flavorDimensionList[0]
                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")
                buildConfigField("boolean", "IS_TV", "Boolean.parseBoolean(\"false\")")
                buildConfigField("boolean", "PAYWALL_ENABLED", "false")

                resValue("string", "launch_name", "@string/launch_name_alpha")
                resValue("string", "application_name", "@string/application_name_alpha")
            }

            create("meta") {

                dimension = flavorDimensionList[0]
                // VIP build (1.7.6): its own applicationId so it
                // coexists with the free build on the same device.
                // Same version and signature as the free build — but
                // a different package means it can no longer install
                // over 1.7.5 paid: back up exported subscriptions,
                // uninstall the old paid build, then install this one.
                if (isApp) {
                    applicationId = "com.tuxundl.android.vip"
                }
                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")
                buildConfigField("boolean", "IS_TV", "Boolean.parseBoolean(\"false\")")
                // Paid build (1.7.5): the traffic-chart paywall gate is
                // compiled in; the free flavor below turns it off.
                buildConfigField("boolean", "PAYWALL_ENABLED", "true")

                resValue("string", "launch_name", "@string/launch_name_meta")
                resValue("string", "application_name", "@string/application_name_meta")
            }

            // Free build (1.7.5): the exact same app and version as
            // meta, except the paywall gate is compiled out — the
            // traffic chart opens directly, no paywall menu, no trial
            // bookkeeping. Same version and signature as the paid
            // build, and the same applicationId as before
            // (com.tuxundl.android), so 1.7.5 free upgrades over it
            // normally. It ships in the same GitHub release, file
            // names carry "-free-" instead of "-paid-".
            create("free") {
                dimension = flavorDimensionList[0]
                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")
                buildConfigField("boolean", "IS_TV", "Boolean.parseBoolean(\"false\")")
                buildConfigField("boolean", "PAYWALL_ENABLED", "false")

                resValue("string", "launch_name", "@string/launch_name_meta")
                resValue("string", "application_name", "@string/application_name_meta")
            }

            // TV edition (0.1.0 Beta): a separate applicationId so it
            // coexists with the phone app on the same device, and its
            // own version line (versionCode = major * 10000 + minor *
            // 100 + patch), independent of the phone version formula
            // in defaultConfig. IS_TV lets the UI switch off
            // phone-only behaviour: the update check (its tags are
            // the phone line's) and the album QR import (its ML Kit
            // model needs Google Play services, which TVs lack). The
            // Leanback launcher entry, the TV banner and the
            // leanback/touchscreen uses-feature flags are already
            // declared in the main manifest and inherited unchanged.
            create("tv") {
                dimension = flavorDimensionList[0]
                // This flavor block is applied to every subproject;
                // library modules may not carry an applicationId or
                // version of their own, so those stay app-only.
                if (isApp) {
                    applicationId = "com.tuxundl.android.tv"
                    versionName = "0.1.0"
                    versionCode = 100
                }
                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")
                buildConfigField("boolean", "IS_TV", "Boolean.parseBoolean(\"true\")")
                buildConfigField("boolean", "PAYWALL_ENABLED", "false")

                resValue("string", "launch_name", "@string/launch_name_meta")
                resValue("string", "application_name", "@string/application_name_meta")
                resValue("string", "release_name", "v0.1.0-beta")
                resValue("integer", "release_code", "100")
            }
        }

        sourceSets {
            getByName("meta") {
                java.srcDirs("src/foss/java")
            }
            getByName("free") {
                java.srcDirs("src/foss/java")
            }
            getByName("alpha") {
                java.srcDirs("src/foss/java")
            }
            getByName("tv") {
                java.srcDirs("src/foss/java")
            }
        }

        signingConfigs {
            val keystore = rootProject.file("signing.properties")
            // The keystore itself is never in the repo; CI restores
            // it from a secret for the run. Without both files the
            // release variant stays unsigned (guard below fails
            // release packaging) instead of breaking configuration.
            if (keystore.exists() && rootProject.file("release.keystore").exists()) {
                create("release") {
                    val prop = Properties().apply {
                        keystore.inputStream().use(this::load)
                    }

                    storeFile = rootProject.file("release.keystore")
                    storePassword = prop.getProperty("keystore.password")!!
                    keyAlias = prop.getProperty("key.alias")!!
                    keyPassword = prop.getProperty("key.password")!!
                }
            }
        }

        buildTypes {
            named("release") {
                isMinifyEnabled = isApp
                isShrinkResources = isApp
                // No silent debug-signing fallback (audit #193):
                // without signing.properties the release variant is
                // unsigned and the task-graph guard below fails any
                // release packaging task, unless the caller passes
                // -PallowDebugSignedRelease=true explicitly (CI
                // Build Debug does; its artifacts are debug-signed
                // minified builds that cannot upgrade a real install).
                signingConfig = signingConfigs.findByName("release")
                    ?: if (project.findProperty("allowDebugSignedRelease")?.toString() == "true")
                        signingConfigs["debug"] else null
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
                )
            }
            named("debug") {
                versionNameSuffix = ".debug"
            }
        }

        buildFeatures.apply {
            dataBinding {
                isEnabled = name != "hideapi"
            }
        }

        // Lint gate (audit #195): NewApi only to start with, so CI
        // catches calls above minSdk 21 without drowning in the
        // pre-existing full-lint backlog. Widen checkOnly once the
        // backlog is triaged. Tor-page SDK guards are tracked
        // separately; encrypted storage already guards API 23+.
        // (lintOptions, not lint: this file configures the legacy
        // BaseExtension, which has no lint block in AGP 8.8.)
        lintOptions {
            check("NewApi")
            isAbortOnError = true
            // No baseline: the 11 pre-existing NewApi findings were
            // fixed in 1.7.41 (string-form getSystemService, API 23/24
            // guards with pre-23 fallbacks, Content-Length parsing),
            // so the gate now fires on any NewApi finding at all.
        }

        if (isApp) {
            this as AppExtension

            // With -PreleaseAbis=true the splits shrink to the two
            // shipped ABIs and the universal APK is dropped, so a
            // release build stops packaging the x86 variants. Debug
            // and TV builds do not pass it and keep all splits.
            splits {
                abi {
                    isEnable = true
                    isUniversalApk = !releaseAbisOnly
                    reset()
                    if (releaseAbisOnly) {
                        include(*shippedAbis.toTypedArray())
                    } else {
                        include(*allAbis.toTypedArray())
                    }
                }
            }
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }
    }

    // Audit #193 guard: packaging a release variant without the real
    // release signing config must fail loudly instead of silently
    // producing a debug-signed (or unsigned) APK that looks official.
    // Debug/lint/compile tasks are unaffected.
    val thisProject = this
    val hasReleaseSigning = rootProject.file("signing.properties").exists()
    val allowDebugSignedRelease =
        project.findProperty("allowDebugSignedRelease")?.toString() == "true"
    if (!hasReleaseSigning && !allowDebugSignedRelease) {
        gradle.taskGraph.whenReady {
            val packagingRelease = allTasks.any { task ->
                task.project == thisProject &&
                    task.name.contains("Release") &&
                    listOf("assemble", "bundle", "package", "sign", "install")
                        .any { task.name.startsWith(it) }
            }
            if (packagingRelease) {
                throw org.gradle.api.GradleException(
                    "Release packaging requires signing.properties (release " +
                        "signing config). Refusing to fall back to debug " +
                        "signing; pass -PallowDebugSignedRelease=true only " +
                        "for throwaway CI artifacts."
                )
            }
        }
    }
}

task("clean", type = Delete::class) {
    delete(rootProject.buildDir)
}

// distributionSha256Sum is pinned by hand in
// gradle/wrapper/gradle-wrapper.properties from the official
// Gradle release checksums (audit #235). The old doLast that
// fetched it over the network and appendText-ed it (no newline,
// duplicated on every run) is removed; update the pinned sum
// together with distributionUrl when upgrading Gradle.
tasks.wrapper {
    distributionType = Wrapper.DistributionType.ALL
}
