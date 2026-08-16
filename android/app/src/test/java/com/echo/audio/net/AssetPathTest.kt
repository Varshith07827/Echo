package com.echo.audio.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests the app's only untrusted-input boundary.
 *
 * Every device on the Wi-Fi network can reach this code path, and a traversal
 * bug here would expose the APK's packaged assets. The negative cases matter
 * more than the positive ones.
 */
class AssetPathTest {

    @Test
    fun `root resolves to the index`() {
        assertEquals("", AssetPath.sanitize(""))
        assertEquals("", AssetPath.sanitize("/"))
        assertEquals(AssetPath.INDEX, AssetPath.assetFileFor(""))
    }

    @Test
    fun `ordinary client paths are accepted`() {
        assertEquals("index.html", AssetPath.sanitize("/index.html"))
        assertEquals("styles.css", AssetPath.sanitize("styles.css"))
        assertEquals("js/main.js", AssetPath.sanitize("/js/main.js"))
        assertEquals("js/audio/echo-processor.js", AssetPath.sanitize("js/audio/echo-processor.js"))
    }

    @Test
    fun `parent directory traversal is refused`() {
        assertNull(AssetPath.sanitize(".."))
        assertNull(AssetPath.sanitize("../AndroidManifest.xml"))
        assertNull(AssetPath.sanitize("js/../../secrets.txt"))
        assertNull(AssetPath.sanitize("/../../../etc/passwd"))
    }

    @Test
    fun `current directory segments are refused`() {
        assertNull(AssetPath.sanitize("./index.html"))
        assertNull(AssetPath.sanitize("js/./main.js"))
    }

    @Test
    fun `backslashes and empty segments are refused`() {
        assertNull(AssetPath.sanitize("js\\main.js"))
        assertNull(AssetPath.sanitize("..\\AndroidManifest.xml"))
        assertNull(AssetPath.sanitize("js//main.js"))
    }

    @Test
    fun `paths with spaces are refused`() {
        // No file the client ships has a space in its name, so a space is a
        // signal that something is probing rather than requesting.
        assertNull(AssetPath.sanitize("my file.js"))
    }

    @Test
    fun `embedded NUL bytes are refused`() {
        // Classic truncation attack: a NUL can terminate the path early in a
        // native string handler further down the stack, so "index.html\u0000.png"
        // passes an extension check and then opens something else entirely.
        // Rejecting outright is the only safe response.
        assertNull(AssetPath.sanitize("index.html\u0000.png"))
        assertNull(AssetPath.sanitize("\u0000"))
        assertNull(AssetPath.sanitize("js/main.js\u0000"))
    }

    @Test
    fun `leading and trailing slashes are normalised away`() {
        assertEquals("js/main.js", AssetPath.sanitize("///js/main.js"))
        assertEquals("js/main.js", AssetPath.sanitize("/js/main.js/"))
    }
}
