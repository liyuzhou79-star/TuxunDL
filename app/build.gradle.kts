import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    kotlin("android")
    kotlin("kapt")
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    buildFeatures {
        compose = true
    }

    defaultConfig {
        // Only the languages the app actually ships (values,
        // values-zh, values-zh-rTW, values-zh-rHK in design/
        // service, values-ja-rJP, values-ko-rKR, values-ru,
        // values-vi). Without this, library AARs drag in their
        // full locale sets (~0.9 MB of arsc). Qualifier form is
        // the aapt2 one: language, plus -r<REGION> when the
        // shipped folder carries a region — zh-rTW/zh-rHK must
        // be listed in full or the Traditional/Hong Kong strings
        // would be stripped and fall back to Simplified.
        resConfigs(
            "en",
            "zh",
            "zh-rTW",
            "zh-rHK",
            "ja-rJP",
            "ko-rKR",
            "ru",
            "vi",
        )
    }

    // The Play dependency-info blob is useless for a sideloaded
    // APK; keep it out (~9.6 KB).
    dependenciesInfo {
        includeInApk = false
    }

    packaging {
        resources {
            // Six identical Apache-2.0 texts ride in under
            // META-INF/androidx/**/LICENSE.txt (10,175 B each,
            // ~3.6 KB compressed). Keep the annotation copy and
            // drop the other five (~17.8 KB). Exact paths, so a
            // future dependency change cannot silently drop the
            // last copy.
            excludes += listOf(
                "META-INF/androidx/collection/collection-ktx/LICENSE.txt",
                "META-INF/androidx/collection/collection/LICENSE.txt",
                "META-INF/androidx/lifecycle/lifecycle-common-java8/LICENSE.txt",
                "META-INF/androidx/lifecycle/lifecycle-common/LICENSE.txt",
                "META-INF/androidx/room/room-common/LICENSE.txt",
            )
        }
    }

    // Tor (1.7.3): the Tor engine and page live in src/tor and are
    // compiled into the phone flavours (alpha, meta) only — code,
    // assets and the tor native binary alike. The TV flavour gets
    // none of it, only a stub entry provider (src/tv).
    sourceSets {
        getByName("alpha") {
            java.srcDir("src/tor/java")
            jniLibs.srcDir("src/tor/jniLibs")
            assets.srcDir("src/tor/assets")
        }
        getByName("meta") {
            java.srcDir("src/tor/java")
            jniLibs.srcDir("src/tor/jniLibs")
            assets.srcDir("src/tor/assets")
        }
        // Free flavour (1.7.5): same Tor engine as meta — the free
        // build is the full original app minus the paywall gate only.
        getByName("free") {
            java.srcDir("src/tor/java")
            jniLibs.srcDir("src/tor/jniLibs")
            assets.srcDir("src/tor/assets")
        }
    }
}

dependencies {
    compileOnly(project(":hideapi"))

    implementation(project(":core"))
    implementation(project(":service"))
    implementation(project(":design"))
    implementation(project(":common"))

    implementation(libs.kotlin.coroutine)
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.coordinator)
    implementation(libs.androidx.recyclerview)
    implementation(libs.google.material)
    // Phone-oriented deps stay on every flavor for now (audit
    // #233/#234): QrDecode.kt (ML Kit) and BiometricUnlock.kt
    // (biometric) live in src/main, so the tv flavor compiles
    // against them too -- flavor-limiting these to alpha/meta/
    // free breaks the tv compile until that code moves into a
    // phone-only source set. Same reason the three barcode
    // stacks (quickie-bundled, mlkit-barcode, zxing in :design)
    // are not consolidated in this batch.
    implementation(libs.quickie.bundled)
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.zxing.core)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.biometric)

    // Tor (1.7.3), phone flavours only: IPtProxy 5.8.0 carries the
    // in-process pluggable transports (lyrebird obfs4 / webtunnel /
    // meek-lite + snowflake); the tor daemon itself ships as
    // src/tor/jniLibs/libtor.so (Guardian Project tor-android
    // 0.4.9.17 binary) because the tor-android AAR's bytecode and
    // compileSdk requirements clash with this project's toolchain.
    // androidx.webkit points the Tor page's WebView at Tor's HTTP
    // tunnel port.
    alphaImplementation("com.netzarchitekten:IPtProxy:5.8.0")
    metaImplementation("com.netzarchitekten:IPtProxy:5.8.0")
    freeImplementation("com.netzarchitekten:IPtProxy:5.8.0")
    alphaImplementation("androidx.webkit:webkit:1.14.0")
    metaImplementation("androidx.webkit:webkit:1.14.0")
    freeImplementation("androidx.webkit:webkit:1.14.0")

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

