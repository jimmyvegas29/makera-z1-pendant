package com.z1pendant.platform

import com.z1pendant.alert.Alert
import com.z1pendant.alert.AlertKind
import com.z1pendant.alert.Alerts
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotification
import platform.UserNotifications.UNNotificationPresentationOptionBanner
import platform.UserNotifications.UNNotificationPresentationOptionList
import platform.UserNotifications.UNNotificationPresentationOptionSound
import platform.UserNotifications.UNNotificationPresentationOptions
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter
import platform.UserNotifications.UNUserNotificationCenterDelegateProtocol
import platform.darwin.NSObject

/**
 * iOS job alerts: local notifications with the default sound, delivered at once. Permission is asked
 * the first time one is due. One identifier per kind, so a newer alert of a kind replaces the older.
 *
 * iOS suspends an app a few seconds after it leaves the screen, and the link with it, so these only
 * come while the app is open (Keep screen on): enough for someone across the room. Nothing like
 * Android's foreground service exists for a plain TCP link.
 */
class IosAlerts : Alerts {
    private val center = UNUserNotificationCenter.currentNotificationCenter()
    // The center holds its delegate weakly: keep it here.
    private val delegate = ShowInForeground()
    private var asked = false

    init { center.delegate = delegate }

    override fun show(a: Alert) {
        ask()
        val content = UNMutableNotificationContent()
        content.setTitle(a.title)
        content.setBody(a.text)
        content.setSound(UNNotificationSound.defaultSound)
        center.addNotificationRequest(UNNotificationRequest.requestWithIdentifier(idOf(a.kind), content, null), null)
    }

    override fun clear(kind: AlertKind) {
        center.removeDeliveredNotificationsWithIdentifiers(listOf(idOf(kind)))
        center.removePendingNotificationRequestsWithIdentifiers(listOf(idOf(kind)))
    }

    private fun ask() {
        if (asked) return
        asked = true
        center.requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { _, _ -> }
    }

    private fun idOf(kind: AlertKind) = "z1pendant.${kind.name.lowercase()}"
}

/** By default iOS shows nothing for an app that's open: show the banner and play the sound anyway. */
private class ShowInForeground : NSObject(), UNUserNotificationCenterDelegateProtocol {
    override fun userNotificationCenter(center: UNUserNotificationCenter, willPresentNotification: UNNotification,
                                        withCompletionHandler: (UNNotificationPresentationOptions) -> Unit) {
        withCompletionHandler(UNNotificationPresentationOptionBanner or UNNotificationPresentationOptionSound or
            UNNotificationPresentationOptionList)
    }
}
