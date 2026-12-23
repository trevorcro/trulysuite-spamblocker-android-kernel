package org.unifiedhub.truly_reminders

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Truly Suite Alarm and Reminders's reminders on the phone itself (the user
 * asked, 2026-10-10; lib/services/reminders.dart, TrulyRemindersPlugin.kt): the
 * reminders the Dart side last handed over (the next 60 due, soonest first),
 * kept in SharedPreferences so they still notify with the app killed and
 * after a reboot, and the AlarmManager entries that post them.
 *
 * A reminder is not an alarm ring: it is a high-importance notification on
 * channel [CHANNEL] (the default sound, vibrating) with Done, Snooze (10
 * minutes, set again here with no Dart) and, when it has an action, a Send
 * button with that action's label. Tapping it or Send opens the app
 * with [EXTRA_KEY] (and [EXTRA_EVENT]); TrulyRemindersPlugin hands that to [opened].
 *
 * What the user did on a notification is an event {key, event, at}: sent to
 * Dart at once (`reminderEvent` on `trustedmutuals/reminders`) while the app runs,
 * else kept for `reminderEvents`.
 *
 * Request codes are stable per reminder key (a number handed out once and
 * kept, two each: the reminder, its snooze), as truly_alarms' are per alarm,
 * so a new set updates or cancels the same entries. The notification is
 * posted under the tag [TAG_PREFIX]<key>, so it never meets another
 * notification's id (SmsStore posts under thread ids).
 */
object Reminders {
    const val CHANNEL = "reminders"
    const val EXTRA_KEY = "reminderKey"

    /** "open" (the notification tapped) or "send" (its Send button). */
    const val EXTRA_EVENT = "reminderEvent"
    const val TAG_PREFIX = "truly-reminder-"
    const val SNOOZE_MINUTES = 10

    private const val PREFS = "reminders"
    private const val KEY_ITEMS = "items"
    private const val KEY_SNOOZES = "snoozes"
    private const val KEY_CODES = "codes"
    private const val KEY_NEXT_CODE = "nextCode"
    private const val KEY_EVENTS = "events"

    /** Above truly_alarms' few and the app's other PendingIntent codes. */
    private const val FIRST_CODE = 20000

    /** At most this many events kept for Dart (a phone left alone for weeks). */
    private const val MAX_EVENTS = 200

    private val main = Handler(Looper.getMainLooper())

    /** The reminders channel while a Flutter engine is up (TrulyRemindersPlugin), for `reminderEvent`. */
    @Volatile
    private var live: MethodChannel? = null

    fun attach(channel: MethodChannel) {
        live = channel
    }

