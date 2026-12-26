package com.raytunes.params

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Manages loading, GitHub updating, manual XML import, and reset of Subaru SUBUDS logger
 * definitions from Jengacat's open-source repositories (GPL-3.0):
 * - `Jengacat/subaru-dit-defs` (`logger/DIT_Logger_SUBUDS.xml` — WRX / FA20DIT / FA24DIT)
 * - `Jengacat/subaru-h4na-defs` (`logger/H4NA_Logger_SUBUDS.xml` — BRZ / GT86 / GR86 / NA H4)
 *
 * Downloaded files live in `filesDir/subuds/`. Every incoming XML is parsed and validated with
 * [SubUdsDefinitions.parse] before being written atomically, so a corrupt or non-XML download
 * can never clobber working definitions. If an override file is missing or fails to parse, [load]
 * falls back automatically to the built-in `DIT_Logger_SUBUDS.xml` asset.
 */
class SubUdsStore internal constructor(
    filesDir: File,
    private val meta: MetaStorage,
) {
    constructor(context: Context) : this(
        filesDir = context.filesDir,
        meta = PrefsMetaStorage(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)),
    )

    internal interface MetaStorage {
        fun get(key: String): String?
        fun put(key: String, value: String?)
        fun clear()
    }

    private class PrefsMetaStorage(private val prefs: SharedPreferences) : MetaStorage {
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun put(key: String, value: String?) {
            prefs.edit().apply {
                if (value != null) putString(key, value) else remove(key)
            }.apply()
        }
        override fun clear() {
            prefs.edit()
                .remove(KEY_SHA_DIT)
                .remove(KEY_SHA_H4NA)
                .remove(KEY_UPDATED_AT)
                .remove(KEY_SOURCE)
                .apply()
        }
    }

    data class RemoteSource(
        val id: String,
        val label: String,
        val fileName: String,
        val apiUrl: String,
        val fallbackRawUrl: String,
        val shaKey: String,
    )

    data class LoadedSubUds(
        val params: List<SubUdsParam>,
        val ecuCount: Int,
        val source: String,
        val updatedAt: String?,
        val hasOverride: Boolean,
    )

    sealed class UpdateResult {
        data class Updated(val loaded: LoadedSubUds) : UpdateResult()
        data object UpToDate : UpdateResult()
        data class Failed(val message: String) : UpdateResult()
    }

    private val subUdsDir: File = File(filesDir, "subuds")
    val overrideFile: File = File(subUdsDir, ASSET_NAME)
    val h4naFile: File = File(subUdsDir, H4NA_FILE_NAME)

    /**
     * Loads the downloaded DIT + H4NA definitions when present and valid, falling back to the
     * built-in `DIT_Logger_SUBUDS.xml` and `H4NA_Logger_SUBUDS.xml` assets when no override exists.
     */
    fun load(assets: AssetManager): LoadedSubUds = load(
        openDitBuiltIn = { assets.open(ASSET_NAME) },
        openH4naBuiltIn = { runCatching { assets.open(H4NA_FILE_NAME) }.getOrNull() },
    )

    internal fun load(openDitBuiltIn: () -> InputStream): LoadedSubUds = load(openDitBuiltIn, null)

    internal fun load(
        openDitBuiltIn: () -> InputStream,
        openH4naBuiltIn: (() -> InputStream?)?,
    ): LoadedSubUds {
        val ditOverride = readValidFile(overrideFile)
        val h4naOverride = readValidFile(h4naFile)

        val ditParams = ditOverride ?: openDitBuiltIn().use(SubUdsDefinitions::parse)
        val h4naParams = h4naOverride
            ?: openH4naBuiltIn?.invoke()?.use { runCatching { SubUdsDefinitions.parse(it) }.getOrNull() }
            ?: emptyList()
        val combined = if (h4naParams.isNotEmpty()) ditParams + h4naParams else ditParams
        val hasOverride = ditOverride != null || h4naOverride != null

        return LoadedSubUds(
            params = combined,
            ecuCount = countEcus(combined),
            source = if (hasOverride) (meta.get(KEY_SOURCE) ?: SOURCE_GITHUB) else SOURCE_BUILT_IN,
            updatedAt = if (hasOverride) meta.get(KEY_UPDATED_AT) else null,
            hasOverride = hasOverride,
        )
    }

    /**
     * Checks both `Jengacat/subaru-dit-defs` (`logger/DIT_Logger_SUBUDS.xml`) and
     * `Jengacat/subaru-h4na-defs` (`logger/H4NA_Logger_SUBUDS.xml`) on GitHub, skipping any file
     * whose local copy already matches the remote git blob SHA, validating each XML before saving
     * atomically, and returning the merged parameter set.
     */
    fun checkAndUpdateFromGitHub(): UpdateResult {
        var anyUpdated = false
        val parsedBySource = LinkedHashMap<String, List<SubUdsParam>>()
        val failures = ArrayList<String>()

        for (src in REMOTE_SOURCES) {
            val target = File(subUdsDir, src.fileName)
            val metaJson = try {
                httpGetText(src.apiUrl, ACCEPT_GITHUB_JSON)
            } catch (e: HttpStatusException) {
                failures += "${src.label}: ${httpErrorMessage(e.code, src.fileName)}"
                readValidFile(target)?.let { parsedBySource[src.id] = it }
                continue
            } catch (e: IOException) {
                failures += "${src.label}: ${networkErrorMessage(e)}"
                readValidFile(target)?.let { parsedBySource[src.id] = it }
                continue
            }

            val (sha, downloadUrl) = try {
                val obj = JSONObject(metaJson)
                val remoteSha = obj.optString("sha").trim().takeIf { it.isNotEmpty() }
                val rawUrl = obj.optString("download_url").trim().takeIf { isAllowedGitHubUrl(it) }
                    ?: src.fallbackRawUrl
                remoteSha to rawUrl
            } catch (_: Exception) {
                failures += "${src.label}: Unexpected response from GitHub."
                readValidFile(target)?.let { parsedBySource[src.id] = it }
                continue
            }

            val savedSha = meta.get(src.shaKey)
            val existing = if (target.isFile && sha != null && sha == savedSha) readValidFile(target) else null
            if (existing != null) {
                parsedBySource[src.id] = existing
                continue
            }

            val xmlBytes = try {
                httpGetBytes(downloadUrl, MAX_BYTES)
            } catch (e: HttpStatusException) {
                failures += "${src.label}: ${httpErrorMessage(e.code, src.fileName)}"
                readValidFile(target)?.let { parsedBySource[src.id] = it }
                continue
            } catch (e: IOException) {
                failures += "${src.label}: ${networkErrorMessage(e)}"
                readValidFile(target)?.let { parsedBySource[src.id] = it }
                continue
            }

            val parsed = try {
                validateAndParse(xmlBytes)
            } catch (e: IllegalArgumentException) {
                failures += "${src.label}: ${e.message ?: "Downloaded file isn't a valid SUBUDS XML."}"
                readValidFile(target)?.let { parsedBySource[src.id] = it }
                continue
            }

            try {
                atomicWrite(target, xmlBytes)
                meta.put(src.shaKey, sha)
                parsedBySource[src.id] = parsed
                anyUpdated = true
            } catch (e: Exception) {
                failures += "${src.label}: Couldn't save file (${e.message ?: e.javaClass.simpleName})."
            }
        }

        if (!anyUpdated) {
            return if (failures.isNotEmpty()) {
                UpdateResult.Failed(failures.joinToString(" · "))
            } else {
                UpdateResult.UpToDate
            }
        }

        val combined = parsedBySource.values.flatten()
        val stamp = nowStamp()
        meta.put(KEY_UPDATED_AT, stamp)
        meta.put(KEY_SOURCE, SOURCE_GITHUB)
        return UpdateResult.Updated(
            LoadedSubUds(
                params = combined,
                ecuCount = countEcus(combined),
                source = SOURCE_GITHUB,
                updatedAt = stamp,
                hasOverride = true,
            ),
        )
    }

    /**
     * Validates [bytes] (size <= 20 MB and non-empty [SubUdsDefinitions.parse] output), writes
     * atomically to [overrideFile], records source `"Imported"` (clearing the DIT GitHub SHA),
     * and returns the merged [LoadedSubUds]. Throws [IllegalArgumentException] on invalid XML or size.
     */
    fun importBytes(bytes: ByteArray): LoadedSubUds {
        val parsed = validateAndParse(bytes)
        val stamp = nowStamp()
        atomicWrite(overrideFile, bytes)
        meta.put(KEY_SHA_DIT, null)
        meta.put(KEY_UPDATED_AT, stamp)
        meta.put(KEY_SOURCE, SOURCE_IMPORTED)
        val h4na = readValidFile(h4naFile)
        val combined = if (h4na != null) parsed + h4na else parsed
        return LoadedSubUds(
            params = combined,
            ecuCount = countEcus(combined),
            source = SOURCE_IMPORTED,
            updatedAt = stamp,
            hasOverride = true,
        )
    }

    /** Deletes any downloaded/imported override files, clears stored metadata, and reloads built-in. */
    fun resetToBuiltIn(assets: AssetManager): LoadedSubUds = resetToBuiltIn { assets.open(ASSET_NAME) }

    internal fun resetToBuiltIn(openBuiltIn: () -> InputStream): LoadedSubUds {
        if (overrideFile.exists()) overrideFile.delete()
        if (h4naFile.exists()) h4naFile.delete()
        meta.clear()
        val builtIn = openBuiltIn().use(SubUdsDefinitions::parse)
        return LoadedSubUds(
            params = builtIn,
            ecuCount = countEcus(builtIn),
            source = SOURCE_BUILT_IN,
            updatedAt = null,
            hasOverride = false,
        )
    }

    private fun readValidFile(file: File): List<SubUdsParam>? {
        if (!file.isFile) return null
        return runCatching {
            file.inputStream().use(SubUdsDefinitions::parse)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun validateAndParse(bytes: ByteArray): List<SubUdsParam> {
        if (bytes.isEmpty()) throw IllegalArgumentException("File is empty.")
        if (bytes.size > MAX_BYTES) throw IllegalArgumentException("File is too large (max ${MAX_BYTES / (1024 * 1024)} MB).")
        val parsed = try {
            bytes.inputStream().use(SubUdsDefinitions::parse)
        } catch (_: Exception) {
            throw IllegalArgumentException("File isn't a valid SUBUDS logger XML.")
        }
        if (parsed.isEmpty()) {
            throw IllegalArgumentException("No SUBUDS parameters found in this XML file.")
        }
        return parsed
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val dir = target.parentFile ?: throw IOException("No parent directory for ${target.path}")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Couldn't create directory ${dir.path}")
        val tmp = File(dir, "${target.name}.tmp")
        try {
            tmp.writeBytes(bytes)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                if (!tmp.renameTo(target)) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    private fun httpGetText(url: String, accept: String): String =
        httpGetBytes(url, maxBytes = 1024 * 1024, accept = accept).toString(Charsets.UTF_8)

    private fun httpGetBytes(url: String, maxBytes: Int, accept: String? = null): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", USER_AGENT)
            if (accept != null) setRequestProperty("Accept", accept)
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw HttpStatusException(code)
            val contentLength = conn.contentLengthLong
            if (contentLength > maxBytes) {
                throw IOException("Downloaded file is too large (over ${maxBytes / (1024 * 1024)} MB).")
            }
            return conn.inputStream.use { input -> readBounded(input, maxBytes) }
        } finally {
            conn.disconnect()
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Downloaded file is too large (over ${maxBytes / (1024 * 1024)} MB).")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun httpErrorMessage(code: Int, fileName: String): String = when (code) {
        403 -> "GitHub rate limit reached (HTTP 403). Try again later or import the XML manually."
        404 -> "$fileName wasn't found on GitHub (HTTP 404)."
        else -> "GitHub returned HTTP $code."
    }

    private fun networkErrorMessage(e: IOException): String = when (e) {
        is UnknownHostException, is ConnectException, is SocketTimeoutException ->
            "Couldn't reach GitHub. Check your internet connection and try again."
        else -> e.message ?: "Network error while contacting GitHub."
    }

    private fun nowStamp(): String =
        LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

    companion object {
        const val ASSET_NAME = "DIT_Logger_SUBUDS.xml"
        const val H4NA_FILE_NAME = "H4NA_Logger_SUBUDS.xml"
        const val SOURCE_BUILT_IN = "Built-in"
        const val SOURCE_GITHUB = "GitHub"
        const val SOURCE_IMPORTED = "Imported"
        const val MAX_BYTES = 20 * 1024 * 1024

        private const val PREFS_NAME = "raytunes"
        internal const val KEY_SHA_DIT = "subuds_sha"
        internal const val KEY_SHA_H4NA = "subuds_h4na_sha"
        internal const val KEY_UPDATED_AT = "subuds_updated_at"
        internal const val KEY_SOURCE = "subuds_source"

        val REMOTE_SOURCES: List<RemoteSource> = listOf(
            RemoteSource(
                id = "dit",
                label = "DIT (WRX/FA20/FA24)",
                fileName = ASSET_NAME,
                apiUrl = "https://api.github.com/repos/Jengacat/subaru-dit-defs/contents/logger/DIT_Logger_SUBUDS.xml",
                fallbackRawUrl = "https://raw.githubusercontent.com/Jengacat/subaru-dit-defs/main/logger/DIT_Logger_SUBUDS.xml",
                shaKey = KEY_SHA_DIT,
            ),
            RemoteSource(
                id = "h4na",
                label = "H4NA (BRZ/86/NA)",
                fileName = H4NA_FILE_NAME,
                apiUrl = "https://api.github.com/repos/Jengacat/subaru-h4na-defs/contents/logger/H4NA_Logger_SUBUDS.xml",
                fallbackRawUrl = "https://raw.githubusercontent.com/Jengacat/subaru-h4na-defs/main/logger/H4NA_Logger_SUBUDS.xml",
                shaKey = KEY_SHA_H4NA,
            ),
        )

        private const val USER_AGENT = "RayTuned-app"
        private const val ACCEPT_GITHUB_JSON = "application/vnd.github+json"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000

        internal fun countEcus(params: List<SubUdsParam>): Int =
            params.asSequence().flatMap { it.addresses.keys.asSequence() }.distinct().count()

        internal fun isAllowedGitHubUrl(url: String): Boolean =
            url.startsWith("https://raw.githubusercontent.com/") || url.startsWith("https://github.com/")
    }
}
