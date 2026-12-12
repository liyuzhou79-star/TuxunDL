import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.net.URI
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

// Kotlin 2.1.0 matches the Android side of this repo; Compose
// Multiplatform 1.7.3 is the release paired with it.
plugins {
    kotlin("jvm") version "2.1.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.1.0"
    id("org.jetbrains.compose") version "1.7.3"
}

// One source tree, three desktop editions. The build follows the OS
// of the machine running it: Windows CI builds the Windows edition,
// Linux CI builds the Linux edition, Mac CI builds the Mac edition.
// Versions are independent from here on — the Windows edition is at
// 1.6.14, Linux at 1.1.2, Mac at 1.0.2 — and each
// edition's update checker only follows its own release tags
// (win-v* / linux-v* / mac-v*).
val hostOsName = System.getProperty("os.name").lowercase()
val linuxBuild = hostOsName.contains("linux")
val macBuild = hostOsName.contains("mac")
val editionVersion = when {
    linuxBuild -> "1.1.2"
    macBuild -> "1.0.2"
    else -> "1.6.14"
}

group = when {
    linuxBuild -> "com.tuxundl.linux"
    macBuild -> "com.tuxundl.mac"
    else -> "com.tuxundl.windows"
}
version = editionVersion

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    // JNA core only (Kernel32/User32 are declared by hand in
    // Main.kt, so no jna-platform dependency): the single-instance
    // named mutex and the taskbar handle check on Windows.
    implementation("net.java.dev.jna:jna:5.14.0")
}

kotlin {
    jvmToolchain(17)
}

compose.desktop {
    application {
        mainClass = "com.tuxundl.windows.MainKt"

        nativeDistributions {
            packageName = "TuxunDL"
            packageVersion = editionVersion
            description = when {
                linuxBuild -> "TuxunDL for Linux"
                macBuild -> "TuxunDL for Mac"
                else -> "TuxunDL for Windows"
            }
            vendor = "TuxunDL"

            if (macBuild) {
                targetFormats(TargetFormat.Dmg)

                macOS {
                    // Reverse-DNS bundle id for the Mac edition,
                    // mirroring com.tuxundl.windows / com.tuxundl.linux.
                    bundleID = "com.tuxundl.mac"
                }
            } else if (linuxBuild) {
                targetFormats(TargetFormat.Deb, TargetFormat.AppImage)

                linux {
                    // The application identifier doubles as the deb
                    // package name, mirroring how the Windows
                    // edition is identified by com.tuxundl.windows.
                    packageName = "com.tuxundl.linux"
                }
            } else {
                targetFormats(TargetFormat.Msi, TargetFormat.Exe)

                windows {
                    menuGroup = "TuxunDL"
                    // Stable upgrade UUID so installers upgrade in place.
                    upgradeUuid = "7e2b8f4a-3c1d-4a5e-9b6f-2d8a1c5e7f90"
                }
            }
        }
    }
}

// The mihomo core ships inside the app so users install one thing.
// The binaries are downloaded at build time from the upstream
// releases and are never committed to this repository (see
// .gitignore). CoreBridge unpacks them on first run.
val mihomoVersion = "v1.19.16"
val coreResDir = layout.projectDirectory.dir("src/main/resources/core")

// Pinned SHA-256 of the four archives fetchCore downloads, so a
// damaged or swapped file can never be packed into an installer.
// The wintun value is the one wintun.net publishes on its download
// page. The three mihomo values have no published checksum, so they
// were computed from the official release assets themselves: each
// downloaded twice from the same URLs below and byte-compared
// (windows zip 12,041,920 B, linux gz 12,425,870 B, darwin gz
// 10,893,114 B); the wintun download matched the published value
// on both downloads too.
val mihomoWindowsSha256 =
    "dba602f921c9b39cc7ee24ccc0191a4806b03ceb1644b1c5c2a31408687fdaa2"
val mihomoLinuxSha256 =
    "3393345527c6628f47c295e2f1dfd182454800f964f3211f606d3aab0fdfc5a9"
val mihomoDarwinSha256 =
    "3cf103abd22495520979b51b9f09b8087ae56eb03722c93b9a2bbb6296f21038"
