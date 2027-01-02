package org.unifiedhub.truly_notification_access

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.trulysuite.truly_unseen_notifications.Badges

/**
 * Something done with each notification the phone shows: the Hub filing
 * other apps' chats, Spam Blocker's missed calls. Named in a manifest with
 * `<meta-data android:name="org.unifiedhub.truly_notification_access.handler.<name>"
 * android:value="<class>" />`, so it runs even when Android starts the
 * listener with none of the app open. A Kotlin object or a class with no
 * arguments.
 */
interface NotificationHandler {
    fun posted(service: NotificationListenerService, sbn: StatusBarNotification) {}
    fun removed(service: NotificationListenerService, sbn: StatusBarNotification, reason: Int) {}

    /** Access given, or the phone restarted: the notifications already up. */
    fun connected(service: NotificationListenerService) {}
}

/**
 * The one notification listener (the user asked, 2026-11-01: notification
 * access in one package). Counts each app's notifications for the Home
 * Screen's badges ([NotificationCounts]) and hands every notification to
 * the handlers the app's manifest names. One odd notification or handler
 * never stops the rest.
 */
class TrulyNotificationListener : NotificationListenerService() {
    private val handlers: List<NotificationHandler> by lazy { handlersOf(this) }

    override fun onListenerConnected() {
        current = java.lang.ref.WeakReference(this)
        NotificationCounts.recount(this)
        for (h in handlers) safely { h.connected(this) }
    }

    override fun onListenerDisconnected() {
        current = null
        NotificationCounts.clear()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        NotificationCounts.recount(this)
        for (h in handlers) safely { h.posted(this, sbn) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        NotificationCounts.recount(this)
        for (h in handlers) safely { h.removed(this, sbn, reason) }
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            android.util.Log.w("TrulyNotifications", "handler: $e")
        }
    }

    companion object {
        private const val HANDLER = "org.unifiedhub.truly_notification_access.handler."

        /** The listener while Android has it connected, for [cancel]. */
        @Volatile
        private var current: java.lang.ref.WeakReference<TrulyNotificationListener>? = null

        /**
         * Clears the notifications with these [keys] (StatusBarNotification.key)
         * from the phone's shade, for a feature the user turned on (the Hub's
         * Clear notifications, 2026-11-01). False when the listener is not
         * connected. A handler given the service clears with
         * cancelNotification itself.
         */
        fun cancel(keys: Collection<String>): Boolean {
            val listener = current?.get() ?: return false
            if (keys.isEmpty()) return true
            return try {
                listener.cancelNotifications(keys.toTypedArray())
                true
            } catch (e: Exception) {
                android.util.Log.w("TrulyNotifications", "cancel: $e")
                false
            }
        }

        /** The handlers named in the app's merged manifest. */
        private fun handlersOf(context: Context): List<NotificationHandler> {
            val meta = try {
                context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
            } catch (e: Exception) {
                null
            } ?: return emptyList()
            return meta.keySet().filter { it.startsWith(HANDLER) }.sorted().mapNotNull { key ->
                try {
                    val type = Class.forName(meta.getString(key) ?: return@mapNotNull null)
                    // A Kotlin object's one instance, else a new one.
                    (runCatching { type.getField("INSTANCE").get(null) }.getOrNull()
                        ?: type.getDeclaredConstructor().newInstance()) as NotificationHandler
                } catch (e: Exception) {
                    android.util.Log.w("TrulyNotifications", "no handler $key: $e")
                    null
                }
            }
        }

        /** This listener, for Android's settings page. */
        fun component(context: Context) = ComponentName(context, TrulyNotificationListener::class.java)

        /** Whether the user has turned notification access on for this app. */
        fun hasAccess(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }
}

/**
 * How many notifications each app has up (badges; the Truly Suite
 * Launcher's, 2026-10-10, brought back for the Home Screen on 2026-11-01).
 * Ongoing ones (music, a call, a download) and group summaries are not
 * counted. Only the counts are kept, never what a notification says.
 */
object NotificationCounts {
    @Volatile
    var counts: Map<String, Int> = emptyMap()
        private set

    private val listeners = mutableListOf<(Map<String, Int>) -> Unit>()

    fun listen(listener: (Map<String, Int>) -> Unit) = synchronized(listeners) { listeners.add(listener) }
    fun unlisten(listener: (Map<String, Int>) -> Unit) = synchronized(listeners) { listeners.remove(listener) }

    fun recount(service: NotificationListenerService) {
        val now = try {
            service.activeNotifications.orEmpty()
        } catch (e: Exception) {
            emptyArray()
        }
        val next = HashMap<String, Int>()
        for (n in now) {
            // The one badge rule, shared with the apps' own "You have a
            // notification" window (truly_unseen_notifications, 2026-11-22).
            if (!Badges.counts(n)) continue
            next[n.packageName] = (next[n.packageName] ?: 0) + 1
        }
        set(next)
    }

    fun clear() = set(emptyMap())

    private fun set(next: Map<String, Int>) {
        if (next == counts) return
        counts = next
        val all = synchronized(listeners) { listeners.toList() }
        for (l in all) l(next)
    }
}
