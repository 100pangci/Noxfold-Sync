package com.nutomic.syncthingandroid.ui.screens.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SmartParameter
import com.nutomic.syncthingandroid.service.SmartPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import me.zhanghai.compose.preference.MapPreferences
import me.zhanghai.compose.preference.Preferences
import me.zhanghai.compose.preference.ProvidePreferenceLocals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SyncthingApp::class, qualifiers = "w900dp-h1280dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SmartSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun smartOptionsAreOptInAndRestoringValuesPreservesTheFixedSchedule() {
        val app = ApplicationProvider.getApplicationContext<SyncthingApp>()
        val navigator = mock<Navigator<SettingsRoute>>()
        val fixed = mapOf(
            Constants.PREF_RUN_ON_TIME_SCHEDULE to true,
            Constants.PREF_SYNC_DURATION_MINUTES to "12",
            Constants.PREF_SLEEP_INTERVAL_MINUTES to "80",
        )
        val edited = SmartParameter.entries.associate { it.key to it.range.last }
        val prefs = MutableStateFlow<Preferences>(MapPreferences(fixed + edited))
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsNavigator provides navigator) {
                    ProvidePreferenceLocals(flow = prefs) { SettingsRunConditionsScreen() }
                }
            }
        }
        fun node(id: Int) = compose.onNodeWithText(app.getString(id))
        node(R.string.smart_once).assertDoesNotExist()
        node(R.string.smart_title).performClick()
        node(R.string.smart_once).assertIsDisplayed()
        node(R.string.smart_wifi).assertIsNotEnabled()
        node(R.string.smart_restore).assertDoesNotExist()
        node(R.string.category_advanced).performClick()
        node(R.string.smart_restore).performClick()
        compose.runOnIdle {
            val current = prefs.value.asMap()
            assertTrue(SmartPreferences.from(current).enabled)
            for (parameter in SmartParameter.entries) {
                assertEquals(parameter.default, current[parameter.key])
            }
        }
        node(R.string.smart_title).performClick()
        node(R.string.smart_once).assertDoesNotExist()
        compose.runOnIdle {
            val current = prefs.value.asMap()
            assertEquals(SmartPreferences(), SmartPreferences.from(current))
            for ((key, value) in fixed) assertEquals(value, current[key])
        }
    }
}
