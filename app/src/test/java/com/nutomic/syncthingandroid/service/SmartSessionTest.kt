package com.nutomic.syncthingandroid.service

import android.Manifest
import com.nutomic.syncthingandroid.model.Config as ApiConfig
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.model.Event
import com.nutomic.syncthingandroid.util.json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import android.app.job.JobScheduler
import android.content.Intent
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.util.JobUtils
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Use the real Android monitor, timers, XML scope and backup store with a controllable core. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SyncthingApp::class, shadows = [ShadowContentResolverWithSyncObserver::class])
class SmartSessionTest {
    private val app: SyncthingApp = ApplicationProvider.getApplicationContext()
    private val controller = Robolectric.buildService(SyncthingService::class.java)
    private val service get() = controller.get()
    private val main = shadowOf(Looper.getMainLooper())
    private val prefs = app.preferences
    private val decisions = mutableListOf<Boolean>()
    private lateinit var monitor: RunConditionMonitor
    private var samples = 0

    @Before fun setup() {
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE,
            "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app.getSystemService(ConnectivityManager::class.java)!!).setActiveNetworkInfo(null)
        prefs.edit().clear().putString(Constants.PREF_LOCAL_DEVICE_ID, "local")
            .putBoolean(SmartPreferences.ENABLED, true)
            .putBoolean(Constants.PREF_RUN_IN_FLIGHT_MODE, true).commit()
        JobUtils.runtime(app).edit().clear().commit()
        battery(80)
        Constants.getConfigFile(app).writeText("""
            <configuration version="37">
              <folder id="a" path="/fixture" type="sendreceive" fsWatcherEnabled="false">
                <device id="peer"/>
              </folder>
              <device id="peer"><address>dynamic</address></device>
              <gui enabled="true" tls="true"><address>127.0.0.1:8384</address><apikey>test</apikey></gui>
              <options><listenAddress>tcp://:22000</listenAddress></options>
            </configuration>
        """.trimIndent())
        controller.create()
        monitor = RunConditionMonitor(service,
            object : RunConditionMonitor.OnShouldRunChangedListener {
                override fun onShouldRunDecisionChanged(shouldRun: Boolean) {
                    decisions.add(shouldRun)
                    state(if (shouldRun) SyncthingService.State.STARTING else SyncthingService.State.DISABLED)
                    if (!shouldRun) ReflectionHelpers.setField(service, "api", null)
                }
            },
            object : RunConditionMonitor.OnSyncPreconditionChangedListener {
                override fun onSyncPreconditionChanged(runConditionMonitor: RunConditionMonitor) = Unit
            })
    }

