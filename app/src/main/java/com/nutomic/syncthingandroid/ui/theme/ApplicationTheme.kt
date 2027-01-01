package com.nutomic.syncthingandroid.ui.theme

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.PreferenceManager

/** Theme preference values matching `R.array.app_theme_values`. */
const val APP_THEME_FOLLOW_SYSTEM = -1
const val APP_THEME_LIGHT = 1
const val APP_THEME_DARK = 2

/** App theme pref value meaning "AMOLED black". */
const val APP_THEME_AMOLED = 3

private val LIGHT_SCRIM = android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val DARK_SCRIM = android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)

/** Window background tones matching the theme resources, used when the app overrides uiMode. */
private const val WINDOW_BACKGROUND_LIGHT = 0xFFFFFBFE.toInt()
private const val WINDOW_BACKGROUND_DARK = 0xFF1C1B1F.toInt()

/**
 * True while the pure AMOLED theme is active. Surfaces that deliberately keep a
 * container tone in the other themes (cards, code blocks) use this to switch to a
 * pure-black container with only a faint outline instead.
 */
val LocalAmoledTheme = staticCompositionLocalOf { false }

/**
 * Alpha of the faint card outline in the pure AMOLED theme: visible on the black
 * background, but subtle enough to read as a trace rather than a border.
 */
const val AMOLED_CARD_BORDER_ALPHA = 0.4f

/**
 * Observes the app theme preference so in-place switches that do not change
 * the uiMode configuration (e.g. dark -> AMOLED) still recompose.
 */
@Composable
private fun rememberAppThemePref(): Int {
    val context = LocalContext.current
    val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    var pref by remember {
        mutableIntStateOf(
            prefs.getString(Constants.PREF_APP_THEME, "")?.toIntOrNull() ?: APP_THEME_FOLLOW_SYSTEM
        )
    }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
            if (key == Constants.PREF_APP_THEME) {
                pref = sp.getString(Constants.PREF_APP_THEME, "")?.toIntOrNull() ?: APP_THEME_FOLLOW_SYSTEM
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return pref
}

/**
 * AMOLED variant of a dark scheme: pure black background/surface tones.
 *
 * Every card in the app uses [ColorScheme.surfaceContainerLow] as its container,
 * so it is pure black here too - card separation comes from a faint outline drawn
 * by the components (see [LocalAmoledTheme]), not from a tinted container.
 */
private fun ColorScheme.toAmoled(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color.Black,
    surfaceContainer = Color(0xFF0F0F0F),
    surfaceContainerHigh = Color(0xFF151515),
    surfaceContainerHighest = Color(0xFF1C1C1C)
)

@Composable
fun ApplicationTheme(
    content: @Composable () -> Unit
) {
    val appTheme = rememberAppThemePref()
    val isDarkTheme = when (appTheme) {
        APP_THEME_LIGHT -> false
        APP_THEME_DARK, APP_THEME_AMOLED -> true
        else -> isSystemInDarkTheme()
    }
    val context = LocalContext.current
    val activity = remember(context) { context.findComponentActivity() }
    // The platform theme follows uiMode, which may differ from a forced app theme. Repaint
    // the window background once the real theme is known so the area behind Compose does
    // not flash the wrong colour.
    DisposableEffect(activity, appTheme, isDarkTheme) {
        val background = when {
            appTheme == APP_THEME_AMOLED -> android.graphics.Color.BLACK
            isDarkTheme -> WINDOW_BACKGROUND_DARK
            else -> WINDOW_BACKGROUND_LIGHT
        }
        activity?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(background))
        onDispose {}
    }
    DisposableEffect(activity, isDarkTheme) {
        activity?.enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ) { isDarkTheme },
            navigationBarStyle = SystemBarStyle.auto(
                LIGHT_SCRIM,
                DARK_SCRIM,
            ) { isDarkTheme },
        )
        onDispose {}
    }

    val baseScheme =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (isDarkTheme)
                dynamicDarkColorScheme(context)
            else
                dynamicLightColorScheme(context)
        } else {
            if (isDarkTheme)
                darkColorScheme()
            else
                lightColorScheme()
        }
    val colorScheme =
        if (appTheme == APP_THEME_AMOLED && isDarkTheme) baseScheme.toAmoled() else baseScheme
    val isAmoled = appTheme == APP_THEME_AMOLED && isDarkTheme

    CompositionLocalProvider(LocalAmoledTheme provides isAmoled) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(12.dp),
                small = RoundedCornerShape(12.dp),
                medium = RoundedCornerShape(20.dp),
            ),
            typography = Typography().run {
                copy(
                    titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    headlineMedium = headlineMedium.copy(fontWeight = FontWeight.SemiBold),
                )
            },
            content = content
        )
    }
}

private tailrec fun Context.findComponentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}
