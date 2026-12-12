package com.tuxundl.android.service.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import com.tuxundl.android.common.Global
import com.tuxundl.android.service.data.migrations.LEGACY_MIGRATION
import com.tuxundl.android.service.data.migrations.MIGRATIONS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.lang.ref.SoftReference
import androidx.room.Database as DB

@DB(
    version = 3,
    entities = [Imported::class, Pending::class, Selection::class],
    exportSchema = false,
)
abstract class Database : RoomDatabase() {
    abstract fun openImportedDao(): ImportedDao
    abstract fun openPendingDao(): PendingDao
    abstract fun openSelectionProxyDao(): SelectionDao

    companion object {
        val database: Database
            @Synchronized get() {
                return softDatabase.get() ?: open(Global.application).apply {
                    softDatabase = SoftReference(this)
                }
            }

        private var softDatabase: SoftReference<Database?> = SoftReference(null)

        private fun open(context: Context): Database {
            return Room.databaseBuilder(
                context.applicationContext,
                Database::class.java,
                "profiles"
            ).addMigrations(*MIGRATIONS).build()
        }

        init {
            Global.launch(Dispatchers.IO) {
                LEGACY_MIGRATION(Global.application)

                // #21: move Age keys from the Room columns into the
                // encrypted store, once, after Room is open. This is
                // the single choke point: it fires in whatever process
                // first touches the database (service, profile worker,
                // document provider), so the move cannot be skipped by
                // entering through a path that never builds a
                // ProfileManager.
                AgeKeyMigration.run(Global.application)

                // #71: encrypt any plaintext subscription source
                // still in the Room columns (pre-#71 rows, or a
                // write that degraded while the Keystore was
                // unavailable). Same choke point and reasoning as
                // the Age move above; the sweep is idempotent and
                // reruns every launch, so a failure here only
                // defers encryption to the next launch.
                SourceMigration.run()
            }
        }
    }
}
