package com.tuxundl.android.design.model

/**
 * One row of the access-control app list. The icon is deliberately
 * not stored here: loading every installed app's Drawable up front
 * kept all of them resident for as long as the page was open.
 * Rows load their icon lazily through
 * [com.tuxundl.android.design.util.AppIconCache] (bounded LRU).
 */
data class AppInfo(
    val packageName: String,
    val label: String,
    val installTime: Long,
    val updateDate: Long,
)
