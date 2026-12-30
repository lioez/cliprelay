package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncHealthTest {
    @Test
    fun capsAt99EvenWhenAllPermissionsAndEnhancementsAreEnabled() {
        val report = SyncHealthEvaluator.evaluate(
            SyncHealthInput(
                configured = true,
                serviceRunning = true,
                connStatus = ConnStatus.CONNECTED,
                accessibilityBound = true,
                accessibilityEnabled = true,
                guardPermissionGranted = true,
                guardEnabled = true,
                batteryIgnored = true,
                bootEnabled = true,
                notificationsGranted = true,
                overlayGranted = true,
                usbEnhancedActive = true
            )
        )
        assertEquals(99, report.estimatedRate)
        assertEquals(0, report.missingCount)
        assertEquals(0, report.optionalCount)
    }

    @Test
    fun evaluatesStandardFullSetupWithoutUsbAt95() {
        val report = SyncHealthEvaluator.evaluate(
            SyncHealthInput(
                configured = true,
                serviceRunning = true,
                connStatus = ConnStatus.CONNECTED,
                accessibilityBound = true,
                accessibilityEnabled = true,
                guardPermissionGranted = true,
                guardEnabled = true,
                batteryIgnored = true,
                bootEnabled = true,
                notificationsGranted = true,
                overlayGranted = true,
                usbEnhancedActive = false
            )
        )
        assertEquals(95, report.estimatedRate)
        assertEquals(0, report.missingCount)
        assertEquals(1, report.optionalCount)
    }

    @Test
    fun prioritizesMissingItemsBeforeOptionalAndOk() {
        val report = SyncHealthEvaluator.evaluate(
            SyncHealthInput(
                configured = true,
                serviceRunning = false,
                connStatus = ConnStatus.STOPPED,
                accessibilityBound = false,
                accessibilityEnabled = false,
                guardPermissionGranted = false,
                guardEnabled = false,
                batteryIgnored = false,
                bootEnabled = true,
                notificationsGranted = true,
                overlayGranted = false,
                usbEnhancedActive = false
            )
        )
        assertTrue(report.estimatedRate < 20)
        assertEquals(3, report.missingCount)
        assertEquals(HealthLevel.MISSING, report.items.first().level)
        assertEquals(HealthLevel.OK, report.items.last().level)
    }

    @Test
    fun distinguishesGuardGrantedButDisabledFromNotGranted() {
        val grantedOnly = SyncHealthEvaluator.evaluate(
            SyncHealthInput(
                configured = true,
                serviceRunning = true,
                connStatus = ConnStatus.CONNECTED,
                accessibilityBound = true,
                accessibilityEnabled = true,
                guardPermissionGranted = true,
                guardEnabled = false,
                batteryIgnored = true,
                bootEnabled = true,
                notificationsGranted = true,
                overlayGranted = false,
                usbEnhancedActive = false
            )
        )
        val notGranted = SyncHealthEvaluator.evaluate(
            SyncHealthInput(
                configured = true,
                serviceRunning = true,
                connStatus = ConnStatus.CONNECTED,
                accessibilityBound = true,
                accessibilityEnabled = true,
                guardPermissionGranted = false,
                guardEnabled = false,
                batteryIgnored = true,
                bootEnabled = true,
                notificationsGranted = true,
                overlayGranted = false,
                usbEnhancedActive = false
            )
        )
        assertEquals(8, grantedOnly.estimatedRate - notGranted.estimatedRate)
    }

    @Test
    fun treatsShizukuEnhancementAsOkAndCappedAt99() {
        val report = SyncHealthEvaluator.evaluate(
            SyncHealthInput(
                configured = true,
                serviceRunning = true,
                connStatus = ConnStatus.CONNECTED,
                accessibilityBound = true,
                accessibilityEnabled = true,
                guardPermissionGranted = true,
                guardEnabled = true,
                batteryIgnored = true,
                bootEnabled = true,
                notificationsGranted = true,
                overlayGranted = true,
                usbEnhancedActive = false,
                shizukuEnhancedActive = true
            )
        )
        assertEquals(99, report.estimatedRate)
        assertEquals(0, report.missingCount)
        assertEquals(0, report.optionalCount)
        assertTrue(report.items.any { it.title == "Shizuku 文字增强" && it.level == HealthLevel.OK })
    }
}
