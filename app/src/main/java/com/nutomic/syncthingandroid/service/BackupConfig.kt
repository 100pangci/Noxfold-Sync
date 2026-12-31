package com.nutomic.syncthingandroid.service

import android.util.Xml
import com.nutomic.syncthingandroid.util.Util
import java.io.File
import java.io.IOException
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/** Read-only preflight. ConfigXml.loadConfig can migrate and rewrite the live file. */
internal object BackupConfig {
    data class Folder(val id: String, val path: String, val marker: String)

    // Android's DOM factory rejects desktop JAXP/Apache security flags. nextToken()
    // exposes declarations that next() silently skips. Read through EOF so truncated
    // documents and trailing roots never pass the syntax check.
    fun read(file: File, requireLoadable: Boolean = false): List<Folder> {
        fun invalid(): Nothing = throw IOException("Invalid backup configuration XML")
        val folders = mutableListOf<Folder>()
        var root = false
        var closed = false
        var options = false
        var gui = false
        var section = ""
        var field = ""
        val value = StringBuilder()
        var address = ""
        var apiKey = false
        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            if (parser.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL) ||
                !parser.getFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES)) invalid()
            file.inputStream().buffered().use { input ->
                parser.setInput(input, null)
                while (true) {
                    val token = parser.nextToken()
                    val depth = parser.depth
                    when (token) {
                        XmlPullParser.DOCDECL -> invalid()
                        XmlPullParser.START_TAG -> {
                            if (parser.namespace == "http://www.w3.org/2001/XInclude") invalid()
                            when (depth) {
                                1 -> {
                                    if (root || parser.name != "configuration" ||
                                        !parser.namespace.isNullOrEmpty()) invalid()
                                    root = true
                                }
                                2 -> {
                                    section = parser.name
                                    when (section) {
                                        "folder" -> folders += Folder(
                                            parser.getAttributeValue(null, "id").orEmpty(),
                                            parser.getAttributeValue(null, "path").orEmpty(),
                                            Constants.FILENAME_STFOLDER,
                                        )
                                        "gui" -> {
                                            if (gui) invalid()
                                            gui = true
                                        }
                                        "options" -> options = true
                                    }
                                }
                                3 -> {
                                    field = parser.name
                                    value.clear()
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> when (depth) {
                            1 -> closed = true
                            3 -> when {
                                section == "gui" && field == "address" -> address = value.toString()
                                section == "gui" && field == "apikey" -> apiKey = value.isNotBlank()
                                section == "folder" && field == "markerName" && value.isNotEmpty() ->
                                    folders[folders.lastIndex] = folders.last().copy(marker = value.toString())
                            }
                        }
                        XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> {
                            if (depth == 0 && (token != XmlPullParser.TEXT || !parser.isWhitespace)) invalid()
                            val text = parser.text ?: invalid()
                            if (depth == 3) value.append(text)
                        }
                        XmlPullParser.END_DOCUMENT -> {
                            if (!root || !closed || depth != 0) invalid()
                            break
                        }
                    }
                }
            }
        } catch (_: XmlPullParserException) {
            // Parser messages can include fragments of private configuration data.
            invalid()
        }
        if (requireLoadable) {
            // ConfigXml.updateIfNeeded requires GUI and options. The REST bootstrap
            // also reads GUI address and API key before the core can migrate anything.
            // Older schema versions remain valid inputs to the existing migrations.
            if (!gui || !options || !apiKey || address.isBlank()) invalid()
            val url = try { Util.buildWebGuiUrl(address) } catch (_: RuntimeException) { invalid() }
            if (url.host.isBlank() || url.port !in 1..65535) invalid()
        }
        return folders
    }
}
