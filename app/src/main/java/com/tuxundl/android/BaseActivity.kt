package com.tuxundl.android

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.View
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.getSystemService
import com.tuxundl.android.common.compat.isAllowForceDarkCompat
import com.tuxundl.android.common.compat.isLightNavigationBarCompat
import com.tuxundl.android.common.compat.isLightStatusBarsCompat
import com.tuxundl.android.common.compat.isSystemBarsTranslucentCompat
import com.tuxundl.android.core.bridge.ClashException
import com.tuxundl.android.design.Design
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.design.ui.DayNight
import com.tuxundl.android.design.util.resolveThemedBoolean
import com.tuxundl.android.design.util.resolveThemedColor
import com.tuxundl.android.design.util.showExceptionToast
import com.tuxundl.android.remote.Broadcasts
import com.tuxundl.android.remote.Remote
import com.tuxundl.android.util.ActivityResultLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.Locale
import java.util.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import com.tuxundl.android.design.R

abstract class BaseActivity<D : Design<*>> : AppCompatActivity(),
    CoroutineScope by MainScope(),
    Broadcasts.Observer {
    
    protected val uiStore by lazy { UiStore(this) }
    protected val events = Channel<Event>(Channel.UNLIMITED)
    protected var activityStarted: Boolean = false
    protected val clashRunning: Boolean
        get() = Remote.broadcasts.clashRunning
    protected var design: D? = null
        set(value) {
            field = value
            if (value != null) {
                setContentView(value.root)
            } else {
                setContentView(View(this))
            }
        }

    private var defer: suspend () -> Unit = {}
    private var deferRunning = false

    /**
     * #86: appearance/language signature captured at creation.
     * Changing theme, palette, animation style or language used to
     * recreate every created activity at once, destroying unsaved
     * input on background pages. Now only the resumed page
     * recreates immediately; a background page notices the changed
     * signature in onResume and recreates itself then, before the
     * user can interact with stale theme/language resources.
     * Language needs the recreate (resources are wrapped in
     * attachBaseContext), so it is part of the signature rather
     * than refreshed in place.
     */
    private var activityResumed = false
    private var forceRecreate = false
    private var appearanceSignature: List<Any?>? = null

    private fun currentAppearanceSignature(): List<Any?> = listOf(
        uiStore.darkMode,
        uiStore.themePalette,
        uiStore.customThemeColor,
        uiStore.animationStyle,
        uiStore.appLanguage,
        resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK,
    )

    override fun recreate() {
        if (activityResumed || forceRecreate) {
            forceRecreate = false
            super.recreate()
        }
        // Background page: deferred. onResume compares the
        // appearance signature and recreates then if it changed;
        // if nothing appearance-related changed, the page keeps
        // its state instead of being rebuilt for nothing.
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true

        val signature = currentAppearanceSignature()
        if (appearanceSignature != null &&
            signature != appearanceSignature &&
            !isFinishing
        ) {
            forceRecreate = true
            recreate()
        }
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    private val nextRequestKey = AtomicInteger(0)
    private var dayNight: DayNight = DayNight.Day

    /**
     * Apply the in-app language override (UiStore.appLanguage) before
     * any resources are read. The pinned appcompat (1.4.2) predates
     * AppCompatDelegate.setApplicationLocales, so the override is a
     * plain configuration context wrap — it covers both the Compose
     * screens and the view-based designs, since everything reads its
     * resources through the activity.
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(applyAppLanguage(newBase))
    }

    private fun applyAppLanguage(base: Context): Context {
        val tag = UiStore(base).appLanguage

        if (tag.isEmpty()) return base

        val locale = Locale.forLanguageTag(tag)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocales(LocaleList(locale))
        }

        return base.createConfigurationContext(config)
    }

    protected abstract suspend fun main()

    fun defer(operation: suspend () -> Unit) {
        this.defer = operation
    }

    suspend fun <I, O> startActivityForResult(
        contracts: ActivityResultContract<I, O>,
        input: I,
    ): O = withContext(Dispatchers.Main) {
        val requestKey = nextRequestKey.getAndIncrement().toString()

        ActivityResultLifecycle().use { lifecycle, start ->
            suspendCoroutine { c ->
                activityResultRegistry.register(requestKey, lifecycle, contracts) {
                    c.resume(it)
                }.apply { start() }.launch(input)
            }
        }
    }

    suspend fun setContentDesign(design: D) {
        suspendCoroutine<Unit> {
            window.decorView.post {
                this.design = design
                it.resume(Unit)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appearanceSignature = currentAppearanceSignature()
        applyDayNight()

        // Apply excludeFromRecents setting to all app tasks. The
        // service lookup is best-effort: if ActivityManager is
        // unavailable, skip the recents tweak instead of crashing
        // every activity at startup.
        runCatching {
            getSystemService<ActivityManager>()?.appTasks?.forEach { task ->
                task.setExcludeFromRecents(uiStore.hideFromRecents)
            }
        }

        launch {
            main()
        }
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        Remote.broadcasts.addObserver(this)
        events.trySend(Event.ActivityStart)
    }

    override fun onStop() {
        super.onStop()
        activityStarted = false
        Remote.broadcasts.removeObserver(this)
        events.trySend(Event.ActivityStop)
    }

    override fun onDestroy() {
        design?.cancel()
        cancel()
        super.onDestroy()
    }

    override fun finish() {
        if (deferRunning) return
        deferRunning = true

        launch {
            try {
                defer()
            } finally {
                withContext(NonCancellable) {
                    super.finish()
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        if (queryDayNight(newConfig) != dayNight) {
            // #86: only this page, and only while it is the visible
            // one. Background pages pick the change up through the
            // appearance-signature check in onResume.
            recreate()
        }
    }

    open fun shouldDisplayHomeAsUpEnabled(): Boolean {
        return true
    }

    override fun onSupportNavigateUp(): Boolean {
        this.onBackPressed()
        return true
    }

    override fun onProfileChanged() {
        events.trySend(Event.ProfileChanged)
    }

    override fun onProfileUpdateCompleted(uuid: UUID?, pruneMessage: String?) {
        events.trySend(Event.ProfileUpdateCompleted)
    }

    override fun onProfileUpdateFailed(uuid: UUID?, reason: String?) {
        events.trySend(Event.ProfileUpdateFailed)
    }

    override fun onProfileLoaded() {
        events.trySend(Event.ProfileLoaded)
    }

    override fun onProfileLoadFailed(reason: String?) {
        // A reload that failed keeps the old config running (#7); the
        // user still needs to know this change did not take effect.
        if (reason != null && activityStarted) {
            launch {
                design?.showExceptionToast(ClashException(reason))
            }
        }
    }

    override fun onServiceRecreated() {
        events.trySend(Event.ServiceRecreated)
    }

    override fun onStarting() {
        events.trySend(Event.ClashStarting)
    }

    override fun onStarted() {
        events.trySend(Event.ClashStart)
    }

    override fun onStopped(cause: String?) {
        events.trySend(Event.ClashStop)

        if (cause != null && activityStarted) {
            launch {
                design?.showExceptionToast(ClashException(cause))
            }
        }
    }

    private fun queryDayNight(config: Configuration = resources.configuration): DayNight {
        return when (uiStore.darkMode) {
            DarkMode.Auto -> if (config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) DayNight.Night else DayNight.Day
            DarkMode.ForceLight -> DayNight.Day
            DarkMode.ForceDark -> DayNight.Night
        }
    }

    private fun applyDayNight(config: Configuration = resources.configuration) {
        val dayNight = queryDayNight(config)
        when (dayNight) {
            DayNight.Night -> theme.applyStyle(R.style.AppThemeDark, true)
            DayNight.Day -> theme.applyStyle(R.style.AppThemeLight, true)
        }

        window.isAllowForceDarkCompat = false
        window.isSystemBarsTranslucentCompat = true
        
        window.statusBarColor = resolveThemedColor(android.R.attr.statusBarColor)
        window.navigationBarColor = resolveThemedColor(android.R.attr.navigationBarColor)

        if (Build.VERSION.SDK_INT >= 23) {
            window.isLightStatusBarsCompat = resolveThemedBoolean(android.R.attr.windowLightStatusBar)
        }

        if (Build.VERSION.SDK_INT >= 27) {
            window.isLightNavigationBarCompat = resolveThemedBoolean(android.R.attr.windowLightNavigationBar)
        }

        this.dayNight = dayNight
    }

    enum class Event {
        ServiceRecreated,
        ActivityStart,
        ActivityStop,
        ClashStop,
        ClashStart,
        ClashStarting,
        ProfileLoaded,
        ProfileChanged,
        ProfileUpdateCompleted,
        ProfileUpdateFailed,
    }
}
