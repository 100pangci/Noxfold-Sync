package com.nutomic.syncthingandroid.service

import android.content.Context
import androidx.core.content.edit
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.util.ConfigXml
import com.nutomic.syncthingandroid.util.JobUtils
import com.nutomic.syncthingandroid.util.PreferenceManager
import java.io.File
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.w3c.dom.Element

/**
 * Syncthing exposes a single effective paused bit. Only an acknowledged transition
 * by the Android policy grants ownership. Unattributed pauses belong to the user,
 * including old backups and configs saved outside the wrapper.
 */
internal object ConditionalPauses {
    const val CONFIG_EPOCH = "localPauseConfigEpoch"
    private const val PREFIX = "conditional:"
    private const val REVISION = "pauseRevision"

    // Serialize read/modify/ack across the editor, REST callbacks and cold disk starts.
    // The lock suspends while awaiting HTTP. Never block a service thread on it.
    val writes = Mutex()

    // The import journal atomically installs this private namespace with the
    // replacement preferences. Even a crash before cleanup cannot grant the
    // previous configuration permission to unpause a same-id object.
    private fun namespace(context: Context): String =
        PreferenceManager.getDefaultSharedPreferences(context).getString(CONFIG_EPOCH, null)
            ?.let { "$PREFIX$it:" } ?: PREFIX

    fun manual(context: Context, key: String, actual: Boolean): Boolean =
        actual && !JobUtils.runtime(context).getBoolean(namespace(context) + key, false)

    fun desired(context: Context, key: String, actual: Boolean, blocked: Boolean?): Boolean? {
        if (manual(context, key, actual)) return true
        return blocked ?: if (actual) false else null
    }

    /** Stage attribution separately from the config until the write has succeeded. */
    class Batch(context: Context) {
        private val state = JobUtils.runtime(context)
        private val prefix = namespace(context)
        private val revision = state.getLong(REVISION, 0)
        private val changes = mutableMapOf<String, Boolean>()
        val changed get() = changes.isNotEmpty()

        fun automatic(key: String, actual: Boolean, desired: Boolean?): Boolean {
            if (desired != null && desired != actual) changes[key] = desired
            return desired ?: actual
        }

        /** A null request is an unrelated edit. Take the most recent effective
         * value, even if a rule changed while the user was editing the object. */
        fun edited(key: String, actual: Boolean, request: Boolean?, blocked: Boolean?): Boolean {
            if (request == null) return actual
            changes[key] = !request && blocked == true
            return request || blocked == true
        }

        fun removed(key: String) { changes[key] = false }

        fun confirmed() = synchronized(ConditionalPauses) {
            if (!changed || revision != state.getLong(REVISION, 0)) return@synchronized
            state.edit {
                for ((key, owned) in changes) {
                    if (owned) putBoolean(prefix + key, true) else remove(prefix + key)
                }
                putLong(REVISION, revision + 1)
            }
        }
    }

    /** An external editor can resume or remove an object without going through
     * ConfigRouter. Revoke ownership only from a full, confirmed read taken under
     * [writes]. A later pause of that id must be treated as a new user decision. */
    fun reconcile(context: Context, folders: List<Folder>?, devices: List<Device>?) {
        if (folders == null || devices == null) return
        val prefix = namespace(context)
        val stale = JobUtils.runtime(context).all.keys.asSequence()
            .filter { it.startsWith(prefix + Constants.PREF_OBJECT_PREFIX_FOLDER) ||
                it.startsWith(prefix + Constants.PREF_OBJECT_PREFIX_DEVICE) }
            .map { it.removePrefix(prefix) }.toMutableSet()
        if (stale.isEmpty()) return
        for (folder in folders) if (folder.paused) stale.remove(Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id)
        for (device in devices) if (device.paused) stale.remove(Constants.PREF_OBJECT_PREFIX_DEVICE + device.deviceID)
        val batch = Batch(context)
        stale.forEach(batch::removed)
        batch.confirmed()
    }

    suspend fun applyDisk(context: Context, monitor: RunConditionMonitor): ConfigXml = writes.withLock {
        val xml = ConfigXml(context)
        xml.loadConfig()
        val folders = xml.folders
        val devices = xml.getDevices(false)
        reconcile(context, folders, devices)
        val batch = Batch(context)
        for (folder in folders) {
            val key = Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id
            val pause = batch.automatic(key, folder.paused, monitor.pauseFor(key, folder.paused))
            if (pause != folder.paused) xml.setFolderPause(folder.id, pause)
        }
        for (device in devices) {
            val key = Constants.PREF_OBJECT_PREFIX_DEVICE + device.deviceID
            val pause = batch.automatic(key, device.paused, monitor.pauseFor(key, device.paused))
            if (pause != device.paused) xml.setDevicePause(device.deviceID, pause)
        }
        if (batch.changed) {
            if (!xml.saveChanges()) throw IOException("Could not save run conditions")
            batch.confirmed()
        }
        xml
    }

    /** Normalize a staged copy only. Preserve folder shares, defaults and unknown
     * Syncthing fields. Never transfer attribution or local scheduler state. */
    fun forExport(context: Context, workDir: File): File {
        val source = Constants.getConfigFile(context)
        val active = namespace(context)
        val owned = JobUtils.runtime(context).all.filter { (key, value) ->
            key.startsWith(active) && value == true
        }.keys
        if (owned.isEmpty()) return source
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(source)
        val children = doc.documentElement.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            val prefix = when (node.tagName) {
                "folder" -> Constants.PREF_OBJECT_PREFIX_FOLDER
                "device" -> Constants.PREF_OBJECT_PREFIX_DEVICE
                else -> continue
            }
            if (active + prefix + node.getAttribute("id") !in owned) continue
            val fields = node.childNodes
            for (j in 0 until fields.length) {
                val field = fields.item(j)
                if (field.nodeName == "paused") field.textContent = "false"
            }
        }
        val copy = File(workDir, source.name)
        copy.outputStream().use {
            TransformerFactory.newInstance().newTransformer().transform(DOMSource(doc), StreamResult(it))
        }
        return copy
    }

    /** Called only after replacement commits. A rolled-back import retains ownership. */
    @Synchronized
    fun imported(context: Context) {
        val state = JobUtils.runtime(context)
        state.edit {
            putLong(REVISION, state.getLong(REVISION, 0) + 1)
            state.all.keys.filter { it.startsWith(PREFIX) }.forEach { remove(it) }
        }
    }
}