    fun detach(channel: MethodChannel) {
        if (live === channel) live = null
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Whether this build has the reminder parts: the sub-apps but Truly
     * Suite and Alarm and Reminders take [ReminderReceiver] out of their
     * manifest (src/subapp*), and then nothing is scheduled.
     */
    fun available(context: Context): Boolean = try {
        context.packageManager.getReceiverInfo(ComponentName(context, ReminderReceiver::class.java), 0)
        true
    } catch (e: Exception) {
        false
    }

    // ---------------------------------------------------------------- the store

    private fun items(context: Context): JSONArray =
        try { JSONArray(prefs(context).getString(KEY_ITEMS, "[]")) } catch (e: Exception) { JSONArray() }

    private fun snoozes(context: Context): JSONObject =
        try { JSONObject(prefs(context).getString(KEY_SNOOZES, "{}")) } catch (e: Exception) { JSONObject() }

    private fun events(context: Context): JSONArray =
        try { JSONArray(prefs(context).getString(KEY_EVENTS, "[]")) } catch (e: Exception) { JSONArray() }

    /**
     * Replaces the whole set with what Dart sent ({key, at, title, body,
     * action}; only those still in the future are kept), then schedules it.
     * A snooze stays unless the reminder comes back due at or before it
     * (Dart moved it itself): it would only notify twice.
     */
    @Synchronized
    fun sync(context: Context, incoming: List<Map<String, Any?>>) {
        val now = System.currentTimeMillis()
        val items = JSONArray()
        val keys = HashSet<String>()
        val snoozes = snoozes(context)
        for (item in incoming) {
            val key = (item["key"] as? String).orEmpty()
            val at = (item["at"] as? Number)?.toLong() ?: continue
            if (key.isEmpty() || at <= now || !keys.add(key)) continue
            items.put(
                JSONObject()
                    .put("key", key)
                    .put("at", at)
                    .put("title", (item["title"] as? String).orEmpty())
                    .put("body", (item["body"] as? String).orEmpty())
                    .put("action", (item["action"] as? String).orEmpty()),
            )
            val snooze = snoozes.optJSONObject(key)
            if (snooze != null && at <= snooze.optLong("at")) snoozes.remove(key)
        }
        prefs(context).edit()
            .putString(KEY_ITEMS, items.toString())
            .putString(KEY_SNOOZES, snoozes.toString())
            .apply()
        schedule(context)
    }

    /** The events kept while the app was closed, oldest first; clears the list. */
    @Synchronized
    fun takeEvents(context: Context): List<Map<String, Any?>> {
        val events = events(context)
        prefs(context).edit().remove(KEY_EVENTS).apply()
        return (0 until events.length()).mapNotNull { i ->
            val e = events.optJSONObject(i) ?: return@mapNotNull null
            mapOf("key" to e.optString("key"), "event" to e.optString("event"), "at" to e.optLong("at"))
        }
    }

    @Synchronized
    private fun keep(context: Context, event: Map<String, Any?>) {
        val events = events(context)
        events.put(JSONObject(event))
        // The oldest go first when there are too many.
        while (events.length() > MAX_EVENTS) events.remove(0)
        prefs(context).edit().putString(KEY_EVENTS, events.toString()).apply()
    }

    /**
     * The user did [event] on reminder [key]: told to Dart at once when an
     * engine is up ([toDart]), else kept for `reminderEvents`. Should Dart
     * not take it (no handler set yet, the engine starting), it is kept too,
     * so nothing is lost and nothing is applied twice.
     */
    fun record(context: Context, key: String, event: String, toDart: Boolean = true) {
        val map = mapOf("key" to key, "event" to event, "at" to System.currentTimeMillis())
        val app = context.applicationContext
        val channel = if (toDart) live else null
        if (channel == null) {
            keep(app, map)
            return
        }
        main.post {
            try {
                channel.invokeMethod("reminderEvent", map, object : MethodChannel.Result {
                    override fun success(result: Any?) {}
                    override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) = keep(app, map)
                    override fun notImplemented() = keep(app, map)
                })
            } catch (e: Exception) {
                // The engine went away just now.
                keep(app, map)
            }
        }
    }

    /**
     * The app was started or brought back by a reminder notification
     * (tapped, or its Send button): the notification goes, and an "open" or
     * "send" event is recorded ([toDart] false at a cold start: Dart asks
     * `reminderEvents` once it is up).
     */
    fun opened(context: Context, intent: Intent?, toDart: Boolean) {
        if (intent == null) return
        val key = intent.getStringExtra(EXTRA_KEY) ?: return
        if (key.isEmpty()) return
        // Brought back from Recents with the old intent: already recorded.
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val event = if (intent.getStringExtra(EXTRA_EVENT) == "send") "send" else "open"
        // Taken off the intent, so a later look at it does not record it again.
        intent.removeExtra(EXTRA_KEY)
        intent.removeExtra(EXTRA_EVENT)
        dismiss(context, key)
        record(context, key, event, toDart)
    }

    /** The request-code slot for [key], handed out the first time it is seen and kept. */
    private fun codeOf(context: Context, codes: JSONObject, key: String): Int {
        if (codes.has(key)) return codes.getInt(key)
        val next = prefs(context).getInt(KEY_NEXT_CODE, FIRST_CODE)
        codes.put(key, next)
        prefs(context).edit().putInt(KEY_NEXT_CODE, next + 2).apply()
        return next
    }

    // ---------------------------------------------------------- the scheduling

