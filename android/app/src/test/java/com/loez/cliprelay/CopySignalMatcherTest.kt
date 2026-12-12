package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CopySignalMatcherTest {
    @Test
    fun ignoresNoteBodiesAndChecksEachButtonLabelIndependently() {
        val note = "今天整理便签时需要把这一段文字复制到另外一个文档中再继续编辑。"
        assertNull(CopySignalMatcher.copyLabel(note, "", "com.copy.notes:id/body"))
        assertNull(CopySignalMatcher.copyLabel("", note, ""))
        for (button in listOf("复制图片", "剪切", "拷贝", "Copy link", "CUT")) {
            assertEquals(button, CopySignalMatcher.copyLabel(button, note, ""))
            assertEquals(button, CopySignalMatcher.copyLabel(note, button, ""))
        }
        assertEquals("action_copy", CopySignalMatcher.copyLabel(note, "", "android:id/action_copy"))
        assertNull(CopySignalMatcher.copyLabel("shortcut", "", "app:id/copyright"))
    }

    @Test
    fun limitsTrimmedLabelsTo24Characters() {
        val label = "复制" + "字".repeat(22)
        assertEquals(label, CopySignalMatcher.copyLabel("  $label  ", "", ""))
        assertNull(CopySignalMatcher.copyLabel(label + "字", "", ""))
    }

    @Test
    fun matchesChineseAndEnglishCopyToasts() {
        assertTrue(CopySignalMatcher.isCopyToast("已复制"))
        assertTrue(CopySignalMatcher.isCopyToast("复制成功"))
        assertTrue(CopySignalMatcher.isCopyToast("已复制到剪贴板"))
        assertTrue(CopySignalMatcher.isCopyToast("内容已拷贝"))
        assertTrue(CopySignalMatcher.isCopyToast("Copied to clipboard"))
        assertTrue(CopySignalMatcher.isCopyToast("Text copied"))
    }

    @Test
    fun rejectsFailuresPermissionsAndUnrelatedToasts() {
        assertFalse(CopySignalMatcher.isCopyToast(""))
        assertFalse(CopySignalMatcher.isCopyToast("复制失败"))
        assertFalse(CopySignalMatcher.isCopyToast("无法访问剪贴板"))
        assertFalse(CopySignalMatcher.isCopyToast("剪贴板权限未开启"))
        assertFalse(CopySignalMatcher.isCopyToast("收藏成功"))
        assertFalse(CopySignalMatcher.isCopyToast("Copy failed"))
    }

    @Test
    fun matchesSystemClipboardOverlayWindowsOnly() {
        assertTrue(
            CopySignalMatcher.isCopyWindow(
                "com.android.systemui",
                "com.android.systemui.clipboardoverlay.ClipboardOverlayWindow",
                ""
            )
        )
        assertTrue(
            CopySignalMatcher.isCopyWindow(
                "com.max.xiaoheihe",
                "android.widget.Toast",
                "复制成功"
            )
        )
        assertFalse(
            CopySignalMatcher.isCopyWindow(
                "com.max.xiaoheihe",
                "com.max.xiaoheihe.MainActivity",
                "小黑盒"
            )
        )
    }
}
