package com.tuxundl.android.common.util

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * Wrap this context in the in-app language [tag] (1.7.29 #100),
 * mirroring MainApplication.applyAppLanguage: the :background
 * process wraps its Application context once at process start, so
 * after the user switches language in settings the foreground
 * service would keep posting its notification in the old language
 * until the process restarts. Rebuilding the notification strings
 * through a freshly wrapped context is what makes the switch take
 * effect without a restart. An empty tag means "follow the system",
 * so the system locale is applied explicitly — returning this
 * context as-is would keep whatever language it was wrapped in at
 * process start.
 */
fun Context.withAppLanguage(tag: String): Context {
    val locale = if (tag.isEmpty()) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Resources.getSystem().configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            Resources.getSystem().configuration.locale
        }
    } else {
        Locale.forLanguageTag(tag)
    }

    val config = Configuration(resources.configuration)
    config.setLocale(locale)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        config.setLocales(LocaleList(locale))
    }

    return createConfigurationContext(config)
}
