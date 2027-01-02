package com.trulysuite.truly_unseen_notifications

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.service.notification.StatusBarNotification

/**
 * The one badge rule (2026-11-22): a notification badges its app on the Home
 * Screen unless it is ongoing (music, a call, a ring going on, a recording)
 * or a group's summary. truly_notification_access's NotificationCounts
 * counts with it, and the "You missed these" window shows exactly these.
 */
object Badges {
    fun counts(n: StatusBarNotification): Boolean =
        !n.isOngoing && (n.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
}

/**
 * Whether the person is looking at the phone: no lock screen up. A screen
 * shown over the lock screen (a ringing call's, a find's) is not the person
 * looking at the app.
 */
object Looking {
    fun now(context: Context): Boolean = try {
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true
    } catch (e: Exception) {
        true
    }
}

/**
 * Takes this app's notifications for things the user has now seen off the
 * shade, so the Home Screen's badge (truly_notification_access's
 * NotificationCounts, which counts every clearable notification an app has
 * up) goes with them (the user, 2026-11-22: "The phone badges are not being
 * removed after ... opening the phone app"). One piece for every kind: the
 * Phone's missed calls (truly_dialer's MissedCalls), the texts of
 * conversations already read (truly_telephony's SmsStore.tidyNotifications),
 * and the notices an app's "You missed these" window showed (moved here from
 * truly_telephony the same day, so Truly Locate needs no telephony).
 *
 * Only this app's own notifications are seen or cancelled (Android's
 * NotificationManager is per app). Android 6+; before that nothing.
 */
object SeenNotifications {
    /** This app's notifications up now; empty before Android 6. */
    fun up(context: Context): List<StatusBarNotification> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return emptyList()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        return try {
            manager.activeNotifications.orEmpty().toList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** This app's notifications that badge it ([Badges]), newest first. */
    fun unseen(context: Context): List<StatusBarNotification> =
        up(context).filter { Badges.counts(it) }.sortedByDescending { it.postTime }

    /** Cancels each of this app's notifications [seen] says yes to; how many went. */
    fun cancelWhere(context: Context, seen: (StatusBarNotification) -> Boolean): Int {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return 0
        var gone = 0
        for (n in up(context)) {
            val yes = try {
                seen(n)
            } catch (e: Exception) {
                false
            }
            if (!yes) continue
            try {
                manager.cancel(n.tag, n.id)
                gone++
            } catch (e: Exception) {
                // Already gone.
            }
        }
        return gone
    }
}
