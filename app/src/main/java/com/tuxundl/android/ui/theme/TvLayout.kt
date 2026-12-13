package com.tuxundl.android.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.tuxundl.android.BuildConfig

/**
 * Large-screen content wrapper (TV 1.0.0).
 *
 * Applied once at the theme root (see TuxunDLTheme), so every screen
 * that renders inside the theme gets the same treatment without any
 * per-page layout change:
 *
 * - On the TV build, or on any window wider than the content cap
 *   plus its safety margins, the content column is capped at
 *   [TvContentMaxWidth] and centred, with [TvOverscanMargin] of
 *   horizontal safe area on each side so nothing interactive sits
 *   in the strip a TV may crop (overscan). The theme background
 *   fills the whole window behind the column, so the sides never
 *   show a bare edge.
 * - On a phone-width window the wrapper is a pass-through: content
 *   is composed exactly as before, with no extra layout node, so
 *   the phone UI is unchanged.
 *
 * Dialogs, dropdowns and bottom sheets live in their own windows
 * and are not constrained by this wrapper.
 */
private val TvContentMaxWidth = 840.dp
private val TvOverscanMargin = 48.dp

@Composable
fun TvContentWrapper(content: @Composable () -> Unit) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    // 840 (cap) + 48 x 2 (margins): below this the cap could only
    // shrink the column, so wide-but-not-huge windows keep the
    // full-width layout. The TV build always applies the margins,
    // even on a narrower TV panel, for the overscan safe area.
    val wideEnough = screenWidthDp > 936
    if (!BuildConfig.IS_TV && !wideEnough) {
        content()
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxHeight()
                .padding(horizontal = TvOverscanMargin)
                .widthIn(max = TvContentMaxWidth)
                .fillMaxWidth(),
        ) {
            content()
        }
    }
}
