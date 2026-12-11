package com.loez.cliprelay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CopySignalMatcherTest {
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
