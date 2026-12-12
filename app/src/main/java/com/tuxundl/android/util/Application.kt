package com.tuxundl.android.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import java.io.File
import java.util.zip.ZipFile

object ApplicationObserver {
    private val lock = Any()
    private val _createdActivities: MutableSet<Activity> = mutableSetOf()
    private val _visibleActivities: MutableSet<Activity> = mutableSetOf()
    private val visibleListeners: MutableList<(Boolean) -> Unit> = mutableListOf()
    private val attachedApplications: MutableSet<Application> = mutableSetOf()

    private var appVisible = false

    /** Snapshot copy: callers may iterate while activities come and go. */
    val createdActivities: Set<Activity>
        get() = synchronized(lock) { _createdActivities.toSet() }

    /**
     * Records a visibility change under [lock] and returns the new
     * value when it flipped (listeners to notify), or null when
     * nothing changed. Notification happens outside the lock so a
     * listener may safely call back into this observer.
     */
    private fun updateVisibleLocked(): Boolean? {
        val visible = _visibleActivities.isNotEmpty()

        if (visible == appVisible) return null

        appVisible = visible

        return visible
    }

    private fun notifyVisibleChanged(visible: Boolean?) {
        if (visible == null) return

        val listeners = synchronized(lock) { visibleListeners.toList() }

        listeners.forEach { it(visible) }
    }

    private val activityObserver = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            synchronized(lock) {
                _createdActivities.add(activity)
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            val changed = synchronized(lock) {
                _createdActivities.remove(activity)
                _visibleActivities.remove(activity)
                updateVisibleLocked()
            }

            notifyVisibleChanged(changed)
        }

        override fun onActivityStarted(activity: Activity) {
            val changed = synchronized(lock) {
                _visibleActivities.add(activity)
                updateVisibleLocked()
            }

            notifyVisibleChanged(changed)
        }

        override fun onActivityStopped(activity: Activity) {
            val changed = synchronized(lock) {
                _visibleActivities.remove(activity)
                updateVisibleLocked()
            }

            notifyVisibleChanged(changed)
        }

        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }

    /**
     * Registers a visibility listener. Multiple listeners are all
     * notified (multicast); registering the same instance twice is
     * a no-op.
     */
    fun onVisibleChanged(visibleChanged: (Boolean) -> Unit) {
        synchronized(lock) {
            if (visibleChanged !in visibleListeners)
                visibleListeners.add(visibleChanged)
        }
    }

    /** Attaching the same [Application] twice registers callbacks once. */
    fun attach(application: Application) {
        val firstAttach = synchronized(lock) {
            attachedApplications.add(application)
        }

        if (firstAttach)
            application.registerActivityLifecycleCallbacks(activityObserver)
    }
}

fun Context.verifyApk(): Boolean {
    return try {
        val info = applicationInfo

        // Base APK plus every split: with split installs the native
        // library may live in the base package, so checking only
        // the splits would wrongly report a broken install.
        val sources = (listOfNotNull(info.sourceDir) +
            info.splitSourceDirs.orEmpty().toList()).distinct()

        if (sources.isEmpty()) return false

        val regexNativeLibrary = Regex("lib/(\\S+)/libclash.so")
        val availableAbi = Build.SUPPORTED_ABIS.toSet()
        val apkAbi = sources
            .filter { File(it).exists() }
            .flatMap { source ->
                // ZipFile.use: the file descriptor is released even
                // when an entry scan throws. One unreadable split
                // must not hide the ABIs found in the others.
                runCatching {
                    ZipFile(source).use { zip ->
                        zip.entries().asSequence()
                            .mapNotNull { regexNativeLibrary.matchEntire(it.name) }
                            .mapNotNull { it.groups[1]?.value }
                            .toList()
                    }
                }.getOrElse { emptyList() }
            }
            .toSet()

        availableAbi.intersect(apkAbi).isNotEmpty()
    } catch (e: Exception) {
        false
    }
}