    /**
     * Sets every reminder and snooze still to notify (one already past,
     * the phone was off, notifies at once) and cancels the entries of those
     * gone. Run after every sync, every notification, and on boot.
     */
    @Synchronized
    fun schedule(context: Context) {
        if (!available(context)) return
        val items = items(context)
        val snoozes = snoozes(context)
        val codes = try { JSONObject(prefs(context).getString(KEY_CODES, "{}")) } catch (e: Exception) { JSONObject() }
        val keys = HashSet<String>()
        val reminderKeys = HashSet<String>()

        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val key = item.optString("key")
            if (key.isEmpty()) continue
            keys.add(key)
            reminderKeys.add(key)
            set(context, item.optLong("at"), codeOf(context, codes, key), key, KIND_REMINDER)
        }
        for (key in snoozes.keys().asSequence().toList()) {
            val snooze = snoozes.optJSONObject(key) ?: continue
            keys.add(key)
            set(context, snooze.optLong("at"), codeOf(context, codes, key) + 1, key, KIND_SNOOZE)
        }
        for (key in codes.keys().asSequence().toList()) {
            val code = codes.getInt(key)
            if (key !in reminderKeys) cancel(context, code, key, KIND_REMINDER)
            if (!snoozes.has(key)) cancel(context, code + 1, key, KIND_SNOOZE)
            // Gone altogether: its code too. A notification of it still
            // showing keeps its own PendingIntents; codes are never reused.
            if (key !in keys) codes.remove(key)
        }
        prefs(context).edit().putString(KEY_CODES, codes.toString()).apply()
    }

    internal const val KIND_REMINDER = "reminder"
    internal const val KIND_SNOOZE = "snooze"

    private fun fireIntent(context: Context, code: Int, key: String, kind: String, create: Boolean): PendingIntent? {
        val intent = Intent(context, ReminderReceiver::class.java)
            .setAction(ReminderReceiver.ACTION_FIRE)
            .putExtra(EXTRA_KEY, key)
            .putExtra(ReminderReceiver.EXTRA_KIND, kind)
        val flags = PendingIntent.FLAG_IMMUTABLE or
            if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE
        return PendingIntent.getBroadcast(context, code, intent, flags)
    }

    /**
     * Not at the minute (the user asked, 2026-10-26): this package holds no
     * USE_EXACT_ALARM or SCHEDULE_EXACT_ALARM, which Google Play allows only
     * in alarm and clock apps; exact timing is truly_alarms'. A reminder is
     * set to allow-while-idle, a few minutes late at worst while the phone
     * dozes. Only when the app holds exact alarms anyway (it has truly_alarms
     * too, whose manifest asks for them) is it set at the minute.
     */
    private fun set(context: Context, at: Long, code: Int, key: String, kind: String) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val operation = fireIntent(context, code, key, kind, create = true) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
                return
            }
        } catch (e: SecurityException) {
            // The exact-alarm permission was taken away: the inexact one below.
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
    }

    private fun cancel(context: Context, code: Int, key: String, kind: String) {
        val operation = fireIntent(context, code, key, kind, create = false) ?: return
        context.getSystemService(AlarmManager::class.java)?.cancel(operation)
        operation.cancel()
    }

    // ---------------------------------------------------------- the notifying

    /**
     * An entry went off: the reminder (or its snooze) is taken out of the
     * store and its notification posted; nothing when it is gone since (a
     * stale entry). Everything is scheduled again either way.
     */
    @Synchronized
    fun fired(context: Context, key: String, kind: String) {
        var found: JSONObject? = null
        if (kind == KIND_SNOOZE) {
            val snoozes = snoozes(context)
            found = snoozes.optJSONObject(key)
            snoozes.remove(key)
            prefs(context).edit().putString(KEY_SNOOZES, snoozes.toString()).apply()
        } else {
            val items = items(context)
            val left = JSONArray()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optString("key") == key) found = item else left.put(item)
            }
            prefs(context).edit().putString(KEY_ITEMS, left.toString()).apply()
        }
        found?.let { post(context, key, it) }
        schedule(context)
    }

    /** Snooze: the notification goes, and comes back in [SNOOZE_MINUTES] with what it showed. */
    @Synchronized
    fun snooze(context: Context, key: String, title: String, body: String, action: String) {
        dismiss(context, key)
        val snoozes = snoozes(context)
        snoozes.put(
            key,
            JSONObject()
                .put("at", System.currentTimeMillis() + SNOOZE_MINUTES * 60_000L)
                .put("title", title)
                .put("body", body)
                .put("action", action),
        )
        prefs(context).edit().putString(KEY_SNOOZES, snoozes.toString()).apply()
        schedule(context)
    }

    /** Done: the notification goes, and a snooze of it. */
    @Synchronized
    fun done(context: Context, key: String) {
        dismiss(context, key)
        val snoozes = snoozes(context)
        if (snoozes.has(key)) {
            snoozes.remove(key)
            prefs(context).edit().putString(KEY_SNOOZES, snoozes.toString()).apply()
            schedule(context)
        }
    }

    fun dismiss(context: Context, key: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(TAG_PREFIX + key, 1)
    }

    private fun channelId(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
                // The default notification sound (a channel's own default), vibrating.
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Reminders when they are due"
                        enableVibration(true)
                    },
                )
            }
        }
        return CHANNEL
    }

    /** The app (its launch screen) for [key]: tapped ([event] "open") or the Send button ("send"). */
    private fun openIntent(context: Context, code: Int, key: String, event: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            code,
            hostLaunchIntent(context)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_KEY, key)
                .putExtra(EXTRA_EVENT, event),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun button(context: Context, action: String, code: Int, key: String, reminder: JSONObject): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            code,
            Intent(context, ReminderReceiver::class.java)
                .setAction(action)
                .putExtra(EXTRA_KEY, key)
                .putExtra(ReminderReceiver.EXTRA_TITLE, reminder.optString("title"))
                .putExtra(ReminderReceiver.EXTRA_BODY, reminder.optString("body"))
                .putExtra(ReminderReceiver.EXTRA_ACTION, reminder.optString("action")),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun post(context: Context, key: String, reminder: JSONObject) {
        val codes = try { JSONObject(prefs(context).getString(KEY_CODES, "{}")) } catch (e: Exception) { JSONObject() }
        val code = codeOf(context, codes, key)
        prefs(context).edit().putString(KEY_CODES, codes.toString()).apply()
        val title = reminder.optString("title").ifEmpty { "Reminder" }
        val body = reminder.optString("body")
        val action = reminder.optString("action")
        val builder = NotificationCompat.Builder(context, channelId(context))
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, code, key, "open"))
            // The Done and Snooze buttons differ by action, so one code serves both.
            .addAction(0, "Done", button(context, ReminderReceiver.ACTION_DONE, code, key, reminder))
            .addAction(0, "Snooze", button(context, ReminderReceiver.ACTION_SNOOZE, code, key, reminder))
        if (body.isNotEmpty()) {
            builder.setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        // "Send email", "Send SMS", "Send chat": opens the app to do it.
        if (action.isNotEmpty()) builder.addAction(0, action, openIntent(context, code + 1, key, "send"))
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(TAG_PREFIX + key, 1, builder.build())
        } catch (e: Exception) {
            // Notifications are off (no POST_NOTIFICATIONS): nothing to show.
        }
    }
}

