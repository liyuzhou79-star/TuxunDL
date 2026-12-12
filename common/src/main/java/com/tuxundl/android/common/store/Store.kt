package com.tuxundl.android.common.store

import kotlin.reflect.KProperty

/**
 * Property delegates over [StoreProvider]. [commit] on a delegate
 * makes writes synchronous (SharedPreferences.commit) instead of
 * apply(): use it for values that must survive the process being
 * killed immediately after the user sets them (recovery code, app
 * lock). It does NOT make a preferences file safe to write from
 * two processes — each process caches the whole file and a write
 * serializes that process's whole map, clobbering keys another
 * process wrote since. Keep every file single-writer-process
 * (1.7.31: widget rates moved out of UiStore for exactly this).
 */
class Store(val provider: StoreProvider) {
    interface Delegate<T> {
        operator fun getValue(thisRef: Any?, property: KProperty<*>): T
        operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T)
    }

    fun int(key: String, defaultValue: Int, commit: Boolean = false): Delegate<Int> {
        return object : Delegate<Int> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): Int {
                return provider.getInt(key, defaultValue)
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) {
                provider.setInt(key, value, commit)
            }
        }
    }

    fun long(key: String, defaultValue: Long, commit: Boolean = false): Delegate<Long> {
        return object : Delegate<Long> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): Long {
                return provider.getLong(key, defaultValue)
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Long) {
                provider.setLong(key, value, commit)
            }
        }
    }

    fun string(key: String, defaultValue: String, commit: Boolean = false): Delegate<String> {
        return object : Delegate<String> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): String {
                return provider.getString(key, defaultValue)
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) {
                provider.setString(key, value, commit)
            }
        }
    }

    fun stringSet(key: String, defaultValue: Set<String>, commit: Boolean = false): Delegate<Set<String>> {
        return object : Delegate<Set<String>> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): Set<String> {
                return provider.getStringSet(key, defaultValue)
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Set<String>) {
                provider.setStringSet(key, value, commit)
            }
        }
    }

    fun boolean(key: String, defaultValue: Boolean, commit: Boolean = false): Delegate<Boolean> {
        return object : Delegate<Boolean> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): Boolean {
                return provider.getBoolean(key, defaultValue)
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
                provider.setBoolean(key, value, commit)
            }
        }
    }

    fun <T : Enum<T>> enum(key: String, defaultValue: T, values: Array<T>, commit: Boolean = false): Delegate<T> {
        return object : Delegate<T> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): T {
                val name = provider.getString(key, defaultValue.name)

                return values.find { name == it.name } ?: defaultValue
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
                provider.setString(key, value.name, commit)
            }
        }
    }

    fun <T> typedString(key: String, from: (String) -> T?, to: (T?) -> String, commit: Boolean = false): Delegate<T?> {
        return object : Delegate<T?> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): T? {
                val value = provider.getString(key, to(null))

                return from(value)
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: T?) {
                provider.setString(key, to(value), commit)
            }
        }
    }
}