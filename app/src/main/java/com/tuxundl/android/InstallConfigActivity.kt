package com.tuxundl.android

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.common.util.setUUID
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.ui.overscrollVerticalScroll
import com.tuxundl.android.util.AppLock
import com.tuxundl.android.util.AppLockManager
import com.tuxundl.android.util.ImportLink
import com.tuxundl.android.util.createProfileFromImportLink
import com.tuxundl.android.util.parseImportLink
import com.tuxundl.android.util.withProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import com.tuxundl.android.design.R as DesignR

/**
 * clash://install-config entry (1.7.26, audit #14), split out of
 * [ExternalControlActivity] so the start/stop/toggle actions can
 * sit behind a signature permission while subscription links stay
 * openable from a browser.
 *
 * Opening a link creates nothing: a confirmation dialog shows the
 * full subscription address and name exactly as the link carries
 * them, and the profile is only created when the user confirms.
 * While the app lock is engaged the link is refused outright, with
 * no dialog.
 */
class InstallConfigActivity : ComponentActivity(), CoroutineScope by MainScope() {

    // Same in-app language wrap as AppLockActivity, so the dialog
    // speaks the language the user picked for the app.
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

    override fun onDestroy() {
        // The delegated MainScope outlives the activity unless
        // cancelled: a confirm tap's create/patch work must not
        // keep running (and then start PropertiesActivity) after
        // the dialog activity is gone.
        cancel()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uri = intent.data ?: return finish()
        val url = uri.getQueryParameter("url") ?: return finish()

        val uiStore = UiStore(this)

        if (AppLock.isConfigured(uiStore) && AppLockManager.locked) {
            Toast.makeText(
                this,
                R.string.external_control_locked,
                Toast.LENGTH_LONG,
            ).show()
            return finish()
        }

        if (AppLock.secureFlagEnabled(uiStore)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        val linkName = uri.getQueryParameter("name")
        val name = linkName ?: getString(DesignR.string.new_profile)
        val type = when (uri.getQueryParameter("type")?.lowercase(Locale.getDefault())) {
            "file" -> Profile.Type.File
            else -> Profile.Type.Url
        }
        val parsedInterval = uri.getQueryParameter("update-interval")?.toLongOrNull() ?: 0L
        val updateInterval = if (parsedInterval > 0) parsedInterval.coerceAtLeast(15L) else 0L
        val intervalMs = java.util.concurrent.TimeUnit.MINUTES.toMillis(updateInterval)

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(
                darkTheme = darkTheme,
                palette = uiStore.themePalette,
                customSeed = customSeedColor(uiStore),
                animStyle = uiStore.animationStyle,
            ) {
                var creating by remember { mutableStateOf(false) }

                AlertDialog(
                    onDismissRequest = { if (!creating) finish() },
                    title = {
                        Text(
                            text = stringResource(
                                R.string.install_config_confirm_title,
                            ),
                        )
                    },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 420.dp)
                                .overscrollVerticalScroll(),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.install_config_confirm_body,
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = stringResource(
                                    R.string.install_config_name_label,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            SelectionContainer {
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(
                                    R.string.install_config_url_label,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            SelectionContainer {
                                Text(
                                    text = url,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = !creating,
                            onClick = {
                                creating = true
                                launch {
                                    // 1.7.50: the carried address
                                    // is classified like scan/paste
                                    // text — a node link inside the
                                    // deep link becomes a File
                                    // profile instead of dying on
                                    // the scheme check at save, and
                                    // a nested deep link unpacks to
                                    // its real address. Anything
                                    // else keeps the old flow.
                                    val link = parseImportLink(url)
                                    val uuid = if (link is ImportLink.Nodes) {
                                        createProfileFromImportLink(
                                            link,
                                            linkName,
                                        )
                                    } else {
                                        val source =
                                            (link as? ImportLink.Subscription)
                                                ?.url ?: url
                                        withProfile {
                                            create(type, name).also {
                                                patch(
                                                    it,
                                                    name,
                                                    source,
                                                    intervalMs,
                                                    null,
                                                )
                                            }
                                        }
                                    }
                                    startActivity(
                                        PropertiesActivity::class.intent.setUUID(uuid),
                                    )
                                    finish()
                                }
                            },
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.install_config_confirm,
                                ),
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(
                            enabled = !creating,
                            onClick = { finish() },
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.install_config_cancel,
                                ),
                            )
                        }
                    },
                )
            }
        }
    }
}