    private fun state(state: SyncthingService.State) = ReflectionHelpers.setField(service, "currentState", state)
    private fun battery(level: Int) {
        app.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, level)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING))
    }

    @After fun cleanup() {
        if (::monitor.isInitialized) monitor.shutdown()
        ReflectionHelpers.setField(service, "api", null)
        controller.destroy()
        JobUtils.cancelAllScheduledJobs(app)
    }

    private fun awaitIo(done: () -> Boolean) {
        // XML parsing and the SAF barrier use real IO. Never wait on wall time for policy timers.
        repeat(300) {
            main.idleFor(Duration.ofMillis(5))
            if (done()) return
            Thread.sleep(10)
        }
        error("no handoff, decisions=$decisions observations=$samples reason=${monitor.getRunDecisionExplanation()}")
    }

    private fun confirming() =
        ReflectionHelpers.getField<SmartPolicy>(monitor.smart!!, "policy").confirming

    private fun ready(): RestApi {
        val api = mock<RestApi>()
        runBlocking {
            whenever(api.smartProbe()).thenAnswer {
                samples++
                SmartEvidence(SmartEvidence.State.COMPLETE)
            }
        }
        whenever(api.folders).thenReturn(emptyList())
        whenever(api.getDevices(false)).thenReturn(emptyList())
        ReflectionHelpers.setField(service, "api", api)
        state(SyncthingService.State.ACTIVE)
        monitor.smart!!.ready(api)
        return api
    }

    @Test fun repeatedRequestsMergeAndNewWorkAt59SecondsCancelsOldStop() {
        repeat(5) { monitor.requestOnce() }
        awaitIo { decisions == listOf(true) }
        ready()
        awaitIo { samples > 0 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(59))
        monitor.smart!!.change()
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(true), decisions)
        awaitIo { samples >= 2 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(61))
        awaitIo { decisions.lastOrNull() == false }
        assertEquals(listOf(true, false), decisions)
        assertFalse(JobUtils.runtime(app).getBoolean("pending", true))
        assertEquals(listOf(JobUtils.SMART), app.getSystemService(JobScheduler::class.java)!!.allPendingJobs.map { it.id })
    }

    @Test fun forceStopDuringStartupRejectsLateReadyAndManualWake() {
        monitor.requestOnce()
        awaitIo { decisions.isNotEmpty() }
        prefs.edit().putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_FORCE_STOP).commit()
        monitor.smart!!.ready(mock())
        monitor.requestOnce()
        main.idleFor(Duration.ofMinutes(20))
        assertEquals(listOf(true, false), decisions)
        assertTrue(JobUtils.runtime(app).getBoolean("pending", false))
        assertFalse(monitor.smart!!.active)
    }

    @Test fun remoteCheckAfterSleepNeedsNoLocalWrites() {
        main.idleFor(Duration.ofSeconds(8))
        awaitIo { decisions == listOf(true) }
        ready()
        awaitIo { samples > 0 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(61))
        awaitIo { decisions == listOf(true, false) }
        main.idleFor(Duration.ofMinutes(29))
        assertEquals(listOf(true, false), decisions)
        main.idleFor(Duration.ofMinutes(1))
        awaitIo { decisions == listOf(true, false, true) }
        assertTrue(monitor.smart!!.active)
        assertEquals(1, app.getSystemService(JobScheduler::class.java)!!.allPendingJobs.size)
    }

    @Test fun startupTimeoutKeepsPendingAndSuppressesLateApi() {
        monitor.requestOnce()
        awaitIo { decisions == listOf(true) }
        main.idleFor(Duration.ofSeconds(181))
        awaitIo { decisions == listOf(true, false) }
        monitor.smart!!.ready(mock())
        assertTrue(JobUtils.runtime(app).getBoolean("pending", false))
        main.idleFor(Duration.ofMinutes(4))
        assertEquals(listOf(true, false), decisions)
        assertFalse(monitor.smart!!.active)
    }

    @Test fun rootFallbackCannotAcknowledgeProtectedShares() {
        monitor.requestOnce()
        awaitIo { decisions == listOf(true) }
        prefs.edit().putBoolean(Constants.PREF_RUN_AS_ROOT, true).commit()
        AppPrefs.setLastCoreRunAsRoot(prefs, false)
        ready()
        awaitIo { samples > 0 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(61))
        awaitIo { decisions == listOf(true, false) }
        val runtime = JobUtils.runtime(app)
        assertTrue(runtime.getBoolean("rootDenied", false))
        assertTrue(runtime.getBoolean("pending", false))
        main.idleFor(Duration.ofMinutes(7))
        awaitIo { runtime.getInt("failures", 0) >= 2 }
        assertEquals(listOf(true, false), decisions)
    }

    @Test fun blockedBatteryDoesNotPromoteManualToForce() {
        battery(10)
        main.idle()
        monitor.requestOnce()
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(decisions.isEmpty())
        assertFalse(monitor.smart!!.once)
        assertEquals(0, prefs.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, 0))
    }

    @Test fun firstHandshakeRechecksOfflineCandidateWithinFiveSeconds() {
        main.idleFor(Duration.ofSeconds(8))
        awaitIo { decisions == listOf(true) }
        val api = ready()
        var connected = false
        runBlocking {
            whenever(api.smartProbe()).thenAnswer {
                samples++
                SmartEvidence(if (connected) SmartEvidence.State.COMPLETE else SmartEvidence.State.OFFLINE)
            }
        }
        awaitIo { monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        val before = samples
        main.idleFor(Duration.ofSeconds(3))
        connected = true
        org.mockito.kotlin.argumentCaptor<(String?) -> Unit>().apply {
            org.mockito.kotlin.verify(api).onSmartActivity = capture()
            firstValue.invoke("ClusterConfigReceived")
        }
        main.idleFor(Duration.ofSeconds(5))
        awaitIo { confirming() }
        assertEquals(before + 1, samples)
        main.idleFor(Duration.ofSeconds(54))
        assertEquals(listOf(true), decisions)
        main.idleFor(Duration.ofSeconds(6))
        awaitIo { decisions == listOf(true, false) }
        assertEquals(before + 2, samples)
    }


    @Test fun clusterEventThroughRealPollerAndRestReleasesOneCoreAndNotifiesOnlyHealthyShare() {
        val server = MockWebServer()
        val connected = AtomicBoolean()
        val probes = AtomicInteger()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.requestUrl!!.encodedPath) {
                    "/rest/system/connections" -> {
                        probes.incrementAndGet()
                        if (connected.get()) """{"connections":{"peer":{"connected":true,"paused":false,"startedAt":"2026-01-01T00:00:01Z"}}}"""
                        else """{"connections":{}}"""
                    }
                    "/rest/db/status" -> """{"state":"idle","error":"","errors":0,"sequence":4,
                        "remoteSequence":{"peer":2},"needTotalItems":0,"needDeletes":0,"needBytes":0,"localFiles":304}"""
                    "/rest/stats/folder" -> """{"a":{"lastScan":"2026-01-01T00:00:01Z"},"b":{"lastScan":"2026-01-01T00:00:01Z"}}"""
                    "/rest/db/completion" -> """{"remoteState":"valid","sequence":2,"needItems":0,"needDeletes":0,"needBytes":0}"""
                    else -> "{}"
                }
                return MockResponse().setBody(body)
            }
        }
        server.start()
        try {
            main.idleFor(Duration.ofSeconds(8))
            awaitIo { decisions == listOf(true) }
            val api = RestApi(service, server.url("/").toUrl(), "fixture", {}, {})
            val poller = EventPoller(app, api)
            val peer = Device(deviceID = "peer")
            val laptop = Device(deviceID = "laptop")
            val a = Folder(id = "a", path = "/fixture").apply { addDevice(peer) }
            val b = Folder(id = "b", path = "/other").apply { addDevice(laptop) }
            ReflectionHelpers.setField(api, "config", ApiConfig(folders = mutableListOf(a, b), devices = mutableListOf(peer, laptop)))
            ReflectionHelpers.setField(api, "localDeviceId", "local")
            ReflectionHelpers.setField(api, "coreStartedAt", "2026-01-01T00:00:00Z")
            ReflectionHelpers.setField(service, "api", api)
            state(SyncthingService.State.ACTIVE)
            val scripts = mutableListOf<String>()
            api.completionScript = { path, args -> scripts.add(path + args.single()) }
            prefs.edit().putBoolean(Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT("a"), true)
                .putBoolean(Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT("b"), true).apply()
            val started = android.os.SystemClock.elapsedRealtime()
            monitor.smart!!.ready(api)
            awaitIo { probes.get() == 1 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
            fun event(name: String, payload: String) {
                val data = json.parseToJsonElement(payload).jsonObject
                poller.onEvent(Event(type = name, data = data), data)
            }
            main.idleFor(Duration.ofSeconds(3))
            connected.set(true)
            repeat(50) { event("ClusterConfigReceived", """{"device":"peer"}""") }
            event("RemoteIndexUpdated", """{"folder":"a","device":"peer","items":1,"sequence":2}""")
            event("RemoteIndexUpdated", """{"folder":"b","device":"laptop","items":1,"sequence":1}""")
            main.idleFor(Duration.ofSeconds(2))
            awaitIo { probes.get() == 2 && confirming() }
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            assertTrue(elapsed in 3000L..8000L)
            main.idleFor(Duration.ofSeconds(58))
            assertEquals(listOf(true), decisions)
            assertTrue(scripts.isEmpty())
            main.idleFor(Duration.ofSeconds(2))
            awaitIo { decisions == listOf(true, false) }
            assertTrue(android.os.SystemClock.elapsedRealtime() - started in 63_000L..68_500L)
            assertEquals(3, probes.get())
            assertEquals(listOf("/fixture/.stfoldersync_complete"), scripts)
            val sent = shadowOf(app).broadcastIntents.filter { it.action == ".ACTION_NOTIFY_FOLDER_SYNC_COMPLETE" }
            assertEquals(listOf("a"), sent.map { it.getStringExtra("folderId") })
            assertTrue(JobUtils.runtime(app).getBoolean("pending", false))
            assertTrue(JobUtils.runtime(app).getBoolean("partial", false))
            assertEquals(1, app.getSystemService(JobScheduler::class.java)!!.allPendingJobs.size)
        } finally {
            server.shutdown()
        }
    }

    @Test fun onceFinishingInsideARegularWindowKeepsTheSameCoreAndExistingSchedule() {
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putString(Constants.PREF_SLEEP_INTERVAL_MINUTES, "1")
            .putString(Constants.PREF_SYNC_DURATION_MINUTES, "5")
            .putBoolean(SmartPreferences.ENABLED, false).commit()
        val jobs = app.getSystemService(JobScheduler::class.java)!!
        assertEquals(JobUtils.WINDOW, jobs.allPendingJobs.single().id)
        repeat(4) { monitor.requestOnce() }
        awaitIo { decisions == listOf(true) }
        ready()
        awaitIo { samples > 0 && monitor.smart?.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(61))
        awaitIo { monitor.smart == null }
        assertEquals(listOf(true), decisions)
        val end = jobs.allPendingJobs.single()
        assertEquals(JobUtils.WINDOW, end.id)
        assertEquals(0, end.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
        main.idleFor(Duration.ofMinutes(5))
        monitor.updateShouldRunDecision()
        assertEquals(listOf(true, false), decisions)
        assertEquals(1, jobs.allPendingJobs.single().extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
    }

    @Test fun residentOnceHasNoExtraCoordinatorOrJobs() {
        prefs.edit().putBoolean(SmartPreferences.ENABLED, false).commit()
        repeat(5) { monitor.requestOnce() }
        main.idleFor(Duration.ofHours(6))
        assertEquals(listOf(true), decisions)
        assertTrue(monitor.smart == null)
        assertTrue(app.getSystemService(JobScheduler::class.java)!!.allPendingJobs.isEmpty())
    }


    @Test fun workDuringFirstCompletionDefersTheSecondUntilReverified() = runBlocking {
        val api = RestApi(service, java.net.URL("http://127.0.0.1:8384/"), "fixture", {}, {})
        val peer = Device(deviceID = "peer")
        val folders = listOf("a", "b").map { id ->
            prefs.edit().putBoolean(Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(id), true).apply()
            Folder(id = id, path = "/$id").apply { addDevice(peer) }
        }.toMutableList()
        ReflectionHelpers.setField(api, "config", ApiConfig(folders = folders, devices = mutableListOf(peer)))
        ReflectionHelpers.setField(api, "localDeviceId", "local")
        api.smartMonitoring = true
        val probe = ReflectionHelpers.getField<SmartProbe>(api, "probe")
        val scripts = mutableListOf<String>()
        fun send(type: String, id: String) {
            val data = json.parseToJsonElement("""{"folder":"$id","device":"peer","items":1,"sequence":1}""")
            api.recordSmartEvent(Event(type = type, data = data.jsonObject))
        }
        suspend fun evidence() = probe.read("2026-01-01T00:00:00Z") { path, _ ->
            when (path) {
                "/rest/system/connections" -> """{"connections":{"peer":{"connected":true,"paused":false,"startedAt":"2026-01-01T00:00:01Z"}}}"""
                "/rest/db/status" -> """{"state":"idle","error":"","errors":0,"sequence":3,
                    "remoteSequence":{"peer":1},"needTotalItems":0,"needDeletes":0,"needBytes":0,"localFiles":1}"""
                "/rest/stats/folder" -> """{"a":{"lastScan":"2026-01-01T00:00:01Z"},"b":{"lastScan":"2026-01-01T00:00:01Z"}}"""
                "/rest/db/completion" -> """{"remoteState":"valid","sequence":1,"needItems":0,"needDeletes":0,"needBytes":0}"""
                else -> error("Unexpected call")
            }
        }
        send("RemoteIndexUpdated", "a")
        send("RemoteIndexUpdated", "b")
        api.completionScript = { path, _ ->
            scripts.add(path)
            if (scripts.size == 1) send("ItemStarted", "b")
        }
        api.confirmSmartCompletion(evidence())
        assertEquals(listOf("/a/.stfolder"), scripts)
        send("ItemFinished", "b")
        repeat(2) { api.confirmSmartCompletion(evidence()) }
        assertEquals(listOf("/a/.stfolder", "/b/.stfolder"), scripts)
        val broadcasts = shadowOf(app).broadcastIntents.filter { it.action == ".ACTION_NOTIFY_FOLDER_SYNC_COMPLETE" }
        assertEquals(listOf("a", "b"), broadcasts.map { it.getStringExtra("folderId") })
    }

}
