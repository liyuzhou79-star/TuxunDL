package com.tuxundl.android.core.model

import android.os.Parcel
import android.os.Parcelable
import com.tuxundl.android.core.util.Parcelizer
import kotlinx.serialization.Serializable

@Serializable
data class FetchStatus(
    val action: Action,
    val args: List<String>,
    val progress: Int,
    val max: Int,
    val subUpload: Long? = null,
    val subDownload: Long? = null,
    val subTotal: Long? = null,
    val subExpire: Long? = null,
    val subUpdateInterval: Long? = null,
) : Parcelable {
    enum class Action {
        FetchConfiguration,
        FetchProviders,
        SubscriptionInfo,
        Verifying,

        /**
         * Bad nodes were skipped during import/update validation
         * (1.7.50); args[0] is the ready-made human summary
         * ("已跳过 N 个无法识别的节点，其余正常导入"). Emitted by
         * the core only after a successful FetchAndValid, never on
         * load, so it cannot re-pop on every start.
         */
        PruneReport,
    }

    override fun describeContents(): Int {
        return 0
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), dest, this)
    }

    companion object CREATOR : Parcelable.Creator<FetchStatus> {
        override fun createFromParcel(parcel: Parcel): FetchStatus {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<FetchStatus?> {
            return arrayOfNulls(size)
        }
    }
}
