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
        assertTrue(
            ClipboardIO.isOwnImageUri(
                "com.loez.cliprelay.fileprovider",
                "/clipboard/cliprelay-incoming-1798701234567-1.png",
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

    @Test
    fun imageExtensionAndEnhancerUriFiltersHandleRealSources() {
        assertTrue(ClipboardIO.hasImageExtension("/download/images-v2/photo.PNG?v=1"))
        assertTrue(ClipboardIO.hasImageExtension("content://demo/pic.webp#frag"))
        assertFalse(ClipboardIO.hasImageExtension("content://demo/document.pdf"))
        assertFalse(ClipboardIO.hasImageExtension(""))

        assertTrue(
            ShizukuClipService.isOwnIncomingImageUri(
                "com.loez.cliprelay.fileprovider",
                "/clipboard/cliprelay-incoming-1798701999-2.png"
            )
        )
        assertTrue(
            ShizukuClipService.isOwnIncomingImageUri(
                "com.loez.cliprelay.fileprovider",
                "/clipboard/cliprelay-incoming.jpg"
            )
        )
        assertFalse(
            ShizukuClipService.isOwnIncomingImageUri(
                "com.loez.cliprelay.fileprovider",
                "/updates/cliprelay-0.3.1.apk"
            )
        )
        assertFalse(
            ShizukuClipService.isOwnIncomingImageUri(
                "mark.via.provider",
                "/external/Android/data/mark.via/cache/download/images-v2/image-123.png"
            )
        )

        assertTrue(ClipboardIO.isLocalMediaScheme("content"))
        assertTrue(ClipboardIO.isLocalMediaScheme("FILE"))
        assertFalse(ClipboardIO.isLocalMediaScheme("https"))
        assertFalse(ClipboardIO.isLocalMediaScheme("http"))
        assertFalse(ClipboardIO.isLocalMediaScheme(null))

        assertTrue(ShizukuClipService.looksLikeImageUri("content://media/external/images/media/1000030347"))
        assertTrue(ShizukuClipService.looksLikeImageUri("content://mark.via.provider/images/test.PNG"))
        assertFalse(ShizukuClipService.looksLikeImageUri("https://example.com/images/photo.png"))
        assertFalse(ShizukuClipService.looksLikeImageUri("http://example.com/banner.jpg"))
        assertFalse(ShizukuClipService.looksLikeImageUri("content://com.example.docs/files/report.pdf"))
    }
}
