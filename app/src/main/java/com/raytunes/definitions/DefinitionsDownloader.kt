package com.raytunes.definitions

import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches the current WRX RomRaider definitions straight from Jengacat's subaru-dit-defs project on
 * GitHub, so an update doesn't need a computer. This is the only thing in RayTuned that goes online: it
 * only reads public files from this one repo, nothing about the car or the phone is ever sent anywhere.
 *
 * Unlike EcuFlash's one-file-per-calibration layout, each RomRaider file here holds a whole platform's
 * worth of calibrations in one `<roms>` document, 50+ MB (see [RomRaiderXml]) — [downloadAndSplit] streams
 * that straight into the one-definition-per-file pieces [com.raytunes.definitions.DefinitionStore]
 * stores, never buffering the whole file or more than one calibration at a time.
 */
object DefinitionsDownloader {
    private const val API_URL =
        "https://api.github.com/repos/Jengacat/subaru-dit-defs/contents/definitions/romraider"
    private const val USER_AGENT = "RayTuned-app"

    data class RemoteFile(val name: String, val downloadUrl: String)

    /** The current WRX (FA20DIT 2015-2021 / FA24DIT 2022+) platform definition files. Throws on a network problem. */
    fun listLatest(): List<RemoteFile> {
        val body = get(API_URL, "application/vnd.github+json")
        val array = JSONArray(body)
        return (0 until array.length()).mapNotNull { i ->
            val o = array.getJSONObject(i)
            val name = o.optString("name")
            val url = o.optString("download_url").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (o.optString("type") != "file") return@mapNotNull null
            if (!name.endsWith("RomRaider.xml", ignoreCase = true)) return@mapNotNull null
            if (name.contains("Checksum", ignoreCase = true)) return@mapNotNull null
            // WRX only, same as the rest of the app: no Levorg/Ascent/Legacy platforms.
            if (!(name.startsWith("FA20DIT_") || name.startsWith("FA24DIT_"))) return@mapNotNull null
            RemoteFile(name, url)
        }
    }

    /**
     * Downloads one platform file and splits it into its calibrations, calling [onEach] (xmlId, the
     * bytes to store for it) as every <rom> finishes. These files run 50+ MB, so the HTTP response body
     * is streamed straight into the SAX parser ([RomRaiderXml.parseStreaming]) — it's never buffered
     * into one big byte array, and no more than one calibration's data is ever in memory at a time.
     */
    fun downloadAndSplit(file: RemoteFile, onEach: (xmlId: String, bytes: ByteArray) -> Unit) {
        val conn = (URL(file.downloadUrl).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", USER_AGENT)
            connectTimeout = 15_000
            readTimeout = 60_000
        }
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode} fetching ${file.name}")
            conn.inputStream.use { stream ->
                RomRaiderXml.parseStreaming(stream) { def -> onEach(def.xmlId, RomRaiderXml.serialize(def)) }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun get(url: String, accept: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", accept)
            connectTimeout = 15_000
            readTimeout = 30_000
        }
        try {
            if (conn.responseCode != 200) throw IOException("GitHub returned HTTP ${conn.responseCode}")
            return conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }
}
