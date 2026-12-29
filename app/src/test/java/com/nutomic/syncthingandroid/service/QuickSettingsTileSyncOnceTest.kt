package com.nutomic.syncthingandroid.service

import android.Manifest
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.test.core.app.ApplicationProvider
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.util.JobUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowService

// Robolectric 4.16's ShadowTileService lacks the ShadowService base needed by Service.onDestroy.
@Implements(TileService::class)
class ShadowTileWithLifecycle : ShadowService() {
    private val tile = Shadow.newInstanceOf(Tile::class.java)

    @Implementation
    fun getQsTile(): Tile = tile
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SyncthingApp::class, shadows = [ShadowTileWithLifecycle::class])
class QuickSettingsTileSyncOnceTest {
    private val app get() = ApplicationProvider.getApplicationContext<SyncthingApp>()

    @Test
    fun listeningIsPassiveAndClickStartsOnlyTheExplicitAction() {
        val controller = Robolectric.buildService(QuickSettingsTileSyncOnce::class.java).create()
        val tile = controller.get()
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        checkNotNull(tile.qsTile).state = Tile.STATE_ACTIVE
        tile.onStartListening()
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile?.state)
        tile.onStopListening()
        tile.onStartListening()
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(SyncthingService.isRunning)
        tile.onClick()
        val intent = checkNotNull(shadowOf(app).nextStartedService)
        assertEquals(SyncthingService.ACTION_SYNC_ONCE, intent.action)
        assertEquals(SyncthingService::class.java.name, intent.component?.className)
        assertNull(shadowOf(app).nextStartedService)
        controller.destroy()
    }

    @Test
    fun denialIsCoalescedAndForceStopOrMissingStorageNeverDefers() {
        val denied = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent): ComponentName? =
                throw IllegalStateException("Background start denied")
        }
        val runtime = JobUtils.runtime(app)
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        requestSyncOnce(denied)
        assertFalse(runtime.contains(JobUtils.ONCE))
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        app.preferences.edit()
            .putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_FORCE_STOP).apply()
        requestSyncOnce(denied)
        assertFalse(runtime.contains(JobUtils.ONCE))
        app.preferences.edit().remove(Constants.PREF_BTNSTATE_FORCE_START_STOP).apply()
        repeat(3) { requestSyncOnce(denied) }
        assertTrue(runtime.getBoolean(JobUtils.ONCE, false))
        assertNull(shadowOf(app).nextStartedService)
    }
}
