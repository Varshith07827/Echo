package com.echo.audio.net

import android.content.res.AssetManager
import com.echo.audio.core.EchoLog
import java.io.FileNotFoundException

/**
 * Reads the browser client out of the APK's `assets/web` directory.
 *
 * The client is bundled rather than fetched so the whole system works with no
 * internet connection at all, and so the served client can never drift out of
 * sync with the protocol version the server implements.
 */
class WebAssets(private val assets: AssetManager) {

    private companion object {
        const val TAG = "Assets"
        const val ROOT = "web"
    }

    /** A file resolved from assets, with the content type to serve it as. */
    data class Resource(val bytes: ByteArray, val contentType: String) {
        // Data classes with an array field need these written out to avoid
        // identity-based equality, which would be a subtle correctness trap.
        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is Resource && contentType == other.contentType && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = 31 * bytes.contentHashCode() + contentType.hashCode()
    }

    /**
     * Loads an asset by request path, or `null` if it does not exist.
     *
     * An empty path resolves to `index.html` so `http://phone:8080/` works.
     */
    fun load(requestPath: String): Resource? {
        val relative = AssetPath.sanitize(requestPath) ?: return null
        val assetPath = "$ROOT/${AssetPath.assetFileFor(relative)}"

        return try {
            val bytes = assets.open(assetPath).use { it.readBytes() }
            Resource(bytes, contentTypeFor(assetPath))
        } catch (_: FileNotFoundException) {
            EchoLog.d(TAG) { "Asset not found: $assetPath" }
            null
        } catch (error: Exception) {
            EchoLog.w(TAG, "Failed to read asset: $assetPath", error)
            null
        }
    }

    private fun contentTypeFor(path: String): String = when (path.substringAfterLast('.', "")) {
        "html" -> "text/html; charset=utf-8"
        "js", "mjs" -> "text/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "ico" -> "image/x-icon"
        "woff2" -> "font/woff2"
        else -> "application/octet-stream"
    }
}
