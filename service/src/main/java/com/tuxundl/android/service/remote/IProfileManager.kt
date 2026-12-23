package com.tuxundl.android.service.remote

import com.tuxundl.android.service.model.Profile
import com.github.kr328.kaidl.BinderInterface
import java.util.*

@BinderInterface
interface IProfileManager {
    suspend fun create(type: Profile.Type, name: String, source: String = "", ageSecretKey: String? = null): UUID
    suspend fun clone(uuid: UUID): UUID
    /**
     * Fetch + validate + import the pending profile. Returns the
     * prune summary when bad nodes were skipped (1.7.50), null
     * when everything imported cleanly; the caller shows it.
     */
    suspend fun commit(uuid: UUID, callback: IFetchObserver? = null): String?
    suspend fun release(uuid: UUID)
    suspend fun delete(uuid: UUID)
    suspend fun patch(uuid: UUID, name: String, source: String, interval: Long, ageSecretKey: String?)
    suspend fun update(uuid: UUID)
    suspend fun queryByUUID(uuid: UUID): Profile?
    suspend fun queryAll(): List<Profile>
    suspend fun queryActive(): Profile?
    suspend fun setActive(profile: Profile)
}
