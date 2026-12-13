package com.tuxundl.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/**
 * Shared settings rows (1.7.21): extracted from SettingsScreen.kt so
 * the settings home and the More Privacy page render the exact same
 * cards. One implementation, no per-page copies to drift apart.
 */

/** Group heading between settings sections. */
@Composable
internal fun SettingsSectionTitle(text: String, first: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(
            start = 4.dp,
            top = if (first) 0.dp else 12.dp,
        ),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsEntryCard(
    @DrawableRes icon: Int,
    title: String,
    summary: String? = null,
    trailing: @Composable (() -> Unit)? = null,
    enabled: Boolean = true,
    // Lets a page attach a TV initial-focus requester to its
    // first entry; the clickable TuxunCard below already draws
    // the remote focus border while focused.
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (enabled) 1f else 0.45f)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                if (summary != null) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (trailing != null) {
                trailing()
            }
        }
    }
    if (enabled) {
        TuxunCard(onClick = onClick, modifier = modifier.fillMaxWidth()) {
            content()
        }
    } else {
        TuxunCard(modifier = modifier.fillMaxWidth()) {
            content()
        }
    }
}

/** A settings card with a title, a small note and the app-wide switch. */
@Composable
internal fun SettingsSwitchCard(
    @DrawableRes icon: Int,
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    TuxunCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // Remote focus ring (TV), matching the entry
                // cards; never appears under touch input.
                .tvFocusBorder(RoundedCornerShape(TuxunCardCorner))
                // The whole row toggles, not just the switch itself
                // (1.7.21); a disabled row does not respond at all.
                // toggleable(Role.Switch): TalkBack stops once and
                // hears the on/off state; ripple kept as before.
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Switch,
                    indication = ripple(),
                    interactionSource = null,
                    onValueChange = onCheckedChange,
                )
                .alpha(if (enabled) 1f else 0.45f)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Null handler: decorative only, the row owns the toggle.
            TuxunSwitch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
        }
    }
}
