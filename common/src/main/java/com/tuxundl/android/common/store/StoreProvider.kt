package com.tuxundl.android.common.store

interface StoreProvider {
    fun getInt(key: String, defaultValue: Int): Int
    fun setInt(key: String, value: Int, commit: Boolean = false)

    fun getLong(key: String, defaultValue: Long): Long
    fun setLong(key: String, value: Long, commit: Boolean = false)

    fun getString(key: String, defaultValue: String): String
    fun setString(key: String, value: String, commit: Boolean = false)

    fun getStringSet(key: String, defaultValue: Set<String>): Set<String>
    fun setStringSet(key: String, value: Set<String>, commit: Boolean = false)

    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun setBoolean(key: String, value: Boolean, commit: Boolean = false)
}