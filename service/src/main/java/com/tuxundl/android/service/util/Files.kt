package com.tuxundl.android.service.util

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.util.UUID

val Context.importedDir: File
    get() = filesDir.resolve("imported")

val Context.pendingDir: File
    get() = filesDir.resolve("pending")

val Context.processingDir: File
    get() = filesDir.resolve("processing")

val File.directoryLastModified: Long?
    get() {
        return walk().map { it.lastModified() }.maxOrNull()
    }

/**
 * The one lock guarding imported profile files (#6).
 * ProfileProcessor (apply/update/delete snapshot and swap) and
 * ConfigurationModule (inject + load) share it, so a config load
 * can never read a half-copied profile directory and an update
 * swap can never land in the middle of a load. It lives here
 * because both sides already depend on these path helpers.
 */
val profileFilesLock = Mutex()

private fun tmpProfileDir(importedDir: File, uuid: UUID): File =
    importedDir.resolve(".tmp-$uuid-${System.nanoTime()}")

private fun oldProfileDir(importedDir: File, uuid: UUID): File =
    importedDir.resolve(".old-$uuid-${System.nanoTime()}")

private fun staleProfileDirs(importedDir: File, uuid: UUID, prefix: String): List<File> =
    importedDir.listFiles { file -> file.name.startsWith("$prefix$uuid-") }
        ?.sortedByDescending { it.lastModified() }
        ?: emptyList()

/**
 * Recover from a process death inside [replaceProfileDir]'s swap
 * window (#6): if `imported/<uuid>` is missing but a renamed-aside
 * old directory survives, put the newest one back. Stale temp/old
 * directories are removed once the real one is in place. Callers
 * must hold [profileFilesLock].
 */
fun restoreProfileDirIfNeeded(importedDir: File, uuid: UUID) {
    val target = importedDir.resolve(uuid.toString())

    if (!target.exists()) {
        staleProfileDirs(importedDir, uuid, ".old-").firstOrNull()
            ?.renameTo(target)
    }

    if (target.exists()) {
        staleProfileDirs(importedDir, uuid, ".tmp-")
            .forEach { it.deleteRecursively() }
        staleProfileDirs(importedDir, uuid, ".old-")
            .forEach { it.deleteRecursively() }
    }
}

/**
 * Atomically replace `imported/<uuid>` with [source]'s contents
 * (#6). The copy lands in a temp directory on the same filesystem
 * first; only when it is complete does the swap happen (old aside,
 * temp into place, old deleted — directory renames within one
 * filesystem). A failure or process death during the copy leaves
 * the previous profile untouched; death inside the two-rename
 * window is recovered by [restoreProfileDirIfNeeded]. The old
 * delete-then-copy order lost the profile outright on any
 * interruption. Callers must hold [profileFilesLock].
 */
fun replaceProfileDir(source: File, importedDir: File, uuid: UUID) {
    importedDir.mkdirs()
    restoreProfileDirIfNeeded(importedDir, uuid)

    val target = importedDir.resolve(uuid.toString())
    val tmp = tmpProfileDir(importedDir, uuid)
    val old = oldProfileDir(importedDir, uuid)

    try {
        source.copyRecursively(tmp)
    } catch (e: Exception) {
        tmp.deleteRecursively()
        throw e
    }

    val hadTarget = target.exists()
    if (hadTarget && !target.renameTo(old)) {
        tmp.deleteRecursively()
        throw IllegalStateException("Replace profile $uuid failed: cannot move old profile aside")
    }

    if (!tmp.renameTo(target)) {
        // Put the old profile back before reporting failure, so a
        // failed save never leaves the subscription missing.
        if (hadTarget) {
            old.renameTo(target)
        }
        tmp.deleteRecursively()
        throw IllegalStateException("Replace profile $uuid failed: cannot move new profile into place")
    }

    if (hadTarget) {
        old.deleteRecursively()
    }
}

/** Remove temp/old swap leftovers for [uuid] (profile deletion). */
fun cleanupProfileSwapDirs(importedDir: File, uuid: UUID) {
    staleProfileDirs(importedDir, uuid, ".tmp-")
        .forEach { it.deleteRecursively() }
    staleProfileDirs(importedDir, uuid, ".old-")
        .forEach { it.deleteRecursively() }
}
