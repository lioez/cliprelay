package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileProviderConfigTest {
    @Test
    fun filePathsCoverClipboardCacheAndUpdates() {
        val xml = File("src/main/res/xml/file_paths.xml").readText()
        assertTrue("file_paths.xml must expose cache root '.' for incoming clipboard images", xml.contains("path=\".\""))
        assertTrue("file_paths.xml must expose 'updates/' for in-app APK installs", xml.contains("path=\"updates/\""))
    }

    @Test
    fun manifestDeclaresSingleFileProvider() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val count = Regex("androidx\\.core\\.content\\.FileProvider").findAll(manifest).count()
        assertEquals("AndroidManifest.xml should declare FileProvider exactly once", 1, count)
    }

    @Test
    fun ownIncomingImageUriIsRecognizedForEchoSuppression() {
        assertTrue(
            ClipboardIO.isOwnImageUri(
                "com.loez.cliprelay.fileprovider",
                "/clipboard/cliprelay-incoming.webp",
                "com.loez.cliprelay"
            )
        )
        assertFalse(
            ClipboardIO.isOwnImageUri(
                "com.vivo.gallery.provider",
                "/images/123.jpg",
                "com.loez.cliprelay"
            )
        )
        assertFalse(
            ClipboardIO.isOwnImageUri(
                "com.loez.cliprelay.fileprovider",
                "/updates/cliprelay-0.2.15.apk",
                "com.loez.cliprelay"
            )
        )
    }
}