tasks.getByName("clean", type = Delete::class) {
    delete(file("release"))
}

val geoFilesDownloadDir = "src/main/assets"

/*
 * Geo data (1.7.26, audit #175): pinned, verified downloads.
 *
 * MetaCubeX/meta-rules-dat publishes only a rolling "latest"
 * release whose assets are replaced in place, so there is no
 * immutable release tag to pin. The same files live on its
 * "release" branch; pin that branch's commit instead, and verify
 * every file against the SHA-256 recorded here. A mismatch fails
 * the build rather than shipping unverified data in a signed APK.
 * To update the geo data, bump the commit and all four hashes
 * together (hashes of the files as downloaded from that commit).
 */
val geoDataCommit = "9c863de0decbc42a03b2e75fcb69b7cedb24487b"

// Output file name -> (upstream file name, pinned SHA-256).
val geoFiles = linkedMapOf(
    "geoip.metadb" to (
        "geoip.metadb" to
            "479021c6933ab6e00f11a1dd0812e7272b3d63abac356f009cac0df5bc09ccc5"
        ),
    "geosite.dat" to (
        "geosite.dat" to
            "b4a0b15a3f66de28a7f8f6c7bc58e2009c2497b324e6ab853483613b286ce2b8"
        ),
    "ASN.mmdb" to (
        "GeoLite2-ASN.mmdb" to
            "e8cede591d160c88646a255db7f25da9088bbc9fcf8a3301425e375da07f462b"
        ),
    "BundleMRS.7z" to (
        "BundleMRS.7z" to
            "ebe43484a4b6fbc8f8d77553ef31a5e8c1aab34a306373d5465225c3eac281ff"
        ),
)

fun sha256Hex(file: java.io.File): String {
    val digest = MessageDigest.getInstance("SHA-256")

    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)

        while (true) {
            val read = input.read(buffer)

            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }

    return digest.digest().joinToString("") { "%02x".format(it) }
}

task("downloadGeoFiles") {
    inputs.property("geoDataCommit", geoDataCommit)
    inputs.property(
        "geoFileHashes",
        geoFiles.entries.joinToString(",") { "${it.key}=${it.value.second}" },
    )
    outputs.files(geoFiles.keys.map { file("$geoFilesDownloadDir/$it") })

    doLast {
        geoFiles.forEach { (outputFileName, upstream) ->
            val (upstreamFileName, expectedSha256) = upstream
            val outputPath = file("$geoFilesDownloadDir/$outputFileName")

            if (outputPath.isFile && sha256Hex(outputPath) == expectedSha256) {
                println("$outputFileName already present, SHA-256 verified")
                return@forEach
            }

            outputPath.parentFile.mkdirs()

            val downloadUrl =
                "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/" +
                    "$geoDataCommit/$upstreamFileName"
            val tempPath = file("$geoFilesDownloadDir/$outputFileName.tmp")

            try {
                val connection = URL(downloadUrl).openConnection()

                connection.connectTimeout = 30_000
                connection.readTimeout = 120_000
                connection.getInputStream().use { input ->
                    Files.copy(
                        input,
                        tempPath.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }

                val actualSha256 = sha256Hex(tempPath)

                if (actualSha256 != expectedSha256) {
                    throw GradleException(
                        "$outputFileName SHA-256 mismatch: expected " +
                            "$expectedSha256, got $actualSha256 " +
                            "(pinned meta-rules-dat commit $geoDataCommit)",
                    )
                }

                Files.move(
                    tempPath.toPath(),
                    outputPath.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                println("$outputFileName downloaded to $outputPath, SHA-256 verified")
            } finally {
                tempPath.delete()
            }
        }
    }
}

afterEvaluate {
    val downloadGeoFilesTask = tasks["downloadGeoFiles"]

    tasks.forEach {
        // src/main/assets is downloadGeoFiles' declared output, so
        // every task that reads the assets dir (merge*Assets, lint
        // model writers, ...) needs the dependency declared on
        // itself; Gradle's implicit-dependency validation rejects
        // anything less. The task is up-to-date checkable, so
        // depending on it from everywhere costs nothing once the
        // pinned files are present and verified. clean must not
        // depend on it (it deletes the geo files).
        if (it.name != "downloadGeoFiles" && it.name != "clean") {
            it.dependsOn(downloadGeoFilesTask)
        }
    }
}

tasks.getByName("clean", type = Delete::class) {
    // Only the downloaded geo files; src/main/assets may hold
    // committed assets that clean must not wipe (audit #175).
    delete(geoFiles.keys.map { file("$geoFilesDownloadDir/$it") })
}
