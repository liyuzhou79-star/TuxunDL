package com.tuxundl.android.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Typography

val Typography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
)

/**
 * TV type scale (TV 1.0.0): every style of the phone [Typography]
 * scaled up by one step (x1.2, font size and line height alike) so
 * text stays readable from across the room. Derived from the phone
 * scale style by style — including the Material 3 default styles
 * the phone scale does not override — so the two can never drift
 * apart in family, weight or letter spacing. Only the TV build
 * selects this (see TuxunDLTheme); the phone scale is untouched.
 */
private fun TextStyle.scaledForTv(): TextStyle = copy(
    fontSize = fontSize * 1.2f,
    lineHeight = if (lineHeight.isSpecified) lineHeight * 1.2f else lineHeight,
)

val TvTypography = Typography(
    displayLarge = Typography.displayLarge.scaledForTv(),
    displayMedium = Typography.displayMedium.scaledForTv(),
    displaySmall = Typography.displaySmall.scaledForTv(),
    headlineLarge = Typography.headlineLarge.scaledForTv(),
    headlineMedium = Typography.headlineMedium.scaledForTv(),
    headlineSmall = Typography.headlineSmall.scaledForTv(),
    titleLarge = Typography.titleLarge.scaledForTv(),
    titleMedium = Typography.titleMedium.scaledForTv(),
    titleSmall = Typography.titleSmall.scaledForTv(),
    bodyLarge = Typography.bodyLarge.scaledForTv(),
    bodyMedium = Typography.bodyMedium.scaledForTv(),
    bodySmall = Typography.bodySmall.scaledForTv(),
    labelLarge = Typography.labelLarge.scaledForTv(),
    labelMedium = Typography.labelMedium.scaledForTv(),
    labelSmall = Typography.labelSmall.scaledForTv(),
)
