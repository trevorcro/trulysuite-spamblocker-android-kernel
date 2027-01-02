package org.unifiedhub.truly_telephony

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

/**
 * The caller's answer to "I am currently on the phone... would that be a
 * good time to call back? Please reply yes if so, and if not just text me
 * the time" (Spam Shield's "On the phone" mode, the user asked, 2026-11-26:
 * "Handle their reply too").
 *
 * When [AutoReplies] sends that text (its reason is [REASON]) the offer is
 * kept for the number ([offered]). A text from them in the next
 * [OPEN_MS] ([onIncoming], from [SmsDeliverReceiver]) is read:
 *   - "yes" (yeah, sure, ok...): a reminder to call them back
 *     [YES_AFTER_MS] after the offer went out (now, if that has passed);
 *   - a time ("3pm", "3:30", "15:45", "in 20 minutes", "in an hour"): a
 *     reminder at that time (a clock time already past today is taken as
 *     the evening when it could be, else tomorrow);
 *   - "no" (nope, don't): the offer closed, nothing set;
 *   - anything else: left open for their next text.
 * Each reminder set is said at once in a notification ("Jen: call back at
 * 3:30 PM"), and at its time a notification "Call Jen back now" whose tap,
 * and Call button, open the phone's dialer on them (no CALL_PHONE: the
 * user taps Call). Their text itself comes in as any other.
 */
object CallbackOffers {
    /** The reason Spam Shield gives with the text, which marks it an offer. */
    const val REASON = "on the phone, call back offer"

    private const val TAG = "CallbackOffers"
    private const val PREFS = "truly_callback_offers"
    private const val CHANNEL = "truly_callback_reminders"
    private const val OPEN_MS = 3L * 60 * 60 * 1000
    private const val YES_AFTER_MS = 12L * 60 * 1000
    private const val EXTRA_NUMBER = "number"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(number: String) = number.filter { it.isDigit() }.takeLast(10)

    /** The offer texted to [number] at [at]: kept, its answer awaited. */
    fun offered(context: Context, number: String, at: Long) {
        val k = key(number)
        if (k.length < 7) return
        val p = prefs(context)
        val offers = JSONObject(p.getString("offers", "{}") ?: "{}")
        offers.put(k, JSONObject().put("number", number).put("at", at))
        // Old ones go.
        val now = System.currentTimeMillis()
        offers.keys().asSequence().toList().forEach {
            if (now - (offers.optJSONObject(it)?.optLong("at") ?: 0) > OPEN_MS) offers.remove(it)
        }
        p.edit().putString("offers", offers.toString()).apply()
    }

    /** A text from [address]: read as the answer to an open offer, if any. */
    fun onIncoming(context: Context, address: String, body: String) {
        try {
            val k = key(address)
            if (k.length < 7) return
            val p = prefs(context)
            val offers = JSONObject(p.getString("offers", "{}") ?: "{}")
            val offer = offers.optJSONObject(k) ?: return
            val now = System.currentTimeMillis()
            if (now - offer.optLong("at") > OPEN_MS) {
                offers.remove(k)
                p.edit().putString("offers", offers.toString()).apply()
                return
            }
            val answer = read(body, offer.optLong("at"), now) ?: return
            offers.remove(k)
            p.edit().putString("offers", offers.toString()).apply()
            if (answer == NO) return
            schedule(context, offer.optString("number").ifEmpty { address }, answer)
        } catch (e: Exception) {
            Log.w(TAG, "incoming: $e")
        }
    }

    private const val NO = -1L

    /** When to call back, [NO], or null when the text is not an answer. */
    internal fun read(body: String, offeredAt: Long, now: Long): Long? {
        val text = body.trim().lowercase().replace(Regex("[!.,?]+$"), "").trim()
        if (text.isEmpty()) return null
        val yes = Regex("^(y|yes|yeah|yea|yep|yup|sure|ok|okay|k|sounds good|that works|perfect|please|yes please|👍)( .*)?$")
        val no = Regex("^(n|no|nope|nah|no thanks|don't|dont|not now)( .*)?$")
        timeIn(text, now)?.let { return it }
        if (yes.matches(text)) return maxOf(offeredAt + YES_AFTER_MS, now)
        if (no.matches(text)) return NO
        return null
    }

    /** "in 20 minutes", "in an hour", "3pm", "3:30", "15:45", "at 4"... */
    private fun timeIn(text: String, now: Long): Long? {
        Regex("""\bin (\d{1,3}|an?|half an) ?(m|min|mins|minute|minutes|h|hr|hrs|hour|hours)\b""").find(text)?.let { m ->
            val n = when (m.groupValues[1]) {
                "a", "an" -> 1.0
                "half an" -> 0.5
                else -> m.groupValues[1].toDouble()
            }
            val hours = m.groupValues[2].startsWith("h")
            return now + (n * (if (hours) 3_600_000 else 60_000)).toLong()
        }
        val clock = Regex("""\b(\d{1,2})(?::(\d{2}))? ?(am|pm|a\.m|p\.m)?\b""")
        for (m in clock.findAll(text)) {
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].ifEmpty { "0" }.toInt()
            val half = m.groupValues[3]
            // A bare number counts only as "at 4" or with minutes ("4:30").
            if (half.isEmpty() && m.groupValues[2].isEmpty() &&
                !text.substring(0, m.range.first).trimEnd().endsWith("at")
            ) continue
            if (h > 23 || min > 59) continue
            var hour = h
            if (half.startsWith("p") && hour < 12) hour += 12
            if (half.startsWith("a") && hour == 12) hour = 0
            val cal = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, min)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (cal.timeInMillis <= now && half.isEmpty() && hour < 12) cal.add(Calendar.HOUR_OF_DAY, 12)
            if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_MONTH, 1)
            return cal.timeInMillis
        }
        return null
    }

    // ------------------------------------------------------------ reminders

    private fun schedule(context: Context, number: String, at: Long) {
        val who = ContactNames.lookup(context, number) ?: number
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))
        notify(
            context, number, "callback_set",
            "$who: call back at $time",
            "They answered your \"on the phone\" text. You'll be reminded at $time.",
        )
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val fire = PendingIntent.getBroadcast(
            context,
            key(number).hashCode(),
            Intent(context, CallbackReminderReceiver::class.java).putExtra(EXTRA_NUMBER, number),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fire)
    }

    internal fun remind(context: Context, intent: Intent) {
        val number = intent.getStringExtra(EXTRA_NUMBER) ?: return
        val who = ContactNames.lookup(context, number) ?: number
        notify(context, number, "callback_due", "Call $who back now", "You said you'd call back about now.")
    }

    private fun notify(context: Context, number: String, tag: String, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Call back reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "When a caller you texted \"I'm on the phone\" said when to call them back."
                },
            )
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val dial = PendingIntent.getActivity(
            context,
            (tag + number).hashCode(),
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notice = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(dial)
            .addAction(0, "Call", dial)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(tag, key(number).hashCode(), notice)
        } catch (e: SecurityException) {
            Log.w(TAG, "notify: $e")
        }
    }
}

/** A call-back reminder's time come ([CallbackOffers]). */
class CallbackReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = CallbackOffers.remind(context, intent)
}