val wintunSha256 =
    "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        var read: Int
        while (input.read(buffer).also { read = it } != -1) {
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Mismatched download: delete it and fail the build loudly. */
fun requireSha256(file: File, expectedSha256: String, label: String) {
    val actual = sha256Hex(file)
    if (!actual.equals(expectedSha256, ignoreCase = true)) {
        file.delete()
        throw GradleException(
            "$label SHA-256 mismatch (expected $expectedSha256, got $actual). " +
                "The bad file was deleted; re-run the build to re-download.",
        )
    }
}

tasks.register("fetchCore") {
    val exeFile = coreResDir.file("mihomo.exe").asFile
    val dllFile = coreResDir.file("wintun.dll").asFile
    val binFile = coreResDir.file("mihomo").asFile
    if (linuxBuild || macBuild) {
        outputs.file(binFile)
    } else {
        outputs.files(exeFile, dllFile)
    }
    // No onlyIf: every build re-downloads and re-verifies from
    // scratch, so a damaged or swapped file left in
    // src/main/resources/core/ can never ride along into an
    // installer. The archives are only ~12 MB each; the download
    // costs seconds and buys a build that cannot silently pack a
    // bad core.
    doLast {
        coreResDir.asFile.mkdirs()
        // Clear the targets first, so a failed download cannot
        // leave a stale file behind looking like a fresh one.
        exeFile.delete()
        dllFile.delete()
        binFile.delete()
        if (macBuild) {
            // Mac ships the same single binary as Linux, but the
            // darwin build. GitHub's macos-latest runner is Apple
            // Silicon, so this is the arm64 core; Intel Macs are
            // not covered by Mac 1.0.0 (see the release notes).
            val gz = File(temporaryDir, "mihomo.gz")
            URI(
                "https://github.com/MetaCubeX/mihomo/releases/download/" +
                    "$mihomoVersion/mihomo-darwin-arm64-$mihomoVersion.gz",
            ).toURL().openStream().use { input ->
                gz.outputStream().use { output -> input.copyTo(output) }
            }
            requireSha256(gz, mihomoDarwinSha256, "mihomo darwin gz")
            GZIPInputStream(gz.inputStream()).use { input ->
                binFile.outputStream().use { output -> input.copyTo(output) }
            }
            binFile.setExecutable(true)
            check(binFile.exists() && binFile.length() > 0) {
                "mihomo missing after fetchCore"
            }
            return@doLast
        }
        if (linuxBuild) {
            // Linux ships a single gzipped binary; there is no
            // wintun — the kernel provides /dev/net/tun natively.
            val gz = File(temporaryDir, "mihomo.gz")
            URI(
                "https://github.com/MetaCubeX/mihomo/releases/download/" +
                    "$mihomoVersion/mihomo-linux-amd64-compatible-$mihomoVersion.gz",
            ).toURL().openStream().use { input ->
                gz.outputStream().use { output -> input.copyTo(output) }
            }
            requireSha256(gz, mihomoLinuxSha256, "mihomo linux gz")
            GZIPInputStream(gz.inputStream()).use { input ->
                binFile.outputStream().use { output -> input.copyTo(output) }
            }
            binFile.setExecutable(true)
            check(binFile.exists() && binFile.length() > 0) {
                "mihomo missing after fetchCore"
            }
            return@doLast
        }
        val mihomoZip = File(temporaryDir, "mihomo.zip")
        URI(
            "https://github.com/MetaCubeX/mihomo/releases/download/" +
                "$mihomoVersion/mihomo-windows-amd64-compatible-$mihomoVersion.zip",
        ).toURL().openStream().use { input ->
            mihomoZip.outputStream().use { output -> input.copyTo(output) }
        }
        requireSha256(mihomoZip, mihomoWindowsSha256, "mihomo windows zip")
        copy {
            from(zipTree(mihomoZip))
            into(coreResDir)
            include("*.exe")
        }
        // The archive holds one exe with a versioned name.
        coreResDir.asFile.listFiles { f -> f.extension == "exe" }
            ?.firstOrNull { it.name != "mihomo.exe" }
            ?.renameTo(exeFile)
        check(exeFile.exists()) { "mihomo.exe missing after fetchCore" }
        val wintunZip = File(temporaryDir, "wintun.zip")
        URI("https://www.wintun.net/builds/wintun-0.14.1.zip")
            .toURL().openStream().use { input ->
                wintunZip.outputStream().use { output -> input.copyTo(output) }
            }
        requireSha256(wintunZip, wintunSha256, "wintun zip")
        copy {
            from(zipTree(wintunZip))
            into(coreResDir)
            // The archive nests everything under a wintun/ folder.
            include("wintun/bin/amd64/wintun.dll")
            eachFile { path = name }
        }
        check(dllFile.exists()) { "wintun.dll missing after fetchCore" }
    }
}

tasks.named("processResources") {
    dependsOn("fetchCore")
}

// Off-screen render of the home page (see PreviewMain.kt). The
// preview-windows-ui workflow runs this and uploads the PNG, so the
// UI can be eyeballed without a Windows machine. The classpath is
// borrowed from the Compose plugin's own run task, which already
// carries the full desktop runtime including the Skiko natives.
tasks.register<JavaExec>("previewHome") {
    dependsOn(tasks.named("compileKotlin"))
    classpath = tasks.named<JavaExec>("run").get().classpath
    mainClass.set("com.tuxundl.windows.PreviewMainKt")
    args = listOf("tuxundl-home.png")
}
