package com.tuxundl.windows

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Backup and restore: the subscription list and all settings as one
 * JSON file the user keeps wherever they like. Fetched subscription
 * configs are not part of the backup — after a restore they are
 * re-fetched from the subscription URLs. The file is sensitive:
 * subscription URLs commonly carry a token, and anyone holding the
 * backup can pull the user's subscriptions with it — keep it like
 * a credential, not like a plain settings export (audit #68).
 */
object BackupManager {

    @Serializable
    data class Backup(
        val format: Int = 1,
        val exportedAt: Long = 0,
        val subscriptions: List<Subscription> = emptyList(),
        val settings: JsonObject = JsonObject(emptyMap()),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    /** A legal subscription id, the one rule the whole codebase shares (audit #9). */
    private val ID_PATTERN = Regex("^[A-Za-z0-9_-]+$")

    /**
     * Audit #100: largest backup file import (or snapshot restore)
     * will read, the same 10 MB cap as a subscription fetch. The
     * size is checked before readText so an oversized file is
     * rejected whole instead of being loaded into memory first.
     */
    private const val MAX_BACKUP_BYTES = 10L * 1024 * 1024

    /** Log levels the app itself ever offers (SettingsPage). */
    private val LOG_LEVELS = setOf("info", "warning", "error", "silent")

    /** Core modes the app itself ever offers (Main). */
    private val CORE_MODES = setOf("rule", "global", "direct")

    /** Write the backup file; returns how many subscriptions it holds. */
    fun export(to: File): Result<Int> = runCatching {
        val backup = Backup(
            exportedAt = System.currentTimeMillis(),
            subscriptions = SubscriptionStore.load(),
            settings = SettingsStore.snapshot(),
        )
        writeAtomically(to, json.encodeToString(backup))
        backup.subscriptions.size
    }

    /**
     * Restore from a backup file; returns the subscription count.
     *
     * Audit #9: besides format == 1, every subscription id must match
     * [A-Za-z0-9_-]+ and the settings' logLevel / coreMode must be on
     * their whitelists — anything illegal rejects the whole import,
     * before any existing data is touched. Audit #99 adds the same
     * whole-import rejection for a blank subscription url or name,
     * and audit #100 caps the file at 10 MB before it is read.
     *
     * Audit #16: the current state is snapshotted into backups/
     * first, and the restore is validated before it replaces
     * anything; if the restore itself throws, the snapshot is put
     * back so the existing subscriptions and settings survive
     * untouched.
     */
    fun import(from: File): Result<Int> = runCatching {
        require(from.length() <= MAX_BACKUP_BYTES) {
            "备份文件超过 10 MB，已整单拒绝"
        }
        val backup = json.decodeFromString<Backup>(from.readText())
        require(backup.format == 1) { "备份格式版本不支持：${backup.format}" }
        // Validate everything before touching any existing data.
        backup.subscriptions.forEach { sub ->
            require(sub.id.matches(ID_PATTERN)) {
                "备份里有非法订阅 id，已整单拒绝：${sub.id}"
            }
            require(sub.url.isNotBlank()) {
                "备份里有订阅链接为空，已整单拒绝"
            }
            require(sub.name.isNotBlank()) {
                "备份里有订阅名称为空，已整单拒绝"
            }
        }
        backup.settings["logLevel"]?.jsonPrimitive?.contentOrNull?.let { level ->
            require(level in LOG_LEVELS) { "备份里日志级别非法，已整单拒绝：$level" }
        }
        backup.settings["coreMode"]?.jsonPrimitive?.contentOrNull?.let { mode ->
            require(mode in CORE_MODES) { "备份里核心模式非法，已整单拒绝：$mode" }
        }
        // Snapshot the current state first: a failed restore rolls
        // back to exactly this. If the snapshot itself cannot be
        // written, cancel the import rather than risk the old data.
        val snapshot = writePreImportSnapshot().getOrElse {
            throw IllegalStateException("写导入前快照失败，已取消导入：${it.message}", it)
        }
        try {
            SubscriptionStore.replaceAll(backup.subscriptions)
            SettingsStore.restore(backup.settings)
        } catch (e: Exception) {
            runCatching { restoreSnapshot(snapshot) }
            throw IllegalStateException("导入失败，已恢复到导入前状态：${e.message}", e)
        }
        backup.subscriptions.size
    }

    /**
     * Write [text] to [target] via a temp file in the same folder,
     * renamed into place only once the write is complete — a crash
     * mid-write never leaves a truncated file at the target path.
     */
    private fun writeAtomically(target: File, text: String) {
        val dir = target.parentFile ?: File(".")
        dir.mkdirs()
        val tmp = File(dir, target.name + ".tmp")
        try {
            tmp.writeText(text)
            // Audit #70: Files.move with REPLACE_EXISTING replaces
            // the target in place — the old file is never deleted
            // first, so there is no window where a failed rename
            // leaves neither the old backup nor the new one. Same
            // shape as Settings/SubscriptionStore: ATOMIC_MOVE
            // first, plain move when the filesystem refuses it.
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: Exception) {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /**
     * Audit #72: keep only the newest 4 backups of one kind.
     * [newestFirst] must already be limited to this app's own name
     * pattern for that kind, so files the user dropped into the
     * folder are never touched. [justWritten] is always in the
     * kept set, even if another file shares its modification time.
     * Cleanup is best-effort: a failure is logged and never fails
     * the backup or import that triggered it.
     */
    private fun pruneBackups(newestFirst: List<File>, justWritten: File) {
        runCatching {
            val ordered = listOf(justWritten) + newestFirst.filter {
                it.absolutePath != justWritten.absolutePath
            }
            ordered.drop(4).forEach { old ->
                if (!old.delete()) {
                    CoreBridge.log("清理旧备份失败：${old.name}")
                }
            }
        }.onFailure {
            CoreBridge.log("清理旧备份失败：${it.message}")
        }
    }

    /** Pre-import snapshots on disk, newest first (own pattern only). */
    private fun listPreImportSnapshots(): List<File> {
        val dir = autoBackupDir()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f ->
            f.isFile && f.name.startsWith("tuxundl-backup-pre-import-") &&
                f.name.endsWith(".json")
        }?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /** Export the current state as a pre-import snapshot under backups/. */
    private fun writePreImportSnapshot(): Result<File> = runCatching {
        val dir = autoBackupDir().apply { mkdirs() }
        val stamp = java.time.LocalDateTime.now().format(
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS"),
        )
        val target = File(dir, "tuxundl-backup-pre-import-$stamp.json")
        val backup = Backup(
            exportedAt = System.currentTimeMillis(),
            subscriptions = SubscriptionStore.load(),
            settings = SettingsStore.snapshot(),
        )
        writeAtomically(target, json.encodeToString(backup))
        // Audit #72: snapshots only ever accumulated; keep the
        // newest 4 (this one included, so rollback is unaffected).
        pruneBackups(listPreImportSnapshots(), target)
        target
    }

    /** Put a pre-import snapshot back: subscriptions first, then settings. */
    private fun restoreSnapshot(snapshot: File) {
        // Audit #100: same 10 MB cap as import, checked before the
        // snapshot is read into memory.
        require(snapshot.length() <= MAX_BACKUP_BYTES) {
            "导入前快照超过 10 MB，已拒绝恢复"
        }
        val backup = json.decodeFromString<Backup>(snapshot.readText())
        SubscriptionStore.replaceAll(backup.subscriptions)
        SettingsStore.restore(backup.settings)
    }

    /** One week in milliseconds: the automatic backup interval. */
    private const val AUTO_INTERVAL_MS = 7L * 24 * 3600 * 1000

    /** The folder weekly automatic backups are written into. */
    fun autoBackupDir(): File = File(CoreBridge.workDir, "backups")

    /**
     * The automatic backup files currently on disk, newest first.
     * Only files this app wrote (the auto-backup name pattern)
     * count — anything else the user dropped into the folder is
     * left alone and not listed.
     */
    fun listAutoBackups(): List<File> {
        val dir = autoBackupDir()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f ->
            f.isFile && f.name.startsWith("tuxundl-backup-auto-") &&
                f.name.endsWith(".json")
        }?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /**
     * The weekly automatic backup, checked once at startup: when
     * the setting is on and the last automatic backup is over a
     * week old (or never happened), export a fresh one — same
     * format as the manual export — into the backups/ folder of
     * the data dir, named with its date and time. The check is
     * best-effort: any failure is left for the next launch, and
     * the manual export in settings is unaffected either way.
     */
    fun maybeAutoBackup() {
        if (!SettingsStore.autoBackupWeekly()) return
        val now = System.currentTimeMillis()
        if (now - SettingsStore.lastAutoBackupAt() < AUTO_INTERVAL_MS) return
        val dir = autoBackupDir().apply { mkdirs() }
        val stamp = java.time.LocalDateTime.now().format(
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"),
        )
        val file = File(dir, "tuxundl-backup-auto-$stamp.json")
        if (export(file).isSuccess) {
            SettingsStore.setLastAutoBackupAt(now)
            // Audit #72: weekly backups only ever accumulated;
            // keep the newest 4 auto backups.
            pruneBackups(listAutoBackups(), file)
        }
    }
}

/**
 * The system file dialog for picking a backup file (save or open).
 * Returns null when the user cancels.
 */
internal fun pickBackupFile(save: Boolean): File? {
    val dialog = java.awt.FileDialog(
        null as java.awt.Frame?,
        if (save) "导出备份" else "导入备份",
        if (save) java.awt.FileDialog.SAVE else java.awt.FileDialog.LOAD,
    )
    if (save) dialog.file = "tuxundl-backup.json"
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(dir, name)
}
