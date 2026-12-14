package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationPolicyTest {
    @Test
    fun doesNothingWhenNotInForegroundMode() {
        assertEquals(
            ActiveNotificationAction.NONE,
            NotificationHelper.decideActiveNotification(
                foregroundMode = false,
                notifyEnabled = false,
                hasExplicitNotifyPref = false,
                status = ConnStatus.CONNECTED
            )
        )
    }

    @Test
    fun updatesWhenNotificationIsEnabled() {
        assertEquals(
            ActiveNotificationAction.UPDATE,
            NotificationHelper.decideActiveNotification(
                foregroundMode = true,
                notifyEnabled = true,
                hasExplicitNotifyPref = true,
                status = ConnStatus.CONNECTED
            )
        )
    }

    @Test
    fun keepsUpdatingBootNotificationUntilConnectedWhenAccessibilityAutoHides() {
        assertEquals(
            ActiveNotificationAction.UPDATE,
            NotificationHelper.decideActiveNotification(
                foregroundMode = true,
                notifyEnabled = false,
                hasExplicitNotifyPref = false,
                status = ConnStatus.CONNECTING
            )
        )
        assertEquals(
            ActiveNotificationAction.UPDATE,
            NotificationHelper.decideActiveNotification(
                foregroundMode = true,
                notifyEnabled = false,
                hasExplicitNotifyPref = false,
                status = ConnStatus.RECONNECTING
            )
        )
    }

    @Test
    fun removesBootNotificationOnceConnectedAndAccessibilityAutoHides() {
        assertEquals(
            ActiveNotificationAction.REMOVE,
            NotificationHelper.decideActiveNotification(
                foregroundMode = true,
                notifyEnabled = false,
                hasExplicitNotifyPref = false,
                status = ConnStatus.CONNECTED
            )
        )
    }

    @Test
    fun removesImmediatelyWhenUserExplicitlyDisabledNotification() {
        assertEquals(
            ActiveNotificationAction.REMOVE,
            NotificationHelper.decideActiveNotification(
                foregroundMode = true,
                notifyEnabled = false,
                hasExplicitNotifyPref = true,
                status = ConnStatus.CONNECTING
            )
        )
    }
}
