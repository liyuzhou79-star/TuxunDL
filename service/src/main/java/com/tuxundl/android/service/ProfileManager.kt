package com.tuxundl.android.service

import android.content.Context
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.service.data.AgeKeyStore
import com.tuxundl.android.service.data.Database
import com.tuxundl.android.service.data.Imported
import com.tuxundl.android.service.data.ImportedDao
import com.tuxundl.android.service.data.Pending
import com.tuxundl.android.service.data.PendingDao
import com.tuxundl.android.service.data.SourceCrypto
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.remote.IFetchObserver
import com.tuxundl.android.service.remote.IProfileManager
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.directoryLastModified
import com.tuxundl.android.service.util.generateProfileUUID
import com.tuxundl.android.service.util.importedDir
import com.tuxundl.android.service.util.pendingDir
import com.tuxundl.android.service.util.sendProfileChanged
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.*

class ProfileManager(private val context: Context) : IProfileManager,
    CoroutineScope by CoroutineScope(
        Dispatchers.IO + SupervisorJob() +
            CoroutineExceptionHandler { _, e ->
                // #18: log instead of crashing the background process.
                Log.e("ProfileManager uncaught error: ${e.message}", e)
            }
    ) {
    private val store = ServiceStore(context)

    init {
        launch {
            try {
                Database.database //.init

                ProfileReceiver.rescheduleAll(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ProfileManager init failed: ${e.message}", e)
            }
        }
    }

    override suspend fun create(type: Profile.Type, name: String, source: String, ageSecretKey: String?): UUID {
        val uuid = generateProfileUUID()

        // #21: the key lives in the encrypted store, not the Room row.
        // Store it first: a failed write throws before anything is
        // persisted, so a subscription is never created with its key
        // silently lost. Skipped when there is no key, so a Keystore
        // hiccup can never block creating a keyless subscription. On
        // API 21/22 the key stays in the Room column (the design
        // card's stated boundary).
        if (AgeKeyStore.isSupported() && !ageSecretKey.isNullOrBlank()) {
            AgeKeyStore.put(context, uuid, ageSecretKey)
        }

        val pending = Pending(
            uuid = uuid,
            name = name,
            type = type,
            // #71: the column stores ciphertext (API 23+); the
            // plaintext link only exists in memory from here on.
            source = SourceCrypto.encrypt(source),
            interval = 0,
            upload = 0,
            total = 0,
            download = 0,
            expire = 0,
            ageSecretKey = if (AgeKeyStore.isSupported()) null else ageSecretKey,
        )

        PendingDao().insert(pending)

        context.pendingDir.resolve(uuid.toString()).apply {
            deleteRecursively()
            mkdirs()

            @Suppress("BlockingMethodInNonBlockingContext")
            resolve("config.yaml").createNewFile()
            resolve("providers").mkdir()
        }

        return uuid
    }

    override suspend fun clone(uuid: UUID): UUID {
        val newUUID = generateProfileUUID()

        val imported = ImportedDao().queryByUUID(uuid)
            ?: throw FileNotFoundException("profile $uuid not found")

        val pending = Pending(
            uuid = newUUID,
            name = imported.name,
            type = Profile.Type.File,
            // #71: verbatim for an already-encrypted row (encrypt
            // is idempotent); a legacy plaintext row is upgraded
            // on the way into the clone.
            source = SourceCrypto.encrypt(imported.source),
            interval = imported.interval,
            upload = imported.upload,
            total = imported.total,
            download = imported.download,
            expire = imported.expire,
            // #21: new UUID, so the key needs its own encrypted-store
            // entry copied from the old UUID below; the Room column
            // only carries it on API 21/22.
            ageSecretKey = if (AgeKeyStore.isSupported()) null else imported.ageSecretKey
        )

        cloneImportedFiles(uuid, newUUID)

        PendingDao().insert(pending)

        if (AgeKeyStore.isSupported()) {
            try {
                // #69: an unreadable key clones as no key (the
                // original keeps its own); log it instead of
                // silently producing a keyless clone.
                when (val result = AgeKeyStore.read(context, uuid)) {
                    is AgeKeyStore.ReadResult.Value ->
                        AgeKeyStore.put(context, newUUID, result.key)
                    AgeKeyStore.ReadResult.Unreadable ->
                        Log.w("Clone Age key skipped for $newUUID: store unreadable")
                    else -> Unit
                }
            } catch (e: Exception) {
                // Best-effort: the original keeps its key; the clone
                // can have one re-entered on its edit page.
                Log.w("Clone Age key failed for $newUUID: ${e.message}")
            }
        }

        return newUUID
    }

    override suspend fun patch(uuid: UUID, name: String, source: String, interval: Long, ageSecretKey: String?) {
        // #21: the Room column no longer carries the key (null on
        // supported devices); the encrypted store is written first.
        // A failed store write only logs — the Room row must still be
        // updated (name/source/interval), and the old key stays in
        // the store for the next save to retry. A null key means the
        // user cleared it, so the store entry is deleted.
        //
        // #69: two cases must NOT touch the entry at all: the
        // KEEP_EXISTING sentinel (the edit page could not read the
        // key when it opened, so its empty field says nothing about
        // the user's intent), and a null arriving while the store
        // is unreadable (deleting then would be acting on a guess;
        // the entry survives until a save that can actually read).
        val keepExistingKey = ageSecretKey == AgeKeyStore.KEEP_EXISTING ||
            (ageSecretKey == null && AgeKeyStore.isSupported() &&
                AgeKeyStore.read(context, uuid) ==
                AgeKeyStore.ReadResult.Unreadable)
        if (AgeKeyStore.isSupported() && !keepExistingKey) {
            try {
                AgeKeyStore.put(context, uuid, ageSecretKey)
            } catch (e: Exception) {
                Log.w("Save Age key failed for $uuid: ${e.message}")
            }
        }

        val pending = PendingDao().queryByUUID(uuid)

        // #71: store ciphertext, never the plaintext link. The
        // KEEP_EXISTING sentinel (the stored source could not be
        // decrypted when the profile was read, so the caller is
        // echoing "unchanged") keeps the stored value verbatim —
        // writing anything else would destroy a link we merely
        // failed to read.
        val storedSource = if (source == SourceCrypto.KEEP_EXISTING) {
            pending?.source ?: ImportedDao().queryByUUID(uuid)?.source
                ?: throw FileNotFoundException("profile $uuid not found")
        } else {
            SourceCrypto.encrypt(source)
        }

        if (pending == null) {
            val imported = ImportedDao().queryByUUID(uuid)
                ?: throw FileNotFoundException("profile $uuid not found")

            cloneImportedFiles(uuid)

            PendingDao().insert(
                Pending(
                    uuid = imported.uuid,
                    name = name,
                    type = imported.type,
                    source = storedSource,
                    interval = interval,
                    // #106: editing must not zero the traffic/expiry
                    // display — resolveProfile prefers the pending
                    // row, so zeros here showed until the next
                    // successful update. Carry the imported values
                    // over; the next fetch overwrites them.
                    upload = imported.upload,
                    total = imported.total,
                    download = imported.download,
                    expire = imported.expire,
                    ageSecretKey = if (AgeKeyStore.isSupported()) {
                        null
                    } else {
                        ageSecretKey?.takeIf {
                            it != AgeKeyStore.KEEP_EXISTING
                        }
                    },
                )
            )
        } else {
            // #106: same as above — keep the pending row's traffic
            // values instead of zeroing them on every edit. A zero
            // left by an older build's edit falls back to the
            // imported row's value (genuine-zero trade-off as #51).
            val imported = ImportedDao().queryByUUID(uuid)
            val newPending = pending.copy(
                name = name,
                source = storedSource,
                interval = interval,
                upload = pending.upload.takeIf { it != 0L } ?: imported?.upload ?: 0,
                total = pending.total.takeIf { it != 0L } ?: imported?.total ?: 0,
                download = pending.download.takeIf { it != 0L } ?: imported?.download ?: 0,
                expire = pending.expire.takeIf { it != 0L } ?: imported?.expire ?: 0,
                ageSecretKey = if (AgeKeyStore.isSupported()) {
                    null
                } else {
                    ageSecretKey?.takeIf {
                        it != AgeKeyStore.KEEP_EXISTING
                    }
                },
            )

            PendingDao().update(newPending)
        }
    }

    override suspend fun update(uuid: UUID) {
        scheduleUpdate(uuid, true)
    }

    override suspend fun commit(uuid: UUID, callback: IFetchObserver?): String? {
        val outcome = ProfileProcessor.apply(context, uuid, callback)

        scheduleUpdate(uuid, false)

        return outcome.pruneMessage
    }

    override suspend fun release(uuid: UUID) {
        ProfileProcessor.release(context, uuid)
    }

    override suspend fun delete(uuid: UUID) {
        ImportedDao().queryByUUID(uuid)?.also {
            ProfileReceiver.cancelNext(context, it)
        }

        ProfileProcessor.delete(context, uuid)
    }

    override suspend fun queryByUUID(uuid: UUID): Profile? {
        return resolveProfile(uuid)
    }

    override suspend fun queryAll(): List<Profile> {
        // Two batch queries instead of 2N+2 single-row queries.
        // Order matches the old distinct(imported + pending)
        // walk: imported rows in createdAt order first, then
        // pending-only rows in createdAt order.
        val (importedRows, pendingRows) = withContext(Dispatchers.IO) {
            ImportedDao().queryAll() to PendingDao().queryAll()
        }
        val importedByUuid = importedRows.associateBy { it.uuid }
        val pendingByUuid = pendingRows.associateBy { it.uuid }
        val uuids = (importedRows.map { it.uuid } +
            pendingRows.map { it.uuid }).distinct()

        return uuids.mapNotNull {
            resolveProfile(it, importedByUuid[it], pendingByUuid[it])
        }
    }

    override suspend fun queryActive(): Profile? {
        val active = store.activeProfile ?: return null

        return if (ImportedDao().exists(active)) {
            resolveProfile(active)
        } else {
            null
        }
    }

    override suspend fun setActive(profile: Profile) {
        ProfileProcessor.active(context, profile.uuid)
    }

    private suspend fun resolveProfile(uuid: UUID): Profile? =
        resolveProfile(
            uuid,
            ImportedDao().queryByUUID(uuid),
            PendingDao().queryByUUID(uuid),
        )

    private fun resolveProfile(
        uuid: UUID,
        imported: Imported?,
        pending: Pending?,
    ): Profile? {

        val active = store.activeProfile
        val name = pending?.name ?: imported?.name ?: return null
        val type = pending?.type ?: imported?.type ?: return null
        // #71: the one read path every consumer (edit page,
        // backup export, traffic-history matching by source)
        // goes through — decrypt here so Profile.source is
        // always the plaintext link, or the KEEP_EXISTING
        // sentinel when the ciphertext cannot be read right now.
        val source = SourceCrypto.decrypt(
            pending?.source ?: imported?.source ?: return null
        )
        val interval = pending?.interval ?: imported?.interval ?: return null
        val upload = pending?.upload ?: imported?.upload ?: return null
        val download = pending?.download ?: imported?.download ?: return null
        val total = pending?.total ?: imported?.total ?: return null
        val expire = pending?.expire ?: imported?.expire ?: return null

        return Profile(
            uuid = uuid,
            name = name,
            type = type,
            source = source,
            active = active != null && imported?.uuid == active,
            interval = interval,
            upload = upload,
            download = download,
            total = total,
            expire = expire,
            updatedAt = resolveUpdatedAt(uuid),
            imported = imported != null,
            pending = pending != null,
            ageSecretKey = AgeKeyStore.get(context, uuid)
                // Room fallback: pre-migration value on API 23+ (the
                // move runs async after Room opens), and the permanent
                // home of the key on API 21/22.
                ?: if (pending != null) pending.ageSecretKey else imported?.ageSecretKey,
        )
    }

    private fun resolveUpdatedAt(uuid: UUID): Long {
        return context.pendingDir.resolve(uuid.toString()).directoryLastModified
            ?: context.importedDir.resolve(uuid.toString()).directoryLastModified
            ?: -1
    }

    private fun cloneImportedFiles(source: UUID, target: UUID = source) {
        val s = context.importedDir.resolve(source.toString())
        val t = context.pendingDir.resolve(target.toString())

        if (!s.exists())
            throw FileNotFoundException("profile $source not found")

        t.deleteRecursively()

        s.copyRecursively(t)
    }

    private suspend fun scheduleUpdate(uuid: UUID, startImmediately: Boolean) {
        // #106: updating a profile that was never imported used to
        // return silently — the tap did nothing and said nothing.
        // A manual update now fails loudly (the caller shows it);
        // the post-commit re-arm keeps returning quietly, since the
        // save itself already succeeded by then.
        val imported = ImportedDao().queryByUUID(uuid) ?: run {
            if (startImmediately) {
                throw IllegalStateException(
                    context.getString(R.string.profile_update_not_imported)
                )
            }
            return
        }

        if (startImmediately) {
            ProfileReceiver.schedule(context, imported)
        } else {
            ProfileReceiver.scheduleNext(context, imported)
        }
    }
}