/**
 * The reminders' AlarmManager entries go off here ([ACTION_FIRE]), and their
 * notification's Done and Snooze buttons come here. Send and a tap open
 * the app directly (Android 12+ allows no trampoline through a receiver).
 */
class ReminderReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_FIRE = "org.unifiedhub.android.REMINDER_FIRE"
        const val ACTION_DONE = "org.unifiedhub.android.REMINDER_DONE"
        const val ACTION_SNOOZE = "org.unifiedhub.android.REMINDER_SNOOZE"
        const val EXTRA_KIND = "reminderKind"
        const val EXTRA_TITLE = "reminderTitle"
        const val EXTRA_BODY = "reminderBody"
        const val EXTRA_ACTION = "reminderAction"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra(Reminders.EXTRA_KEY)
        if (key.isNullOrEmpty()) {
            Reminders.schedule(context)
            return
        }
        when (intent.action) {
            ACTION_FIRE -> Reminders.fired(
                context,
                key,
                intent.getStringExtra(EXTRA_KIND) ?: Reminders.KIND_REMINDER,
            )
            ACTION_DONE -> {
                Reminders.done(context, key)
                Reminders.record(context, key, "done")
            }
            ACTION_SNOOZE -> {
                Reminders.snooze(
                    context,
                    key,
                    intent.getStringExtra(EXTRA_TITLE) ?: "",
                    intent.getStringExtra(EXTRA_BODY) ?: "",
                    intent.getStringExtra(EXTRA_ACTION) ?: "",
                )
                Reminders.record(context, key, "snooze")
            }
        }
    }
}

/**
 * Reminders set again after a reboot, an update or a change of clock or
 * zone: moments in UTC, but AlarmManager forgets them on a reboot. Was
 * AlarmBootReceiver's job with the alarms; its own since the alarm clock
 * left for truly_alarms (the user asked, 2026-10-26), which re-arms the
 * alarms with a receiver of its own.
 */
class ReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> Reminders.schedule(context)
        }
    }
}
