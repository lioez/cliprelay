package com.loez.cliprelay

import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundGuideTest {
    @Test fun firstUseExplainsBasicPermissions() {
        assertTrue(backgroundHint(false, false, false, false, false).contains("通知"))
        assertTrue(backgroundHint(false, false, false, true, false).contains("识别复制"))
        assertTrue(backgroundHint(false, false, true, true, false).contains("电池优化"))
    }

    @Test fun disconnectedServiceTakesPriority() {
        assertTrue(backgroundHint(true, false, false, false, false).contains("守护授权"))
        assertTrue(backgroundHint(true, true, false, false, false).contains("修复"))
    }
}
