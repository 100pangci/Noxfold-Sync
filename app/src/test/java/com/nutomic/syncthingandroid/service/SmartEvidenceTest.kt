package com.nutomic.syncthingandroid.service

import com.nutomic.syncthingandroid.http.ApiClient
import com.nutomic.syncthingandroid.model.Config
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.Event
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.service.SmartEvidence.State
import com.nutomic.syncthingandroid.util.json
import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartEvidenceTest {
    private val share = SmartTarget("a", "sendreceive", setOf("nas"), "/a")
    private val probe = SmartProbe().apply { configure(listOf(share)) }
    private val local = """{
        "state":"idle","error":"","errors":0,"sequence":44,"remoteSequence":{"nas":17},
        "needTotalItems":0,"needBytes":0,"needDeletes":0,"localFiles":300
    }"""
    private val peer = """{
        "completion":100,"remoteState":"valid","sequence":17,
        "needItems":0,"needDeletes":0,"needBytes":0
    }"""
    private val link = """{"connected":true,"paused":false,"startedAt":"2026-10-01T10:02:00Z"}"""
    private val links = """{"connections":{"nas":$link,"other":$link}}"""
    private val queries = mutableListOf<Pair<String, Map<String, String>>>()

    private fun event(type: String, data: String): Boolean =
        probe.event(Event(type = type, data = json.parseToJsonElement(data).jsonObject))

    private suspend fun read(
        status: String = local,
        completion: String = peer,
        connections: String = links,
        last: String = "2026-10-01T10:01:00Z",
        during: () -> Unit = {},
    ): SmartEvidence = probe.read("2026-10-01T10:00:00Z") { path, params ->
        queries.add(path to params)
        when (path) {
            ApiClient.URI_CONNECTIONS -> connections
            ApiClient.URI_DB_STATUS -> status
            ApiClient.URI_DB_COMPLETION -> {
                during()
                completion
            }
            "/rest/stats/folder" -> """{"a":{"lastScan":"$last"},"b":{"lastScan":"$last"}}"""
            else -> error("Unexpected endpoint")
        }
    }

    @Test
    fun disabledUnsharedAndLocalOnlyFoldersNeverRequestCompletion() = runTest {
        val own = Device(deviceID = "self")
        val remote = Device(deviceID = "nas")
        val disabled = Device(deviceID = "paused", paused = true)
        val config = Config(
            devices = mutableListOf(own, remote, disabled),
            folders = mutableListOf(
                Folder(id = "a", path = "/a").apply { addDevice(own); addDevice(disabled) },
                Folder(id = "b", paused = true).apply { addDevice(remote) },
                Folder(id = "c"),
            )
        )
        assertNull(SmartTarget.from(config, null))
        probe.configure(SmartTarget.from(config, "self"))
        assertEquals(State.EMPTY, read().state)
        assertTrue(queries.isEmpty())
        config.folders!!.first().addDevice(remote)
        assertEquals(listOf(share), SmartTarget.from(config, "self"))
        probe.configure(SmartTarget.from(config, "self"))
        val verified = read()
        assertEquals(State.COMPLETE, verified.state)
        assertEquals(300L, verified.files)
        assertEquals(
            listOf(mapOf("folder" to "a", "device" to "nas")),
            queries.filter { it.first == ApiClient.URI_DB_COMPLETION }.map { it.second },
        )
    }

    @Test
    fun staleInitialScanAndMissingCountersNeverCountAsCompletion() = runTest {
        assertEquals(State.FAILED, read(last = "2026-10-01T09:59:59Z").state)
        assertEquals(State.FAILED, read(status = """{"state":"idle"}""").state)
        assertEquals(State.FAILED, read(completion = """{"completion":100,"needBytes":0}""").state)
        assertEquals(State.FAILED, read(status = local.replace("\"errors\":0", "\"errors\":1")).state)
        assertEquals(State.WAITING, read(completion = peer.replace("17", "19")).state)
        for (state in listOf("unknown", "paused", "notSharing")) {
            assertEquals(State.OFFLINE, read(completion = peer.replace("valid", state)).state)
        }
        assertEquals(State.COMPLETE, read().state)
        val error = probe.read(null) { _, _ -> throw IOException() }
        assertEquals(State.FAILED, error.state)
        assertEquals(error, probe.read(null) { _, _ -> awaitCancellation() })
    }

    @Test
    fun zeroByteFileAndDeleteRemainWorkWithCorrectDirection() = runTest {
        val missingLocal = local.replace("\"needTotalItems\":0", "\"needTotalItems\":1")
        val missingPeer = peer.replace("\"needItems\":0", "\"needItems\":1")
        assertEquals(State.WAITING, read(status = missingLocal).state)
        assertEquals(State.WAITING, read(completion = missingPeer).state)
        assertEquals(State.WAITING, read(status = local.replace("\"needDeletes\":0", "\"needDeletes\":1")).state)
        assertEquals(State.WAITING, read(completion = peer.replace("\"needDeletes\":0", "\"needDeletes\":1")).state)
        probe.configure(listOf(share.copy(type = "sendonly")))
        assertEquals(State.COMPLETE, read(status = missingLocal).state)
        assertEquals(State.WAITING, read(completion = missingPeer).state)
        for (type in listOf("receiveonly", "receiveencrypted")) {
            probe.configure(listOf(share.copy(type = type)))
            assertEquals(State.COMPLETE, read(completion = missingPeer).state)
            assertEquals(State.WAITING, read(status = missingLocal).state)
        }
    }

    @Test
    fun unrelatedConnectionCannotConfirmOfflineShareAndMixedScopeCanFinishPartially() = runTest {
        val targetDown = """{"connections":{"other":$link}}"""
        val offline = read(connections = targetDown)
        assertEquals(State.OFFLINE, offline.state)
        assertEquals(offline, read(connections = targetDown))
        assertTrue(queries.none { it.first == ApiClient.URI_DB_COMPLETION })
        probe.configure(listOf(share.copy(devices = setOf("nas", "absent"))))
        assertEquals(State.PARTIAL, read().state)
        assertEquals(State.PARTIAL, read().state)
    }

    @Test
    fun changedConnectionAndSequenceInvalidateTwoIdenticalIdleProbes() = runTest {
        val idle = read()
        assertEquals(idle, read())
        assertFalse(event("Ping", "{}"))
        assertFalse(event("DeviceConnected", """{"id":"other"}"""))
        assertFalse(event("FolderSummary", """{"folder":"a","state":"idle"}"""))
        assertEquals(idle, read())
        val reconnected = read(connections = links.replace("10:02", "10:03"))
        assertNotEquals(idle.revision, reconnected.revision)
        assertEquals(idle.progress, reconnected.progress)
        assertTrue(event("DeviceDisconnected", """{"id":"nas"}"""))
        assertNotEquals(reconnected.revision, probe.revision)
        val changed = read(status = local.replace("44", "45"))
        assertTrue(changed.progress > idle.progress)
        val stale = read { event("ItemStarted", """{"folder":"a"}""") }
        assertEquals(State.ACTIVE, stale.state)
    }

    @Test
    fun zeroSequenceAfterHandshakeIsValidButUninitializedConnectionIsNot() = runTest {
        val empty = local.replace("17", "0").replace("300", "0")
        val emptyPeer = peer.replace("17", "0")
        val secondaryStarting = """{"connected":true,"paused":false,"startedAt":"0001-01-01T00:00:00Z"}"""
        assertEquals(State.WAITING, read(empty, emptyPeer, links.replace(link, secondaryStarting)).state)
        val connected = secondaryStarting.dropLast(1) + ""","primary":{"startedAt":"2026-10-01T18:02:00+08:00"}}"""
        assertEquals(State.COMPLETE, read(empty, emptyPeer, links.replace(link, connected),
            last = "2026-10-01T18:00:00+08:00").state)
        assertEquals(State.WAITING, read(empty.replace("""{"nas":0}""", "{}"), emptyPeer).state)
        assertEquals(State.FAILED, read(empty.replace("""{"nas":0}""", "null"), emptyPeer).state)
    }

    @Test
    fun memberReadFailureCannotHideActivityInAnotherFolder() = runTest {
        probe.configure(listOf(share.copy(id = "b"), share))
        val evidence = probe.read(null) { path, params ->
            when (path) {
                ApiClient.URI_CONNECTIONS -> links
                ApiClient.URI_DB_STATUS -> if (params["folder"] == "b") throw IOException()
                    else local.replace("idle", "syncing")
                ApiClient.URI_DB_COMPLETION -> {
                    assertEquals("b", params["folder"])
                    peer
                }
                else -> error("Unexpected request")
            }
        }
        assertEquals(State.ACTIVE, evidence.state)
    }

    @Test
    fun longHashAndTransferAreActiveButDuplicateTicksNeverExtendProgress() = runTest {
        for (state in listOf("scanning", "scan-waiting", "sync-waiting", "sync-preparing", "syncing",
                "cleaning", "clean-waiting", "starting")) {
            assertEquals(State.ACTIVE, read(status = local.replace("idle", state)).state)
        }
        val tick = """{"folder":"a","current":123,"rate":200}"""
        assertTrue(event("FolderScanProgress", tick))
        val progress = probe.progress
        assertFalse(event("FolderScanProgress", tick.replace("200", "100")))
        assertFalse(event("FolderScanProgress", tick.replace("\"a\"", "\"b\"")))
        assertEquals(progress, probe.progress)
        assertTrue(event("FolderScanProgress", tick.replace("123", "124")))
        assertTrue(event("DownloadProgress", """{"a":{"one":{"bytesDone":40}}}"""))
        assertTrue(event("RemoteDownloadProgress", """{"device":"nas","folder":"a","state":{"one":2}}"""))
        assertEquals(progress + 3, probe.progress)
        val remaining = peer.replace("\"needBytes\":0", "\"needBytes\":80000")
        val first = read(completion = remaining)
        assertEquals(first, read(completion = remaining))
        assertTrue(read(completion = remaining.replace("80000", "79999")).progress > first.progress)
    }

    @Test
    fun smartBroadcastRequiresCurrentCompleteSessionAndIsConsumedOnlyOnce() = runTest {
        event("RemoteIndexUpdated", """{"folder":"a","device":"nas","items":1,"sequence":17}""")
        val obsolete = read()
        probe.scanStarted()
        assertEquals(State.ACTIVE, read().state)
        assertTrue(probe.takeCompletions(obsolete).isEmpty())
        probe.scanFinished("a", true)
        val complete = read()
        assertTrue(probe.takeCompletions(complete.copy()).isEmpty())
        assertEquals(mapOf("a" to "nas"), probe.takeCompletions(complete))
        assertTrue(probe.takeCompletions(complete).isEmpty())
        event("ConfigSaved", "{}")
        assertEquals(State.FAILED, read().state)
        probe.configure(listOf(share))
        probe.scanStarted()
        probe.scanFinished("a", false)
        assertEquals(State.FAILED, read().state)
    }

    @Test fun oneBrokenFileCannotHideAnotherPeerPullingTheSameFolder() = runTest {
        val damaged = local.replace("\"errors\":0", "\"errors\":1")
        val first = read(damaged, peer.replace("\"needBytes\":0", "\"needBytes\":90000"))
        assertEquals(State.WAITING, first.state)
        val next = read(damaged, peer.replace("\"needBytes\":0", "\"needBytes\":80000"))
        assertTrue(next.progress > first.progress)
        assertEquals(State.FAILED, read(damaged).state)
    }

    @Test fun completeFolderCanNotifyWhileAnotherTargetStaysOffline() = runTest {
        probe.configure(listOf(share, share.copy(id = "b", devices = setOf("laptop"))))
        event("RemoteIndexUpdated", """{"folder":"a","device":"nas","items":1,"sequence":17}""")
        event("RemoteIndexUpdated", """{"folder":"b","device":"laptop","items":1,"sequence":21}""")
        val snapshot = read()
        assertEquals(State.PARTIAL, snapshot.state)
        assertEquals(mapOf("a" to "nas"), probe.takeCompletions(snapshot))
        assertTrue(probe.takeCompletions(read()).isEmpty())
    }

    @Test fun retryAfterFailedScanMustBeVerifiedByFreshStatus() = runTest {
        probe.scanStarted()
        probe.scanFinished("a", false)
        assertEquals(State.FAILED, read().state)
        probe.scanStarted()
        probe.scanFinished("a", true)
        assertEquals(State.ACTIVE, read(local.replace("idle","scanning")).state)
        val recovered = read()
        assertEquals(State.COMPLETE, recovered.state)
        assertEquals(recovered, read())
    }

    @Test fun repeatedHandshakeDoesNotExtendAnIdleCandidate() {
        assertTrue(event("ClusterConfigReceived", """{"device":"nas"}"""))
        val before = probe.revision
        repeat(100) { event("ClusterConfigReceived", """{"device":"nas"}""") }
        assertEquals(before, probe.revision)
    }


    @Test fun unrelatedRetriesAndOlderScansCannotForgiveFailure() = runTest {
        val first = probe.scanStarted()
        val second = probe.scanStarted()
        probe.scanFinished("a", false, "x", second)
        probe.scanFinished("a", true, "x", first)
        assertEquals(State.FAILED, read().state)
        probe.scanFinished("a", true, "y", probe.scanStarted())
        assertEquals(State.FAILED, read().state)
        probe.scanFinished("a", true, "x", probe.scanStarted())
        assertEquals(State.FAILED, read(status = local.replace("\"errors\":0","\"errors\":2")).state)
        assertEquals(State.COMPLETE, read().state)
    }

    @Test fun matchingCachedSequencesCannotOverruleANewerRemoteEvent() = runTest {
        event("RemoteIndexUpdated", """{"folder":"a","device":"nas","items":1,"sequence":18}""")
        assertEquals(State.WAITING, read().state)
        val advanced = local.replace("17", "18")
        val current = peer.replace("17", "18")
        assertEquals(State.WAITING, read(advanced.replace("\"needDeletes\":0","\"needDeletes\":1"), current).state)
        val verified = read(advanced, current)
        assertEquals(State.COMPLETE, verified.state)
        assertEquals(mapOf("a" to "nas"), probe.takeCompletions(verified))
        assertFalse(event("RemoteIndexUpdated", """{"folder":"a","device":"nas","items":1,"sequence":17}"""))
        assertTrue(probe.takeCompletions(read(advanced,current)).isEmpty())
    }

    @Test fun sharedFolderWithAnOfflineLaptopCannotSendACompletion() = runTest {
        probe.configure(listOf(share.copy(devices = setOf("nas","laptop"))))
        event("RemoteIndexUpdated", """{"folder":"a","device":"nas","items":1,"sequence":17}""")
        val partial = read()
        assertEquals(State.PARTIAL, partial.state)
        assertEquals(1, partial.unresolved.size)
        assertTrue(partial.completeFolders.isEmpty())
        assertTrue(probe.takeCompletions(partial).isEmpty())
    }


    @Test fun totalProbeTimeoutCannotHideAnEarlierScanOrRemotePull() = runTest {
        probe.configure(listOf(share, share.copy(id = "b", path = "/b")))
        suspend fun sample(scanning: Boolean, remaining: Long): SmartEvidence =
            probe.read("2026-10-01T10:00:00Z") { path, args ->
                if (args["folder"] == "b") awaitCancellation()
                when (path) {
                    ApiClient.URI_CONNECTIONS -> links
                    ApiClient.URI_DB_STATUS -> if (scanning) local.replace("idle", "scanning") else local
                    ApiClient.URI_DB_COMPLETION -> peer.replace("\"needBytes\":0", "\"needBytes\":$remaining")
                    "/rest/stats/folder" -> """{"a":{"lastScan":"2026-10-01T10:01:00Z"}}"""
                    else -> error("Unexpected request")
                }
            }
        assertEquals(State.ACTIVE, sample(true, 0).state)
        val initial = sample(false, 1024)
        assertEquals(State.WAITING, initial.state)
        val moving = sample(false, 950)
        assertEquals(State.WAITING, moving.state)
        assertTrue(moving.progress > initial.progress)
        assertTrue(moving.completeFolders.isEmpty())
        assertEquals(State.FAILED, sample(false, 0).state)
        assertEquals(State.COMPLETE, read().state)
    }


    @Test fun olderLocalStatusCannotConfirmANewerIndexEvent() = runTest {
        assertTrue(event("LocalIndexUpdated", """{"folder":"a","sequence":45,"items":1}"""))
        repeat(2) {
            val stale = read()
            assertEquals(State.WAITING, stale.state)
            assertTrue(stale.completeFolders.isEmpty())
        }
        val fresh = local.replace("44","45")
        assertEquals(State.WAITING, read(fresh, peer.replace("\"needItems\":0","\"needItems\":1")).state)
        assertEquals(State.COMPLETE, read(fresh).state)
    }

}
