package com.locketx.module.update

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub Releases client for the module's self-update.
 *
 * The release list is public, so no token is shipped in the APK. One request reads
 * `releases/latest`; the first APK asset on it is downloaded to the app cache and handed
 * to the system installer by [UpdateFileProvider].
 */
internal object UpdateManager {

    const val LATEST_RELEASE_API =
        "https://api.github.com/repos/lphuxhuq/locket_lsposed/releases/latest"

    private const val USER_AGENT = "LocketX"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    data class Release(
        /** Tag as published, e.g. `v1.4.2`. */
        val tag: String,
        /** Tag without the leading `v`, used for comparisons and file names. */
        val version: String,
        val apkName: String,
        val apkUrl: String,
    )

    /** True when [candidate] is a higher dotted version than [current]. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = versionParts(candidate)
        val b = versionParts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val left = a.getOrElse(i) { 0 }
            val right = b.getOrElse(i) { 0 }
            if (left != right) return left > right
        }
        return false
    }

    private fun versionParts(value: String): List<Int> =
        value.trim()
            .removePrefix("v")
            .removePrefix("V")
            .split('.')
            .mapNotNull { part -> part.takeWhile(Char::isDigit).toIntOrNull() }

    /** Reads the latest release and picks its APK asset; throws on network or HTTP failures. */
    fun fetchLatest(): Release {
        val connection = open(LATEST_RELEASE_API)
        try {
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return parseRelease(body) ?: throw IOException("release has no APK asset")
        } finally {
            connection.disconnect()
        }
    }

    fun parseRelease(json: String): Release? = try {
        val root = JSONObject(json)
        val tag = root.optString("tag_name").trim()
        if (tag.isEmpty()) {
            null
        } else {
            val assets = root.optJSONArray("assets")
            var chosen: JSONObject? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                        chosen = asset
                        break
                    }
                }
            }
            val url = chosen?.optString("browser_download_url")?.takeIf { it.isNotEmpty() }
            if (chosen == null || url == null) {
                null
            } else {
                Release(
                    tag = tag,
                    version = tag.removePrefix("v").removePrefix("V"),
                    apkName = chosen.optString("name"),
                    apkUrl = url,
                )
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** Streams [release]'s APK into [directory] and returns the finished file. */
    fun download(release: Release, directory: File): File {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("update directory unavailable")
        val output = File(directory, "LocketX-${release.version}.apk")
        val partial = File(directory, "${output.name}.part")
        val connection = open(release.apkUrl)
        try {
            connection.inputStream.use { input ->
                partial.outputStream().use { out -> input.copyTo(out) }
            }
            if (partial.length() <= 0L) throw IOException("empty update download")
            if (!partial.renameTo(output)) {
                partial.copyTo(output, overwrite = true)
                partial.delete()
            }
            return output
        } finally {
            connection.disconnect()
            if (partial.exists()) partial.delete()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", USER_AGENT)
        }
}
